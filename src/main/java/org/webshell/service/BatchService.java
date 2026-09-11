package org.webshell.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.config.AppProperties;
import org.webshell.domain.BatchResultPreview;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.BatchTaskResultEntity;
import org.webshell.domain.HostEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.BatchTaskResultRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.ExecResult;
import org.webshell.ssh.SshConnectionService;
import org.webshell.ssh.SshErrorCode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 批量执行（F6/S11/S12/S13）：任务先落库后执行；任一主机未授权整单拒绝；
 * 并发/主机数/超时/输出上限服务端强制；非交互 exec 通道。
 */
@Service
public class BatchService {

    private static final Logger log = LoggerFactory.getLogger(BatchService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final BatchTaskRepo taskRepo;
    private final BatchTaskResultRepo resultRepo;
    private final HostService hostService;
    private final SshConnectionService sshService;
    private final AuditService audit;
    private final AppProperties props;
    private final TransactionTemplate tx;
    private final WebhookService webhook;

    private final Semaphore globalLimiter;
    private final Map<Long, AtomicInteger> runningByUser = new ConcurrentHashMap<>();
    /** v0.8（F12）：运行期取消标志（DB 的 cancel_requested 列仅供展示/调试，行为真值在此） */
    private final Set<Long> cancelRequestedTasks = ConcurrentHashMap.newKeySet();

    public BatchService(BatchTaskRepo taskRepo, BatchTaskResultRepo resultRepo,
                        HostService hostService, SshConnectionService sshService,
                        AuditService audit, AppProperties props, TransactionTemplate tx,
                        WebhookService webhook) {
        this.taskRepo = taskRepo;
        this.resultRepo = resultRepo;
        this.hostService = hostService;
        this.sshService = sshService;
        this.audit = audit;
        this.props = props;
        this.tx = tx;
        this.webhook = webhook;
        this.globalLimiter = new Semaphore(props.getBatch().getConcurrency());
    }

    public record CreateInput(String commandText, Map<String, String> variables,
                              List<Long> hostIds, Integer timeoutSec) {}

    /** 创建并执行；返回任务（可能为 REJECTED）。
     *  v0.6.8：非空与原始长度校验前移到渲染之前——原先 renderCommand 先跑，
     *  commandText=null 时 names(null) 直接 NPE→500；超大文本也要先经历 Jackson 物化 +
     *  正则渲染 + StringBuilder 翻倍才被 createInternal 的上限拒绝。 */
    public BatchTaskEntity create(AppUserDetails user, String clientIp, CreateInput input) {
        String raw = input.commandText();
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("命令内容不能为空");
        int maxChars = props.getBatch().getMaxCommandChars();
        if (maxChars > 0 && raw.length() > maxChars) {
            throw new IllegalArgumentException("命令内容超过上限 " + maxChars + " 字符，请拆分任务");
        }
        return createInternal(user, clientIp, input, renderCommand(input));
    }

    /** 相同参数重跑（F6.6）。v0.6.2：commandText 落库的已是渲染后文本，直接复用，
     *  不再二次渲染——变量值本身含 {{xxx}} 时曾导致重跑命令被再次展开或"占位符未填写"。 */
    public BatchTaskEntity rerun(Long id, AppUserDetails user, String clientIp) {
        BatchTaskEntity old = get(id, user);
        List<Long> hostIds = resultRepo.findHostIdsByTaskId(old.getId()); // v0.6.1 投影，不加载 LOB
        Map<String, String> vars;
        try {
            vars = MAPPER.readValue(old.getVariablesJson(),
                    MAPPER.getTypeFactory().constructMapType(HashMap.class, String.class, String.class));
        } catch (Exception e) {
            vars = Map.of();
        }
        return createInternal(user, clientIp,
                new CreateInput(old.getCommandText(), vars, hostIds, old.getTimeoutSec()),
                old.getCommandText());
    }

    private BatchTaskEntity createInternal(AppUserDetails user, String clientIp, CreateInput input,
                                           String rendered) {
        // ---- 参数校验（S13）----
        if (input.commandText() == null || input.commandText().isBlank()) {
            throw new IllegalArgumentException("命令内容不能为空");
        }
        // v0.6.7：命令文本长度上限（校验渲染后文本——变量展开可能放大长度，落库/执行的
        //      正是它；rerun 复用旧任务文本同样受此约束）。终端 WS 帧本有 256KB 上限
        //      （v0.5.2），批量接口原先可 POST 任意大文本，超界命令以 LONGVARCHAR 落库后
        //      会在历史/详情/重跑路径反复整列加载。
        int maxChars = props.getBatch().getMaxCommandChars();
        if (maxChars > 0 && rendered.length() > maxChars) {
            throw new IllegalArgumentException("命令内容（渲染后）超过上限 " + maxChars + " 字符，请拆分任务");
        }
        List<Long> hostIds = input.hostIds() == null ? List.of() : input.hostIds().stream().distinct().toList();
        if (hostIds.isEmpty()) throw new IllegalArgumentException("请至少选择一台主机");
        if (hostIds.size() > props.getBatch().getMaxHosts()) {
            throw new IllegalArgumentException("单任务主机数上限 " + props.getBatch().getMaxHosts());
        }
        int timeout = input.timeoutSec() == null ? props.getBatch().getDefaultTimeoutSec() : input.timeoutSec();
        if (timeout < 1) timeout = props.getBatch().getDefaultTimeoutSec();
        final int timeoutSec = Math.min(timeout, props.getBatch().getMaxTimeoutSec());

        // ---- 授权校验：任一主机不可见 → 整单拒绝（S11）。
        //      v0.6.5：批量鉴权一次完成（findAllById + ACL 一把取回），原先逐台
        //      getVisibleHost，100 台最多 200 条 SQL ----
        List<HostEntity> hosts;
        try {
            hosts = hostService.getVisibleHosts(hostIds, user);
        } catch (Exception e) {
            BatchTaskEntity rejected = tx.execute(t -> saveNewTask(user, clientIp, rendered,
                    input.variables(), timeoutSec, List.of(), BatchTaskEntity.Status.REJECTED));
            audit.log(user, "BATCH_REJECTED", e.getMessage() + "，整单拒绝");
            return rejected;
        }

        // ---- 运行中任务数限制（S13）。v0.6.2：先原子占位、超限回退——
        //      原先"get 判断 + 后 increment"两步不原子，并发提交可同时通过检查突破上限 ----
        AtomicInteger running = runningByUser.computeIfAbsent(user.getId(), k -> new AtomicInteger());
        if (running.incrementAndGet() > props.getBatch().getPerUserRunning()) {
            running.decrementAndGet();
            throw new IllegalArgumentException("运行中任务数已达上限（" + props.getBatch().getPerUserRunning() + "）");
        }

        BatchTaskEntity task;
        try {
            task = tx.execute(t -> saveNewTask(user, clientIp, rendered,
                    input.variables(), timeoutSec, hosts, BatchTaskEntity.Status.RUNNING));
            Long taskId = task.getId();
            audit.log(user, "BATCH_CREATED", "任务 #" + taskId + " 命令: " + rendered + "，主机 " + hosts.size() + " 台");
            Thread.ofVirtual().name("batch-" + taskId).start(() -> runTask(taskId, hosts, rendered, timeoutSec, user));
        } catch (RuntimeException e) {
            running.decrementAndGet(); // 落库/审计/启动失败必须释放占位，否则计数只增不减
            throw e;
        }
        return task;
    }

    /** v0.8（F12）：取消运行中的任务——未开始的主机不再执行（不占并发槽），
     *  进行中的命令关闭 exec 通道中止。属主/ADMIN（沿用 get 鉴权）；
     *  仅 RUNNING 可取消；任务状态由收尾按结果行聚合为 CANCELLED。 */
    public BatchTaskEntity cancel(Long id, AppUserDetails user) {
        BatchTaskEntity task = get(id, user); // 非属主非 ADMIN → SecurityException（403）
        if (task.getStatus() != BatchTaskEntity.Status.RUNNING) {
            throw new IllegalArgumentException("任务已结束，无法取消");
        }
        cancelRequestedTasks.add(id);
        taskRepo.markCancelRequested(id);
        audit.log(user, "BATCH_CANCELLED", "取消批量任务 #" + id
                + "（未开始的主机不再执行，进行中的命令将被中止）");
        return task;
    }

    private String renderCommand(CreateInput input) {
        try {
            return PlaceholderUtil.render(input.commandText(), input.variables());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
    }

    private BatchTaskEntity saveNewTask(AppUserDetails user, String clientIp, String command,
                                        Map<String, String> variables, int timeout, List<HostEntity> hosts,
                                        BatchTaskEntity.Status status) {
        try {
            BatchTaskEntity task = new BatchTaskEntity();
            task.setCommandText(command);
            task.setVariablesJson(MAPPER.writeValueAsString(variables == null ? Map.of() : variables));
            task.setTimeoutSec(timeout);
            task.setStatus(status);
            task.setTotalHosts(hosts.size());
            task.setUserId(user.getId());
            task.setUsername(user.getUsername());
            task.setClientIp(clientIp);
            task = taskRepo.save(task);
            List<BatchTaskResultEntity> rows = new ArrayList<>(hosts.size());
            for (HostEntity h : hosts) {
                BatchTaskResultEntity r = new BatchTaskResultEntity();
                r.setTaskId(task.getId());
                r.setHostId(h.getId());
                r.setHostName(h.getName());
                r.setHostEndpoint(h.getHostname() + ":" + h.getPort());
                r.setStatus(BatchTaskResultEntity.Status.PENDING);
                rows.add(r);
            }
            resultRepo.saveAll(rows); // v0.6.5：一次批量落库，替代 100 台 = 100 次 save
            return task;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 包级供测试直接驱动（取消链路端到端用例）。 */
    void runTask(Long taskId, List<HostEntity> hosts, String command, int timeout, AppUserDetails user) {
        try {
            List<Thread> workers = new ArrayList<>();
            for (HostEntity host : hosts) {
                workers.add(Thread.ofVirtual().name("batch-" + taskId + "-h" + host.getId()).start(() -> {
                    // v0.8（F12）检查点 A：抢并发槽前已取消 → 直接判 CANCELLED，不占全局并发
                    if (cancelRequestedTasks.contains(taskId)) {
                        skipHost(taskId, host);
                        return;
                    }
                    try {
                        globalLimiter.acquireUninterruptibly();
                    } catch (Exception ignore) {}
                    try {
                        // v0.8（F12）检查点 B：排队等到信号量后才取消的同样短路
                        if (cancelRequestedTasks.contains(taskId)) {
                            skipHost(taskId, host);
                            return;
                        }
                        runOnHost(taskId, host, command, timeout,
                                () -> cancelRequestedTasks.contains(taskId));
                    } finally {
                        globalLimiter.release();
                    }
                }));
            }
            for (Thread w : workers) w.join();
            // v0.7：收尾本身失败（DB 抖动等）不再让任务停留 RUNNING 最长 24h 等
            // 每日清理——立即兜底修正为 PARTIAL（语义与"服务重启遗留 RUNNING"一致）
            try {
                finalizeTask(taskId, user);
            } catch (RuntimeException e) {
                log.error("批量任务 #{} 收尾失败，执行兜底修正", taskId, e);
                safeFallbackFinalize(taskId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            // null 防护：runTask 可被测试直接驱动（未经 createInternal 占位）
            AtomicInteger running = runningByUser.get(user.getId());
            if (running != null) running.decrementAndGet();
            cancelRequestedTasks.remove(taskId); // 收尾后清除，防长期运行膨胀
        }
    }

    /** v0.8（F12）：取消短路——主机未执行，结果行直接置 CANCELLED */
    private void skipHost(Long taskId, HostEntity host) {
        updateResult(taskId, host.getId(), r -> {
            r.setStatus(BatchTaskResultEntity.Status.CANCELLED);
            r.setErrorMsg("任务已取消");
        });
    }

    private void runOnHost(Long taskId, HostEntity host, String command, int timeout,
                           java.util.function.BooleanSupplier cancelled) {
        long start = System.currentTimeMillis();
        updateResult(taskId, host.getId(), r -> r.setStatus(BatchTaskResultEntity.Status.RUNNING));
        BatchTaskResultEntity.Status status;
        Integer exitCode = null;
        String stdout = "", stderr = "", errorMsg = null;
        boolean timedOut = false;
        try {
            ExecResult result = sshService.exec(host, hostService.loadCredential(host), command, timeout,
                    props.getBatch().getOutputLimitBytes(),
                    (hostId, fp) -> hostService.persistFingerprint(hostId, fp),
                    cancelled);
            exitCode = result.exitCode();
            stdout = result.stdout();
            stderr = result.stderr();
            timedOut = result.timedOut();
            if (result.cancelled()) {
                // v0.8（F12）：exec 等待期任务被取消、通道已关闭——判 CANCELLED，
                // 已收到的部分输出照常保存（先于超时/退出码判定：取消语义优先）
                status = BatchTaskResultEntity.Status.CANCELLED;
            } else if (timedOut) {
                status = BatchTaskResultEntity.Status.TIMEOUT;
            } else if (result.ok()) {
                status = BatchTaskResultEntity.Status.SUCCESS;
            } else {
                status = BatchTaskResultEntity.Status.FAILED;
            }
            if (result.truncated()) {
                stdout += "\n...[输出超过上限已截断]";
            }
            if (errorMsg == null && result.error() != null) {
                errorMsg = result.error(); // exec 通道异常原因透传，避免 FAILED 行无任何提示（v0.5.2）
            }
        } catch (SshErrorCode.SshException e) {
            status = BatchTaskResultEntity.Status.FAILED;
            errorMsg = e.getCode().name() + ": " + e.getMessage();
        } catch (Exception e) {
            status = BatchTaskResultEntity.Status.FAILED;
            errorMsg = e.getMessage();
        }
        long duration = System.currentTimeMillis() - start;
        final BatchTaskResultEntity.Status st = status;
        boolean finalTimedOut = timedOut;
        int finalTimeout = timeout;
        Integer finalExit = exitCode;
        String finalOut = stdout, finalErr = stderr, finalMsg = errorMsg;
        updateResult(taskId, host.getId(), r -> {
            r.setStatus(st);
            r.setExitCode(finalExit);
            r.setDurationMs(duration);
            r.setStdout(finalOut);
            r.setStderr(finalErr);
            if (st == BatchTaskResultEntity.Status.CANCELLED) {
                r.setErrorMsg("任务已取消（执行中中止）");
            } else if (finalTimedOut) {
                r.setErrorMsg("命令执行超时（" + finalTimeout + "s），已终止");
            } else if (finalMsg != null) {
                r.setErrorMsg(truncate(finalMsg, 512));
            }
        });
    }

    /** 包级供测试直接驱动收尾路径（Webhook 事件构造与兜底入口） */
    void finalizeTask(Long taskId, AppUserDetails user) {
        // v0.7：收尾事务内取事件字段（任务实体本就在此加载），提交后再异步推送 Webhook——
        // 推送在事务外，接收端与日志看到的一定是已提交的最终状态
        WebhookService.BatchFinishedEvent[] event = new WebhookService.BatchFinishedEvent[1];
        tx.executeWithoutResult(t -> {
            // v0.6.1：状态投影，不再加载 stdout/stderr LOB（原先任务收尾全量取回所有主机输出）
            List<BatchTaskResultEntity.Status> statuses = resultRepo.findStatusesByTaskId(taskId);
            int success = 0, failed = 0, timeoutCount = 0, cancelledCount = 0;
            for (BatchTaskResultEntity.Status s : statuses) {
                switch (s) {
                    case SUCCESS -> success++;
                    case TIMEOUT -> timeoutCount++;
                    case CANCELLED -> cancelledCount++; // v0.8：取消行单独计数，不计入 failed
                    case FAILED, PENDING, RUNNING -> failed++;
                }
            }
            final int ok = success, bad = failed, to = timeoutCount, cn = cancelledCount;
            taskRepo.findById(taskId).ifPresent(task -> {
                task.setSuccessCount(ok);
                task.setFailedCount(bad);
                task.setTimeoutCount(to);
                task.setCancelledCount(cn);
                // v0.8：存在被取消的结果行 → 整任务判 CANCELLED（用户意图优先于部分成功）；
                // 取消请求晚于全部 worker 结束到达的竞态（cn=0）按实际结果正常收尾
                task.setStatus(cn > 0 ? BatchTaskEntity.Status.CANCELLED
                        : bad == 0 && to == 0
                        ? BatchTaskEntity.Status.FINISHED : BatchTaskEntity.Status.PARTIAL);
                task.setFinishedAt(Instant.now());
                taskRepo.save(task);
                event[0] = new WebhookService.BatchFinishedEvent(taskId, task.getStatus().name(),
                        task.getUsername(), task.getTotalHosts(), ok, bad, to, cn,
                        task.getCreatedAt(), task.getFinishedAt());
            });
            log.info("批量任务 #{} 完成: 成功 {} / 失败 {} / 超时 {} / 取消 {}", taskId, ok, bad, to, cn);
        });
        // 关闭（url 空）时内部直接返回；null 仅在任务行已消失时出现（如并发清理删除）
        if (event[0] != null) webhook.notifyBatchFinished(event[0]);
    }

    /** 收尾异常的兜底修正：任务标 PARTIAL + 遗留 PENDING/RUNNING 结果行批 FAILED。
     *  自身失败仅日志（DB 已不可用的极端情形），留给每日清理作最后防线。
     *  包级供测试直接驱动。 */
    void safeFallbackFinalize(Long taskId) {
        try {
            tx.executeWithoutResult(t -> {
                taskRepo.markByIds(List.of(taskId), BatchTaskEntity.Status.PARTIAL, Instant.now());
                resultRepo.failPendingByTaskIds(List.of(taskId), "任务收尾失败（服务端兜底修正）");
            });
            log.warn("批量任务 #{} 已兜底修正为 PARTIAL", taskId);
        } catch (RuntimeException e) {
            log.error("批量任务 #{} 兜底修正也失败，等待每日清理修正状态", taskId, e);
        }
    }

    private void updateResult(Long taskId, Long hostId, java.util.function.Consumer<BatchTaskResultEntity> mutator) {
        tx.executeWithoutResult(t -> {
            resultRepo.findByTaskIdAndHostIdIn(taskId, List.of(hostId)).forEach(r -> {
                mutator.accept(r);
                resultRepo.save(r);
            });
        });
    }

    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }

    // ---------- 查询 ----------

    public BatchTaskEntity get(Long id, AppUserDetails user) {
        BatchTaskEntity task = taskRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + id));
        if (!user.isAdmin() && !task.getUserId().equals(user.getId())) {
            throw new SecurityException("无权查看该任务");
        }
        return task;
    }

    /** 单台主机结果的完整输出（v0.3.3 按需加载）：权限沿用任务级校验，task_id 双重约束 */
    public BatchTaskResultEntity result(Long taskId, Long resultId, AppUserDetails user) {
        get(taskId, user); // 属主/ADMIN 校验，否则 SecurityException
        return resultRepo.findByTaskIdAndId(taskId, resultId)
                .orElseThrow(() -> new IllegalArgumentException("结果不存在: " + resultId));
    }

    /** 详情轮询投影（v0.6.1）：stdout/stderr 只取头部预览与全文长度，不加载 LOB */
    public List<BatchResultPreview> previews(Long taskId, int previewChars) {
        return resultRepo.findPreviewsByTaskId(taskId, previewChars);
    }

    /** v0.6.9：历史列表改投影——commandText 只取 DB 侧 substring 121 字符，列表页不再
     *  加载 commandText/variablesJson LOB（控制器随后折叠空白 + 120 截断）。排序固化在
     *  查询里，Pageable 只做分页。非法 status 沿用 valueOf 的 400 语义。 */
    public org.springframework.data.domain.Page<org.webshell.domain.BatchListRow> list(
            AppUserDetails user, String status, int page, int size) {
        org.springframework.data.domain.Pageable pageable = org.springframework.data.domain.PageRequest.of(
                Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        var st = status == null || status.isBlank()
                ? null : BatchTaskEntity.Status.valueOf(status.trim());
        if (st == null) {
            return user.isAdmin()
                    ? taskRepo.findListRows(pageable)
                    : taskRepo.findListRowsByUserId(user.getId(), pageable);
        }
        return user.isAdmin()
                ? taskRepo.findListRowsByStatus(st, pageable)
                : taskRepo.findListRowsByUserIdAndStatus(user.getId(), st, pageable);
    }

    // ---------- 定期清理（F6.6：90 天） ----------

    @Scheduled(cron = "0 30 3 * * *")
    public void cleanup() {
        Instant before = Instant.now().minusSeconds(props.getBatch().getRetentionDays() * 86400L);
        // 服务重启遗留的 RUNNING 任务标记为 PARTIAL；其结果行一并批修正为 FAILED（v0.5.3，不再以假"执行中"展示）
        // v0.6.8：id 投影 + 批量 UPDATE，不再整实体加载 commandText/variablesJson LOB 逐条 save
        List<Long> staleRunning = taskRepo.findIdsByStatusAndCreatedAtBefore(
                BatchTaskEntity.Status.RUNNING, Instant.now().minusSeconds(86400));
        if (!staleRunning.isEmpty()) {
            taskRepo.markByIds(staleRunning, BatchTaskEntity.Status.PARTIAL, Instant.now());
            resultRepo.failPendingByTaskIds(staleRunning, "服务重启中断");
        }
        // v0.5.1：过期任务的结果与任务行各一条批删语句（原先逐任务读出结果再删，2N 条 SQL）
        // v0.6.2：REJECTED 同样纳入过期清理（原先永不回收，被拒记录无限膨胀；无结果行，批删自然空操作）
        // v0.6.5：过期任务只取 id 投影，不再整实体加载 commandText/variablesJson LOB
        List<Long> expired = new ArrayList<>();
        expired.addAll(taskRepo.findIdsByStatusAndCreatedAtBefore(BatchTaskEntity.Status.FINISHED, before));
        expired.addAll(taskRepo.findIdsByStatusAndCreatedAtBefore(BatchTaskEntity.Status.PARTIAL, before));
        expired.addAll(taskRepo.findIdsByStatusAndCreatedAtBefore(BatchTaskEntity.Status.REJECTED, before));
        if (!expired.isEmpty()) {
            tx.executeWithoutResult(t -> {
                resultRepo.deleteByTaskIdIn(expired);
                taskRepo.deleteAllByIdInBatch(expired);
            });
        }
        log.info("批量任务清理完成（保留 {} 天）", props.getBatch().getRetentionDays());
    }

    @PreDestroy
    public void shutdown() {
        // 应用停止时不再等待任务；遗留 RUNNING 由启动/清理任务修正
    }
}
