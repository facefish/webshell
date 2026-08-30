package org.webshell.web;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.HostEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.HostService;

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
    private final UserRepo userRepo;

    public HostController(HostService hostService, UserRepo userRepo) {
        this.hostService = hostService;
        this.userRepo = userRepo;
    }

    @GetMapping
    public List<Map<String, Object>> list(Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (HostEntity h : hostService.listVisible(user)) {
            Map<String, Object> m = new java.util.HashMap<>();
            m.put("id", h.getId());
            m.put("name", h.getName());
            m.put("hostname", h.getHostname());
            m.put("port", h.getPort());
            m.put("sshUsername", h.getSshUsername());
            m.put("authType", h.getAuthType().name());
            m.put("allowRecording", h.isAllowRecording());
            m.put("groupName", h.getGroupName() == null ? "" : h.getGroupName());
            m.put("remark", h.getRemark() == null ? "" : h.getRemark());
            m.put("fingerprint", h.getHostKeyFingerprint() == null ? "" : h.getHostKeyFingerprint());
            m.put("owner", userRepo.findById(h.getOwnerId()).map(u -> u.getUsername()).orElse("?"));
            m.put("aclUserIds", user.isAdmin() ? hostService.aclUserIds(h.getId()) : List.of());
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

    private HostEntity.AuthType parseAuth(String s) {
        return "KEY".equalsIgnoreCase(s) ? HostEntity.AuthType.KEY : HostEntity.AuthType.PASSWORD;
    }
}
