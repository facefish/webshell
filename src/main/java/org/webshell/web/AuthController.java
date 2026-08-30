package org.webshell.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.webshell.config.AppProperties;
import org.webshell.repo.UserRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 登录/登出/当前用户（F1）：失败 5 次锁定 10 分钟（F1.1）。 */
@RestController
@RequestMapping("/api")
@Validated
public class AuthController {

    record LoginRequest(@NotBlank String username, @NotBlank String password) {}
    record PasswordRequest(@NotBlank String oldPassword, @NotBlank String newPassword) {}

    private static final int MAX_FAILS = 5;
    private static final long LOCK_MS = 10 * 60 * 1000L;

    private final AuthenticationManager authManager;
    private final UserRepo userRepo;
    private final PasswordEncoder encoder;
    private final AppProperties props;
    private final AuditService audit;
    private final SecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();

    private final Map<String, FailState> failStates = new ConcurrentHashMap<>();

    private record FailState(int count, long firstFailAt, long lockedUntil) {}

    public AuthController(AuthenticationManager authManager, UserRepo userRepo,
                          PasswordEncoder encoder, AppProperties props, AuditService audit) {
        this.authManager = authManager;
        this.userRepo = userRepo;
        this.encoder = encoder;
        this.props = props;
        this.audit = audit;
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody @Validated LoginRequest req, HttpServletRequest request,
                                   jakarta.servlet.http.HttpServletResponse response) {
        String username = req.username().trim();
        FailState state = failStates.get(username);
        long now = System.currentTimeMillis();
        if (state != null && state.lockedUntil() > now) {
            long remainMin = (state.lockedUntil() - now) / 60000 + 1;
            return ResponseEntity.status(HttpStatus.LOCKED)
                    .body(Map.of("code", "LOCKED", "message", "失败次数过多，已锁定，请 " + remainMin + " 分钟后再试"));
        }

        try {
            Authentication auth = authManager.authenticate(
                    new UsernamePasswordAuthenticationToken(username, req.password()));
            AppUserDetails user = (AppUserDetails) auth.getPrincipal();
            if (!user.isEnabled()) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("code", "DISABLED", "message", "账号已停用"));
            }
            failStates.remove(username);

            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(auth);
            SecurityContextHolder.setContext(context);
            contextRepository.saveContext(context, request, response);
            audit.log(user, "LOGIN", "登录成功 (" + clientIp(request) + ")");
            return ResponseEntity.ok(Map.of("username", user.getUsername(), "role", user.getRole().name()));
        } catch (AuthenticationException e) {
            FailState prev = failStates.getOrDefault(username, new FailState(0, now, 0));
            int count = prev.count() + 1;
            if (prev.firstFailAt() < now - LOCK_MS) count = 1; // 窗口外重新计数
            failStates.put(username, new FailState(count, now, count >= MAX_FAILS ? now + LOCK_MS : 0));
            String msg = count >= MAX_FAILS
                    ? "失败次数过多，账号已锁定 10 分钟"
                    : "用户名或密码错误（还剩 " + (MAX_FAILS - count) + " 次机会）";
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "BAD_CREDENTIALS", "message", msg));
        }
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        Object principal = SecurityContextHolder.getContext().getAuthentication() == null ? null
                : SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        if (principal instanceof AppUserDetails user) {
            audit.log(user, "LOGOUT", "登出");
        }
        var session = request.getSession(false);
        if (session != null) session.invalidate();
        SecurityContextHolder.clearContext();
        return Map.of("ok", true);
    }

    /** permitAll：同时用于 SPA 启动时获取 CSRF Cookie（S8） */
    @GetMapping("/me")
    public Map<String, Object> me(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AppUserDetails user)) {
            return Map.of("authenticated", false);
        }
        boolean mustChange = user.isAdmin() && encoder.matches(props.getDefaultAdmin().getPassword(), user.getPassword());
        return Map.of(
                "authenticated", true,
                "username", user.getUsername(),
                "role", user.getRole().name(),
                "mustChangePassword", mustChange);
    }

    @PostMapping("/me/password")
    public Map<String, Object> changePassword(@RequestBody @Validated PasswordRequest req, Authentication authentication) {
        AppUserDetails user = (AppUserDetails) authentication.getPrincipal();
        var entity = userRepo.findById(user.getId()).orElseThrow();
        if (!encoder.matches(req.oldPassword(), entity.getPasswordHash())) {
            throw new IllegalArgumentException("原密码错误");
        }
        if (req.newPassword().length() < 8) throw new IllegalArgumentException("新密码至少 8 位");
        entity.setPasswordHash(encoder.encode(req.newPassword()));
        userRepo.save(entity);
        audit.log(user, "PASSWORD_CHANGED", "修改自己的密码");
        return Map.of("ok", true);
    }

    private String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        return xff != null && !xff.isBlank() ? xff.split(",")[0].trim() : req.getRemoteAddr();
    }
}
