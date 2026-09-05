package org.webshell.web;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.security.TotpUtil;
import org.webshell.service.AuditService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录/登出/当前用户（F1）：失败 5 次锁定 10 分钟（F1.1）。
 * v0.3（F8）：开启 TOTP 的用户走两步登录——账密通过后进入 5 分钟待验证态（不可访问业务接口，F8.6），
 * 验证码/恢复码尝试并入同一防爆破计数（S14）；支持"记住此设备 30 天"Cookie（HMAC 签名，绑定开通时间）。
 */
@RestController
@RequestMapping("/api")
@Validated
public class AuthController {

    record LoginRequest(@NotBlank String username, @NotBlank String password) {}
    record TotpRequest(@NotBlank String code, Boolean rememberDevice) {}
    record PasswordRequest(@NotBlank String oldPassword, @NotBlank String newPassword) {}

    private static final int MAX_FAILS = 5;
    private static final long LOCK_MS = 10 * 60 * 1000L;
    private static final long PENDING_TTL_MS = 5 * 60 * 1000L;
    private static final String PENDING_KEY = "TOTP_PENDING_ID";
    private static final String PENDING_AT_KEY = "TOTP_PENDING_AT";
    private static final String REMEMBER_COOKIE = "WS_TOTP_REMEMBER";
    private static final Duration REMEMBER_TTL = Duration.ofDays(30);

    private final AuthenticationManager authManager;
    private final UserRepo userRepo;
    private final PasswordEncoder encoder;
    private final AppProperties props;
    private final AuditService audit;
    private final CredentialCipher cipher;
    private final SecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();

    private final Map<String, FailState> failStates = new ConcurrentHashMap<>();

    private record FailState(int count, long firstFailAt, long lockedUntil) {}

    public AuthController(AuthenticationManager authManager, UserRepo userRepo,
                          PasswordEncoder encoder, AppProperties props, AuditService audit,
                          CredentialCipher cipher) {
        this.authManager = authManager;
        this.userRepo = userRepo;
        this.encoder = encoder;
        this.props = props;
        this.audit = audit;
        this.cipher = cipher;
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody @Validated LoginRequest req, HttpServletRequest request,
                                   HttpServletResponse response) {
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

            // F8.3：已开启 TOTP 且"记住此设备"Cookie 无效 → 进入两步登录（F8.6 待验证态）
            UserEntity entity = userRepo.findById(user.getId()).orElse(null);
            if (entity != null && entity.isTotpEnabled() && !deviceCookieValid(request, entity)) {
                var session = request.getSession(true);
                session.setAttribute(PENDING_KEY, user.getId());
                session.setAttribute(PENDING_AT_KEY, System.currentTimeMillis());
                return ResponseEntity.ok(Map.of("totpRequired", true, "username", user.getUsername()));
            }

            String via = entity != null && entity.isTotpEnabled() ? "登录成功（记住设备跳过二次验证）" : "登录成功";
            establishSession(auth, request, response);
            audit.log(user, "LOGIN", via + " (" + clientIp(request) + ")");
            return ResponseEntity.ok(Map.of("username", user.getUsername(), "role", user.getRole().name()));
        } catch (AuthenticationException e) {
            recordFail(username, now);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "BAD_CREDENTIALS", "message", "用户名或密码错误"));
        }
    }

    /** 登录第二因子（F8.3）：密码步已通过，验证 TOTP 或一次性恢复码 */
    @PostMapping("/login/totp")
    public ResponseEntity<?> loginTotp(@RequestBody @Validated TotpRequest req,
                                       HttpServletRequest request, HttpServletResponse response) {
        var session = request.getSession(false);
        Long pendingId = session == null ? null : (Long) session.getAttribute(PENDING_KEY);
        Long pendingAt = session == null ? null : (Long) session.getAttribute(PENDING_AT_KEY);
        if (pendingId == null || pendingAt == null || System.currentTimeMillis() - pendingAt > PENDING_TTL_MS) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "TOTP_EXPIRED", "message", "验证会话已过期，请重新登录"));
        }
        UserEntity entity = userRepo.findById(pendingId).orElse(null);
        if (entity == null || !entity.isTotpEnabled()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "TOTP_EXPIRED", "message", "验证会话已过期，请重新登录"));
        }

        String username = entity.getUsername();
        long now = System.currentTimeMillis();
        FailState state = failStates.get(username);
        if (state != null && state.lockedUntil() > now) {
            long remainMin = (state.lockedUntil() - now) / 60000 + 1;
            return ResponseEntity.status(HttpStatus.LOCKED)
                    .body(Map.of("code", "LOCKED", "message", "失败次数过多，已锁定，请 " + remainMin + " 分钟后再试"));
        }

        if (!verifySecondFactor(entity, req.code())) {
            recordFail(username, now);
            FailState prev = failStates.get(username);
            int remain = prev == null ? MAX_FAILS - 1 : Math.max(MAX_FAILS - prev.count(), 0);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "BAD_CODE", "message", "验证码错误（还剩 " + remain + " 次机会）"));
        }
        failStates.remove(username);
        session.removeAttribute(PENDING_KEY);
        session.removeAttribute(PENDING_AT_KEY);

        AppUserDetails user = new AppUserDetails(entity);
        Authentication auth = new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities());
        establishSession(auth, request, response);
        if (Boolean.TRUE.equals(req.rememberDevice())) {
            addRememberCookie(response, entity);
        }
        audit.log(user, "LOGIN", "登录成功（TOTP 二次验证" + (Boolean.TRUE.equals(req.rememberDevice()) ? "，记住设备" : "") + ")（" + clientIp(request) + "）");
        return ResponseEntity.ok(Map.of("username", user.getUsername(), "role", user.getRole().name()));
    }

    /** 校验 6 位动态码；恢复码单次有效（命中即从哈希列表移除，F8.2） */
    private boolean verifySecondFactor(UserEntity entity, String code) {
        if (code == null || code.isBlank()) return false;
        try {
            String secret = new String(cipher.unsealBytes(entity.getTotpSecretCipher(), entity.getTotpNonce()),
                    StandardCharsets.UTF_8);
            if (TotpUtil.verify(secret, code)) return true;
        } catch (Exception e) {
            return false;
        }
        // 恢复码（存 SHA-256 哈希，命中即消费）
        String normalized = TotpUtil.normalizeRecoveryCode(code);
        if (normalized.length() != 8 || entity.getRecoveryCodes() == null) return false;
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var hashes = new java.util.concurrent.CopyOnWriteArrayList<>(
                    mapper.readValue(entity.getRecoveryCodes(), String[].class));
            String hash = TotpUtil.sha256Hex(normalized);
            if (!hashes.contains(hash)) return false;
            hashes.remove(hash);
            entity.setRecoveryCodes(mapper.writeValueAsString(hashes));
            userRepo.save(entity);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void establishSession(Authentication auth, HttpServletRequest request, HttpServletResponse response) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        contextRepository.saveContext(context, request, response);
    }

    private void recordFail(String username, long now) {
        FailState prev = failStates.getOrDefault(username, new FailState(0, now, 0));
        int count = prev.count() + 1;
        if (prev.firstFailAt() < now - LOCK_MS) count = 1; // 窗口外重新计数
        failStates.put(username, new FailState(count, now, count >= MAX_FAILS ? now + LOCK_MS : 0));
    }

    // ---------- "记住此设备" Cookie（F8.3）：userId:开通时间:过期时间:HMAC ----------
    // 绑定 totpEnrolledAt：重置/重新开通 2FA 后旧 Cookie 立即失效

    private String hmacSign(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(cipher.masterKeyBytes(), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 计算失败", e);
        }
    }

    private void addRememberCookie(HttpServletResponse response, UserEntity entity) {
        long enrolled = entity.getTotpEnrolledAt() == null ? 0 : entity.getTotpEnrolledAt().getEpochSecond();
        long expires = Instant.now().plus(REMEMBER_TTL).getEpochSecond();
        String payload = entity.getId() + ":" + enrolled + ":" + expires;
        Cookie cookie = new Cookie(REMEMBER_COOKIE, payload + ":" + hmacSign(payload));
        cookie.setHttpOnly(true);
        cookie.setPath("/api");
        cookie.setMaxAge((int) REMEMBER_TTL.toSeconds());
        cookie.setAttribute("SameSite", "Strict");
        response.addCookie(cookie);
    }

    private boolean deviceCookieValid(HttpServletRequest request, UserEntity entity) {
        if (!entity.isTotpEnabled() || entity.getTotpEnrolledAt() == null) return false;
        Cookie found = null;
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (REMEMBER_COOKIE.equals(c.getName())) { found = c; break; }
            }
        }
        if (found == null) return false;
        String[] parts = found.getValue().split(":");
        if (parts.length != 4) return false;
        try {
            long userId = Long.parseLong(parts[0]);
            long enrolled = Long.parseLong(parts[1]);
            long expires = Long.parseLong(parts[2]);
            String payload = parts[0] + ":" + parts[1] + ":" + parts[2];
            boolean ok = userId == entity.getId()
                    && enrolled == entity.getTotpEnrolledAt().getEpochSecond()
                    && expires > Instant.now().getEpochSecond()
                    && hmacSign(payload).equals(parts[3]);
            return ok;
        } catch (NumberFormatException e) {
            return false;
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
