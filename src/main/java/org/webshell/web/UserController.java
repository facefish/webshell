package org.webshell.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.AccountCheckService;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 用户管理（仅 ADMIN，URL 级别已限制）。
 *  v0.6.8：参数校验生效（@Validated+@Valid——此前 @NotBlank 形同虚设，null 直接 NPE 500）；
 *  停用/降权/重置密码后 evict 账号复核缓存 + 前移凭证纪元，旧会话立即失效（AccountCheckFilter）。 */
@RestController
@RequestMapping("/api/users")
@Validated
public class UserController {

    record UserRequest(@NotBlank @Size(max = 64, message = "用户名不能超过 64 个字符") String username,
                       @NotBlank @Size(min = 8, max = 128, message = "密码长度需为 8-128 位") String password,
                       String role) {}
    record UserUpdateRequest(@Size(min = 8, max = 128, message = "密码长度需为 8-128 位") String password,
                             String role, Boolean enabled) {}

    /** v0.6.11：角色严格解析——拼错的 role 此前静默降级为 USER（提权敏感操作不容静默猜值），现返回 400 */
    static UserEntity.Role parseRole(String s) {
        if (s == null || s.isBlank()) return UserEntity.Role.USER;
        if ("ADMIN".equalsIgnoreCase(s.trim())) return UserEntity.Role.ADMIN;
        if ("USER".equalsIgnoreCase(s.trim())) return UserEntity.Role.USER;
        throw new IllegalArgumentException("角色必须为 ADMIN 或 USER");
    }

    private final UserRepo userRepo;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final AccountCheckService accountCheck;
    private final org.webshell.terminal.TerminalManager terminalManager;

    public UserController(UserRepo userRepo, PasswordEncoder encoder, AuditService audit,
                          AccountCheckService accountCheck,
                          org.webshell.terminal.TerminalManager terminalManager) {
        this.userRepo = userRepo;
        this.encoder = encoder;
        this.audit = audit;
        this.accountCheck = accountCheck;
        this.terminalManager = terminalManager;
    }

    /** v0.6.8：投影查询——passwordHash/TOTP 密文/恢复码哈希不再进堆 */
    @GetMapping
    public List<Map<String, Object>> list() {
        return userRepo.findAllByOrderByCreatedAtAsc().stream().map(u -> Map.<String, Object>of(
                "id", u.getId(),
                "username", u.getUsername(),
                "role", u.getRole().name(),
                "enabled", u.isEnabled(),
                "totpEnabled", u.isTotpEnabled(),
                "createdAt", u.getCreatedAt().toString())).toList();
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody @Valid UserRequest req, Authentication auth) {
        if (userRepo.findByUsername(req.username().trim()).isPresent()) {
            throw new IllegalArgumentException("用户名已存在");
        }
        UserEntity u = new UserEntity();
        u.setUsername(req.username().trim());
        u.setPasswordHash(encoder.encode(req.password()));
        u.setRole(parseRole(req.role()));
        u.setPwdChangedAt(Instant.now());
        try {
            u = userRepo.save(u);
        } catch (DataIntegrityViolationException e) {
            // 并发创建同名用户：唯一约束兜底，语义化报错而非 500
            throw new IllegalArgumentException("用户名已存在");
        }
        audit.log((AppUserDetails) auth.getPrincipal(), "USER_CREATED", "创建用户 " + u.getUsername());
        return Map.of("id", u.getId());
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody @Valid UserUpdateRequest req,
                                      Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        UserEntity u = userRepo.findById(id).orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        boolean passwordChanged = false;
        if (req.password() != null && !req.password().isBlank()) {
            u.setPasswordHash(encoder.encode(req.password()));
            u.setPwdChangedAt(Instant.now());
            passwordChanged = true;
        }
        boolean roleChanged = false;
        if (req.role() != null) {
            if (u.getId().equals(me.getId())) throw new IllegalArgumentException("不能修改自己的角色");
            UserEntity.Role newRole = parseRole(req.role());
            roleChanged = newRole != u.getRole();
            u.setRole(newRole);
        }
        boolean disabled = false;
        if (req.enabled() != null) {
            if (u.getId().equals(me.getId())) throw new IllegalArgumentException("不能停用自己");
            disabled = !req.enabled() && u.isEnabled();
            u.setEnabled(req.enabled());
        }
        userRepo.save(u);
        // 变更即时生效：逐出复核缓存，目标用户的下一个请求即被 AccountCheckFilter 踢出
        accountCheck.evict(id);
        // v0.6.9：终端 WS 连接不经过 AccountCheckFilter，账号停用/降权/改密后同步强制下线
        // 其在线终端与暂留会话（reason 按严重度取其一，落审计 end_reason）
        if (disabled) {
            terminalManager.terminateUserSessions(id, "ACCOUNT_DISABLED");
        } else if (roleChanged) {
            terminalManager.terminateUserSessions(id, "ROLE_CHANGED");
        } else if (passwordChanged) {
            terminalManager.terminateUserSessions(id, "PASSWORD_CHANGED");
        }
        audit.log(me, "USER_UPDATED", "更新用户 " + u.getUsername()
                + (passwordChanged ? "（含重置密码，其在线会话已失效）" : ""));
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
