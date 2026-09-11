package org.webshell.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.BatchResultPreview;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.BatchTaskResultEntity;
import org.webshell.security.AppUserDetails;
import org.webshell.service.BatchService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 批量执行（F6）：创建/详情（轮询）/历史/重跑/单结果全文（v0.3.3）。 */
@RestController
@RequestMapping("/api/batch-tasks")
public class BatchTaskController {

    /** 详情轮询中 stdout/stderr 的预览长度（字符） */
    static final int PREVIEW_CHARS = 2048;

    record CreateRequest(
            @NotBlank String commandText,
            Map<String, String> variables,
            @NotEmpty List<Long> hostIds,
            Integer timeoutSec) {}

    private final BatchService batchService;
    private final org.webshell.config.AppProperties props;

    public BatchTaskController(BatchService batchService, org.webshell.config.AppProperties props) {
        this.batchService = batchService;
        this.props = props;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody CreateRequest req, Authentication auth,
                                      HttpServletRequest request) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        BatchTaskEntity task = batchService.create(user, clientIp(request),
                new BatchService.CreateInput(req.commandText(), req.variables(), req.hostIds(), req.timeoutSec()));
        return Map.of("taskId", task.getId(), "status", task.getStatus().name(), "total", task.getTotalHosts());
    }

    /**
     * 任务详情（F6.5 轮询）。v0.3.3：stdout/stderr 只回头部预览（PREVIEW_CHARS 字符），
     * 附全文长度与截断标志——RUNNING 期间前端每 2s 轮询一次，此前每次返回全部主机的
     * 完整输出（单主机上限 1MB × 最多 max-hosts 台），带宽与序列化开销随任务规模放大。
     * v0.6.1：预览与长度进一步下推为 DB 投影（SUBSTRING/LENGTH），查询本身不再加载 LOB 全文。
     * 完整输出走按需的单结果接口。
     */
    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable Long id, Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        BatchTaskEntity task = batchService.get(id, user);
        List<Map<String, Object>> results = batchService.previews(id, PREVIEW_CHARS).stream()
                .map(BatchTaskController::resultPreview).toList();
        Map<String, Object> out = new HashMap<>();
        out.put("id", task.getId());
        out.put("commandText", task.getCommandText());
        out.put("timeoutSec", task.getTimeoutSec());
        out.put("status", task.getStatus().name());
        out.put("total", task.getTotalHosts());
        out.put("success", task.getSuccessCount());
        out.put("failed", task.getFailedCount());
        out.put("timeout", task.getTimeoutCount());
        out.put("username", task.getUsername());
        out.put("clientIp", task.getClientIp() == null ? "" : task.getClientIp());
        out.put("createdAt", task.getCreatedAt().toString());
        out.put("finishedAt", task.getFinishedAt() == null ? "" : task.getFinishedAt().toString());
        out.put("cancelRequested", task.isCancelRequested()); // v0.8：取消已请求、收尾未完成的过渡态
        out.put("cancelled", task.getCancelledCount());
        out.put("results", results);
        return out;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size,
                                    Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        // v0.6.9：投影行（commandPreview ≤121 字符），列表页不再加载 LOB 全文
        var result = batchService.list(user, status, page, size);
        List<Map<String, Object>> items = result.getContent().stream().map(t -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", t.id());
            m.put("commandText", preview(t.commandPreview() == null ? "" : t.commandPreview()));
            m.put("status", t.status().name());
            m.put("total", t.totalHosts());
            m.put("success", t.successCount());
            m.put("failed", t.failedCount());
            m.put("timeout", t.timeoutCount());
            m.put("cancelled", t.cancelledCount());
            m.put("username", t.username());
            m.put("createdAt", t.createdAt().toString());
            m.put("finishedAt", t.finishedAt() == null ? "" : t.finishedAt().toString());
            return m;
        }).toList();
        Map<String, Object> out = new HashMap<>();
        out.put("items", items);
        out.put("page", result.getNumber());
        out.put("totalPages", result.getTotalPages());
        out.put("totalElements", result.getTotalElements());
        return out;
    }

    @PostMapping("/{id}/rerun")
    public Map<String, Object> rerun(@PathVariable Long id, Authentication auth, HttpServletRequest request) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        BatchTaskEntity task = batchService.rerun(id, user, clientIp(request));
        return Map.of("taskId", task.getId(), "status", task.getStatus().name());
    }

    /** v0.8（F12）：取消运行中的任务（属主/ADMIN；未开始的主机不再执行，进行中的命令中止）。
     *  返回的 status 仍是收尾前的 RUNNING——实际状态由收尾聚合为 CANCELLED 后经详情轮询可见。 */
    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable Long id, Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        BatchTaskEntity task = batchService.cancel(id, user);
        return Map.of("taskId", task.getId(), "status", task.getStatus().name(),
                "cancelRequested", true);
    }

    /** 单台主机结果的完整输出（v0.3.3 按需加载）；权限沿用任务属主/ADMIN（S11） */
    @GetMapping("/{id}/results/{resultId}")
    public Map<String, Object> resultFull(@PathVariable Long id, @PathVariable Long resultId,
                                          Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        BatchTaskResultEntity r = batchService.result(id, resultId, user);
        Map<String, Object> m = new HashMap<>();
        m.put("id", r.getId());
        m.put("taskId", r.getTaskId());
        m.put("hostName", r.getHostName());
        m.put("stdout", r.getStdout() == null ? "" : r.getStdout());
        m.put("stderr", r.getStderr() == null ? "" : r.getStderr());
        return m;
    }

    /** 详情列表中的结果映射（v0.6.1 输入改为 DB 投影）：预览/长度/截断标志语义与 v0.3.3 一致 */
    static Map<String, Object> resultPreview(BatchResultPreview r) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", r.id());
        m.put("hostId", r.hostId());
        m.put("hostName", r.hostName());
        m.put("hostEndpoint", r.hostEndpoint());
        m.put("status", r.status().name());
        m.put("exitCode", r.exitCode());
        m.put("durationMs", r.durationMs());
        m.put("errorMsg", r.errorMsg() == null ? "" : r.errorMsg());
        m.put("stdout", r.stdoutPreview() == null ? "" : r.stdoutPreview());
        m.put("stderr", r.stderrPreview() == null ? "" : r.stderrPreview());
        m.put("stdoutLen", r.stdoutLen() == null ? 0 : r.stdoutLen());
        m.put("stderrLen", r.stderrLen() == null ? 0 : r.stderrLen());
        m.put("stdoutTruncated", r.stdoutLen() != null && r.stdoutLen() > PREVIEW_CHARS);
        m.put("stderrTruncated", r.stderrLen() != null && r.stderrLen() > PREVIEW_CHARS);
        return m;
    }

    private String preview(String s) {
        String oneLine = s.replaceAll("\\s+", " ");
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "..." : oneLine;
    }

    /** v0.6.10：经 ClientIps 统一解析（可信代理感知，XFF 默认不采信） */
    private String clientIp(HttpServletRequest req) {
        return org.webshell.security.ClientIps.resolve(req, props.getSecurity().getTrustedProxies());
    }
}
