package org.webshell.web;

import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;

import java.util.List;
import java.util.Map;

/** 用户管理（仅 ADMIN，URL 级别已限制）。 */
@RestController
@RequestMapping("/api/users")
public class UserController {

    record UserRequest(@NotBlank String username, @NotBlank String password, String role) {}
    record UserUpdateRequest(String password, String role, Boolean enabled) {}

    private final UserRepo userRepo;
    private final PasswordEncoder encoder;
    private final AuditService audit;

    public UserController(UserRepo userRepo, PasswordEncoder encoder, AuditService audit) {
        this.userRepo = userRepo;
        this.encoder = encoder;
        this.audit = audit;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return userRepo.findAll().stream().map(u -> Map.<String, Object>of(
                "id", u.getId(),
                "username", u.getUsername(),
                "role", u.getRole().name(),
                "enabled", u.isEnabled(),
                "totpEnabled", u.isTotpEnabled(),
                "createdAt", u.getCreatedAt().toString())).toList();
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody UserRequest req, Authentication auth) {
        if (userRepo.findByUsername(req.username().trim()).isPresent()) {
            throw new IllegalArgumentException("用户名已存在");
        }
        if (req.password().length() < 8) throw new IllegalArgumentException("密码至少 8 位");
        UserEntity u = new UserEntity();
        u.setUsername(req.username().trim());
        u.setPasswordHash(encoder.encode(req.password()));
        u.setRole("ADMIN".equalsIgnoreCase(req.role()) ? UserEntity.Role.ADMIN : UserEntity.Role.USER);
        u = userRepo.save(u);
        audit.log((AppUserDetails) auth.getPrincipal(), "USER_CREATED", "创建用户 " + u.getUsername());
        return Map.of("id", u.getId());
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody UserUpdateRequest req, Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        UserEntity u = userRepo.findById(id).orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        if (req.password() != null && !req.password().isBlank()) {
            if (req.password().length() < 8) throw new IllegalArgumentException("密码至少 8 位");
            u.setPasswordHash(encoder.encode(req.password()));
        }
        if (req.role() != null) {
            if (u.getId().equals(me.getId())) throw new IllegalArgumentException("不能修改自己的角色");
            u.setRole("ADMIN".equalsIgnoreCase(req.role()) ? UserEntity.Role.ADMIN : UserEntity.Role.USER);
        }
        if (req.enabled() != null) {
            if (u.getId().equals(me.getId())) throw new IllegalArgumentException("不能停用自己");
            u.setEnabled(req.enabled());
        }
        userRepo.save(u);
        audit.log(me, "USER_UPDATED", "更新用户 " + u.getUsername());
        return Map.of("ok", true);
    }

    /** 重置用户 2FA（F8.5）：用户丢失验证器时的管理端补救；旧"记住设备"Cookie 随开通时间清除而失效 */
    @PostMapping("/{id}/totp/reset")
    public Map<String, Object> resetTotp(@PathVariable Long id, Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        UserEntity u = userRepo.findById(id).orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        TotpController.wipeTotp(u);
        userRepo.save(u);
        audit.log(me, "TOTP_RESET", "重置用户 " + u.getUsername() + " 的两步验证");
        return Map.of("ok", true);
    }
}
