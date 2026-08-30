package org.webshell.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.BatchTaskResultEntity;
import org.webshell.security.AppUserDetails;
import org.webshell.service.BatchService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 批量执行（F6）：创建/详情（轮询）/历史/重跑。 */
@RestController
@RequestMapping("/api/batch-tasks")
public class BatchTaskController {

    record CreateRequest(
            @NotBlank String commandText,
            Map<String, String> variables,
            @NotEmpty List<Long> hostIds,
            Integer timeoutSec) {}

    private final BatchService batchService;

    public BatchTaskController(BatchService batchService) {
        this.batchService = batchService;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody CreateRequest req, Authentication auth,
                                      HttpServletRequest request) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        BatchTaskEntity task = batchService.create(user, clientIp(request),
                new BatchService.CreateInput(req.commandText(), req.variables(), req.hostIds(), req.timeoutSec()));
        return Map.of("taskId", task.getId(), "status", task.getStatus().name(), "total", task.getTotalHosts());
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable Long id, Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        BatchTaskEntity task = batchService.get(id, user);
        List<Map<String, Object>> results = batchService.results(id).stream().map(r -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", r.getId());
            m.put("hostId", r.getHostId());
            m.put("hostName", r.getHostName());
            m.put("hostEndpoint", r.getHostEndpoint());
            m.put("status", r.getStatus().name());
            m.put("exitCode", r.getExitCode());
            m.put("durationMs", r.getDurationMs());
            m.put("errorMsg", r.getErrorMsg() == null ? "" : r.getErrorMsg());
            m.put("stdout", r.getStdout() == null ? "" : r.getStdout());
            m.put("stderr", r.getStderr() == null ? "" : r.getStderr());
            return m;
        }).toList();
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
        out.put("results", results);
        return out;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size,
                                    Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        var result = batchService.list(user, status, page, size);
        List<Map<String, Object>> items = result.getContent().stream().map(t -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", t.getId());
            m.put("commandText", preview(t.getCommandText()));
            m.put("status", t.getStatus().name());
            m.put("total", t.getTotalHosts());
            m.put("success", t.getSuccessCount());
            m.put("failed", t.getFailedCount());
            m.put("timeout", t.getTimeoutCount());
            m.put("username", t.getUsername());
            m.put("createdAt", t.getCreatedAt().toString());
            m.put("finishedAt", t.getFinishedAt() == null ? "" : t.getFinishedAt().toString());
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

    private String preview(String s) {
        String oneLine = s.replaceAll("\\s+", " ");
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "..." : oneLine;
    }

    private String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        return xff != null && !xff.isBlank() ? xff.split(",")[0].trim() : req.getRemoteAddr();
    }
}
