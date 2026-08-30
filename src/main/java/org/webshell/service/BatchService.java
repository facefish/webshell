package org.webshell.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.config.AppProperties;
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

    private final Semaphore globalLimiter;
    private final Map<Long, AtomicInteger> runningByUser = new ConcurrentHashMap<>();

    public BatchService(BatchTaskRepo taskRepo, BatchTaskResultRepo resultRepo,
                        HostService hostService, SshConnectionService sshService,
                        AuditService audit, AppProperties props, TransactionTemplate tx) {
        this.taskRepo = taskRepo;
        this.resultRepo = resultRepo;
        this.hostService = hostService;
        this.sshService = sshService;
        this.audit = audit;
        this.props = props;
        this.tx = tx;
        this.globalLimiter = new Semaphore(props.getBatch().getConcurrency());
    }

    public record CreateInput(String commandText, Map<String, String> variables,
                              List<Long> hostIds, Integer timeoutSec) {}

    /** 创建并执行；返回任务（可能为 REJECTED） */
    public BatchTaskEntity create(AppUserDetails user, String clientIp, CreateInput input) {
        // ---- 参数校验（S13）----
        if (input.commandText() == null || input.commandText().isBlank()) {
            throw new IllegalArgumentException("命令内容不能为空");
        }
        List<Long> hostIds = input.hostIds() == null ? List.of() : input.hostIds().stream().distinct().toList();
        if (hostIds.isEmpty()) throw new IllegalArgumentException("请至少选择一台主机");
        if (hostIds.size() > props.getBatch().getMaxHosts()) {
            throw new IllegalArgumentException("单任务主机数上限 " + props.getBatch().getMaxHosts());
        }
        int timeout = input.timeoutSec() == null ? props.getBatch().getDefaultTimeoutSec() : input.timeoutSec();
        if (timeout < 1) timeout = props.getBatch().getDefaultTimeoutSec();
        final int timeoutSec = Math.min(timeout, props.getBatch().getMaxTimeoutSec());
        final String rendered = renderCommand(input);

        // ---- 授权校验：任一主机不可见 → 整单拒绝（S11）----
        List<HostEntity> hosts = new ArrayList<>();
        for (Long id : hostIds) {
            try {
                hosts.add(hostService.getVisibleHost(id, user));
            } catch (Exception e) {
                BatchTaskEntity rejected = tx.execute(t -> saveNewTask(user, clientIp, rendered,
                        input.variables(), timeoutSec, List.of(), BatchTaskEntity.Status.REJECTED));
                audit.log(user, "BATCH_REJECTED", "包含未授权主机 #" + id + "，整单拒绝");
                return rejected;
            }
        }

        // ---- 运行中任务数限制（S13）----
        AtomicInteger running = runningByUser.computeIfAbsent(user.getId(), k -> new AtomicInteger());
        if (running.get() >= props.getBatch().getPerUserRunning()) {
            throw new IllegalArgumentException("运行中任务数已达上限（" + props.getBatch().getPerUserRunning() + "）");
        }

        BatchTaskEntity task = tx.execute(t -> saveNewTask(user, clientIp, rendered,
                input.variables(), timeoutSec, hosts, BatchTaskEntity.Status.RUNNING));
        Long taskId = task.getId();
        audit.log(user, "BATCH_CREATED", "任务 #" + taskId + " 命令: " + rendered + "，主机 " + hosts.size() + " 台");

        running.incrementAndGet();
        Thread.ofVirtual().name("batch-" + taskId).start(() -> runTask(taskId, hosts, rendered, timeoutSec, user));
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
            for (HostEntity h : hosts) {
                BatchTaskResultEntity r = new BatchTaskResultEntity();
                r.setTaskId(task.getId());
                r.setHostId(h.getId());
                r.setHostName(h.getName());
                r.setHostEndpoint(h.getHostname() + ":" + h.getPort());
                r.setStatus(BatchTaskResultEntity.Status.PENDING);
                resultRepo.save(r);
            }
            return task;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void runTask(Long taskId, List<HostEntity> hosts, String command, int timeout, AppUserDetails user) {
        try {
            List<Thread> workers = new ArrayList<>();
            for (HostEntity host : hosts) {
                workers.add(Thread.ofVirtual().name("batch-" + taskId + "-h" + host.getId()).start(() -> {
                    try {
                        globalLimiter.acquireUninterruptibly();
                    } catch (Exception ignore) {}
                    try {
                        runOnHost(taskId, host, command, timeout);
                    } finally {
                        globalLimiter.release();
                    }
                }));
            }
            for (Thread w : workers) w.join();
            finalizeTask(taskId, user);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            runningByUser.get(user.getId()).decrementAndGet();
        }
    }

    private void runOnHost(Long taskId, HostEntity host, String command, int timeout) {
        long start = System.currentTimeMillis();
        updateResult(taskId, host.getId(), r -> r.setStatus(BatchTaskResultEntity.Status.RUNNING));
        BatchTaskResultEntity.Status status;
        Integer exitCode = null;
        String stdout = "", stderr = "", errorMsg = null;
        boolean timedOut = false;
        try {
            ExecResult result = sshService.exec(host, hostService.loadCredential(host), command, timeout,
                    props.getBatch().getOutputLimitBytes(),
                    (hostId, fp) -> hostService.persistFingerprint(hostId, fp));
            exitCode = result.exitCode();
            stdout = result.stdout();
            stderr = result.stderr();
            timedOut = result.timedOut();
            if (timedOut) {
                status = BatchTaskResultEntity.Status.TIMEOUT;
            } else if (result.ok()) {
                status = BatchTaskResultEntity.Status.SUCCESS;
            } else {
                status = BatchTaskResultEntity.Status.FAILED;
            }
            if (result.truncated()) {
                stdout += "\n...[输出超过上限已截断]";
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
            if (finalTimedOut) {
                r.setErrorMsg("命令执行超时（" + finalTimeout + "s），已终止");
            } else if (finalMsg != null) {
                r.setErrorMsg(truncate(finalMsg, 512));
            }
        });
    }

    private void finalizeTask(Long taskId, AppUserDetails user) {
        tx.executeWithoutResult(t -> {
            List<BatchTaskResultEntity> results = resultRepo.findByTaskIdOrderByIdAsc(taskId);
            int success = 0, failed = 0, timeoutCount = 0;
            for (BatchTaskResultEntity r : results) {
                switch (r.getStatus()) {
                    case SUCCESS -> success++;
                    case TIMEOUT -> timeoutCount++;
                    case FAILED, PENDING, RUNNING -> failed++;
                }
            }
            final int ok = success, bad = failed, to = timeoutCount;
            taskRepo.findById(taskId).ifPresent(task -> {
                task.setSuccessCount(ok);
                task.setFailedCount(bad);
                task.setTimeoutCount(to);
                task.setStatus(bad == 0 && to == 0
                        ? BatchTaskEntity.Status.FINISHED : BatchTaskEntity.Status.PARTIAL);
                task.setFinishedAt(Instant.now());
                taskRepo.save(task);
            });
            log.info("批量任务 #{} 完成: 成功 {} / 失败 {} / 超时 {}", taskId, ok, bad, to);
        });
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

    public List<BatchTaskResultEntity> results(Long taskId) {
        return resultRepo.findByTaskIdOrderByIdAsc(taskId);
    }

    public org.springframework.data.domain.Page<BatchTaskEntity> list(AppUserDetails user, String status,
                                                                     int page, int size) {
        org.springframework.data.domain.Pageable pageable = org.springframework.data.domain.PageRequest.of(
                Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "createdAt"));
        org.springframework.data.jpa.domain.Specification<BatchTaskEntity> spec = (root, q, cb) -> {
            var predicates = new ArrayList<jakarta.persistence.criteria.Predicate>();
            if (!user.isAdmin()) predicates.add(cb.equal(root.get("userId"), user.getId()));
            if (status != null && !status.isBlank()) {
                predicates.add(cb.equal(root.get("status"), BatchTaskEntity.Status.valueOf(status)));
            }
            return cb.and(predicates.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
        return taskRepo.findAll(spec, pageable);
    }

    /** 相同参数重跑（F6.6） */
    public BatchTaskEntity rerun(Long id, AppUserDetails user, String clientIp) {
        BatchTaskEntity old = get(id, user);
        List<Long> hostIds = results(old.getId()).stream().map(BatchTaskResultEntity::getHostId).distinct().toList();
        Map<String, String> vars;
        try {
            vars = MAPPER.readValue(old.getVariablesJson(),
                    MAPPER.getTypeFactory().constructMapType(HashMap.class, String.class, String.class));
        } catch (Exception e) {
            vars = Map.of();
        }
        return create(user, clientIp, new CreateInput(old.getCommandText(), vars, hostIds, old.getTimeoutSec()));
    }

    // ---------- 定期清理（F6.6：90 天） ----------

    @Scheduled(cron = "0 30 3 * * *")
    public void cleanup() {
        Instant before = Instant.now().minusSeconds(props.getBatch().getRetentionDays() * 86400L);
        List<BatchTaskEntity> stale = taskRepo.findByStatusAndCreatedAtBefore(BatchTaskEntity.Status.RUNNING, Instant.now().minusSeconds(86400));
        // 服务重启遗留的 RUNNING 任务标记为 PARTIAL
        for (BatchTaskEntity t : stale) {
            t.setStatus(BatchTaskEntity.Status.PARTIAL);
            t.setFinishedAt(Instant.now());
            taskRepo.save(t);
        }
        taskRepo.findByStatusAndCreatedAtBefore(BatchTaskEntity.Status.FINISHED, before).forEach(t -> {
            resultRepo.deleteAll(resultRepo.findByTaskIdOrderByIdAsc(t.getId()));
            taskRepo.delete(t);
        });
        taskRepo.findByStatusAndCreatedAtBefore(BatchTaskEntity.Status.PARTIAL, before).forEach(t -> {
            resultRepo.deleteAll(resultRepo.findByTaskIdOrderByIdAsc(t.getId()));
            taskRepo.delete(t);
        });
        log.info("批量任务清理完成（保留 {} 天）", props.getBatch().getRetentionDays());
    }

    @PreDestroy
    public void shutdown() {
        // 应用停止时不再等待任务；遗留 RUNNING 由启动/清理任务修正
    }
}
