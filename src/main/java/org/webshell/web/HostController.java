package org.webshell.web;

import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.HostBulkService;
import org.webshell.service.HostService;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/** 主机管理（F2）：GET 永不回传凭据（5.1）。 */
@RestController
@RequestMapping("/api/hosts")
public class HostController {

    record HostRequest(
            @NotBlank String name,
            @NotBlank String hostname,
            int port,
            @NotBlank String sshUsername,
            String authType,      // PASSWORD | KEY
            String secret,        // 新增/修改时必填；修改时可空=不变
            String keyPassphrase,
            boolean allowRecording,
            String groupName,
            String remark,
            List<Long> aclUserIds // 仅 ADMIN 生效
    ) {}

    private final HostService hostService;
    private final HostBulkService bulkService;
    private final UserRepo userRepo;

    public HostController(HostService hostService, HostBulkService bulkService, UserRepo userRepo) {
        this.hostService = hostService;
        this.bulkService = bulkService;
        this.userRepo = userRepo;
    }

    @GetMapping
    public List<Map<String, Object>> list(Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        // v0.6.7：投影行替代整实体——列表只需要 hasCredential 布尔，不再加载凭据 LOB
        List<org.webshell.domain.HostListRow> hosts = hostService.hostListRows(user);
        // v0.5.1：属主名与 ACL 批量取回（原先逐台 findById/findByHostId，1+2N 条 SQL）；
        // v0.6.9：属主名走用户投影（原 findAllById 会加载 passwordHash/TOTP 密文等敏感列）
        java.util.Set<Long> ownerIds = new java.util.HashSet<>();
        for (var h : hosts) ownerIds.add(h.ownerId());
        java.util.Map<Long, String> ownerNames = new java.util.HashMap<>();
        for (org.webshell.domain.UserListRow u : userRepo.findByIdIn(ownerIds)) {
            ownerNames.put(u.getId(), u.getUsername());
        }
        java.util.Map<Long, List<Long>> aclByHost = user.isAdmin()
                ? hostService.aclUserIdsByHost(hosts.stream().map(org.webshell.domain.HostListRow::id).toList())
                : java.util.Map.of();
        List<Map<String, Object>> out = new java.util.ArrayList<>(hosts.size());
        for (var h : hosts) {
            Map<String, Object> m = new java.util.HashMap<>();
            m.put("id", h.id());
            m.put("name", h.name());
            m.put("hostname", h.hostname());
            m.put("port", h.port());
            m.put("sshUsername", h.sshUsername());
            m.put("authType", h.authType().name());
            m.put("allowRecording", h.allowRecording());
            m.put("groupName", h.groupName() == null ? "" : h.groupName());
            m.put("remark", h.remark() == null ? "" : h.remark());
            m.put("fingerprint", h.hostKeyFingerprint() == null ? "" : h.hostKeyFingerprint());
            m.put("hasCredential", h.hasCredential());
            m.put("lastCheckStatus", h.lastCheckStatus() == null ? "" : h.lastCheckStatus());
            m.put("lastCheckAt", h.lastCheckAt() == null ? "" : h.lastCheckAt().toString());
            m.put("owner", ownerNames.getOrDefault(h.ownerId(), "?"));
            // v0.5.2：前端据此显隐编辑/删除按钮（安全边界在后端 getOwnedHost）
            m.put("mine", user.isAdmin() || h.ownerId() != null && h.ownerId().equals(user.getId()));
            m.put("aclUserIds", user.isAdmin() ? aclByHost.getOrDefault(h.id(), List.of()) : List.of());
            out.add(m);
        }
        return out;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody HostRequest req, Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        HostEntity h = hostService.create(user, req.name(), req.hostname(),
                req.port() <= 0 ? 22 : req.port(), req.sshUsername(),
                parseAuth(req.authType()), req.secret(), req.keyPassphrase(),
                req.allowRecording(), req.groupName(), req.remark(),
                user.isAdmin() ? req.aclUserIds() : null);
        return Map.of("id", h.getId());
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody HostRequest req, Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        hostService.update(user, id, req.name(), req.hostname(),
                req.port() <= 0 ? 22 : req.port(), req.sshUsername(),
                parseAuth(req.authType()), req.secret(), req.keyPassphrase(),
                req.allowRecording(), req.groupName(), req.remark(),
                user.isAdmin() ? req.aclUserIds() : null);
        return Map.of("ok", true);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id, Authentication auth) {
        hostService.delete((AppUserDetails) auth.getPrincipal(), id);
        return Map.of("ok", true);
    }

    @PostMapping("/{id}/test")
    public HostService.TestResult test(@PathVariable Long id, Authentication auth) {
        return hostService.test((AppUserDetails) auth.getPrincipal(), id);
    }

    // ---------- F10（v0.5）：主机批量导入/导出 + 连通性巡检 ----------

    record ImportRequest(String csv, Boolean dryRun) {}

    record CheckRequest(List<Long> hostIds) {}

    /** 主机清单 CSV 导出（仅 ADMIN；不含凭据，S18） */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(Authentication auth) {
        byte[] body = bulkService.exportCsv((AppUserDetails) auth.getPrincipal());
        String filename = "webshell-hosts-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".csv";
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + filename)
                .body(body);
    }

    /** CSV 导入（仅 ADMIN）：dryRun=true 只返回逐行校验报告，false 应用 OK 行 */
    @PostMapping("/import")
    public HostBulkService.ImportReport importHosts(@RequestBody ImportRequest req, Authentication auth) {
        return bulkService.importCsv((AppUserDetails) auth.getPrincipal(),
                req.csv(), !Boolean.FALSE.equals(req.dryRun()));
    }

    /** 批量连通性巡检（F10.3）：并发测试所选主机并回填 last_check_* */
    @PostMapping("/check")
    public List<HostBulkService.CheckResult> check(@RequestBody CheckRequest req, Authentication auth) {
        return bulkService.check((AppUserDetails) auth.getPrincipal(), req.hostIds());
    }

    /** v0.6.11：认证类型严格解析——非法值此前静默归为 PASSWORD（KEY 主机传错值会静默改认证类型），现返回 400 */
    static HostEntity.AuthType parseAuth(String s) {
        if (s == null || s.isBlank()) return HostEntity.AuthType.PASSWORD;
        if ("KEY".equalsIgnoreCase(s.trim())) return HostEntity.AuthType.KEY;
        if ("PASSWORD".equalsIgnoreCase(s.trim())) return HostEntity.AuthType.PASSWORD;
        throw new IllegalArgumentException("认证类型必须为 PASSWORD 或 KEY");
    }
}
