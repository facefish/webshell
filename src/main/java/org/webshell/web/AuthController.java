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
import org.webshell.security.AccountCheckFilter;
import org.webshell.security.AccountCheckService;
import org.webshell.security.AppUserDetails;
import org.webshell.security.TotpUtil;
import org.webshell.service.AuditService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
    record PasswordRequest(@NotBlank String oldPassword,
                           @NotBlank @jakarta.validation.constraints.Size(min = 8, max = 128,
                                   message = "新密码长度需为 8-128 位") String newPassword) {}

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
    private final AccountCheckService accountCheck;
    private final org.webshell.terminal.TerminalManager terminalManager;
    private final SecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();

    /**
     * v0.6.6：恢复码消费专用事务模板（REQUIRES_NEW）——锁内重开独立持久化上下文再
     * 读-改-写，findById 必然命中 DB 最新已提交状态（与 open-in-view 配置无关）。
     * 原先解析的是锁外加载的请求级实体快照：两路并发各基于过期快照消费+保存，
     * 后写者会把先写者已消费的恢复码"复活"（单次有效被突破）。
     */
    private final org.springframework.transaction.support.TransactionTemplate recoveryTx;

    private final Map<String, FailState> failStates = new ConcurrentHashMap<>();

    /** v0.6.10：IP 维度防爆破计数（键 = 解析后的来源 IP）。跨用户名累计，补齐按用户名计数
     *  无法覆盖的"单 IP 低频遍历用户名"spraying；与 failStates 同窗口/锁定时长。 */
    private final Map<String, FailState> ipFailStates = new ConcurrentHashMap<>();

    /** v0.6.2：恢复码消费串行化锁（按用户）。无并发防护时两个并发请求的"读-改-写"互相覆盖，
     *  后写者会把先写者已消费的恢复码复活。锁对象数随用户数有界，不回收。 */
    private final Map<Long, Object> recoveryLocks = new ConcurrentHashMap<>();

    private record FailState(int count, long firstFailAt, long lockedUntil) {}

    public AuthController(AuthenticationManager authManager, UserRepo userRepo,
                          PasswordEncoder encoder, AppProperties props, AuditService audit,
                          CredentialCipher cipher, AccountCheckService accountCheck,
                          org.webshell.terminal.TerminalManager terminalManager,
                          org.springframework.transaction.PlatformTransactionManager txManager) {
        this.authManager = authManager;
        this.userRepo = userRepo;
        this.encoder = encoder;
        this.props = props;
        this.audit = audit;
        this.cipher = cipher;
        this.accountCheck = accountCheck;
        this.terminalManager = terminalManager;
        this.recoveryTx = new org.springframework.transaction.support.TransactionTemplate(txManager);
        this.recoveryTx.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody @Validated LoginRequest req, HttpServletRequest request,
                                   HttpServletResponse response) {
        String username = req.username().trim();
        String ip = clientIp(request);
        FailState state = failStates.get(username);
        long now = System.currentTimeMillis();
        if (state != null && state.lockedUntil() > now) {
            long remainMin = (state.lockedUntil() - now) / 60000 + 1;
            return ResponseEntity.status(HttpStatus.LOCKED)
                    .body(Map.of("code", "LOCKED", "message", "失败次数过多，已锁定，请 " + remainMin + " 分钟后再试"));
        }
        ResponseEntity<?> ipLocked = ipLockedResponse(ip, now);
        if (ipLocked != null) return ipLocked;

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
            // v0.6.8：清除上一用户可能残留的 TOTP 待验证属性——否则同会话另一用户登录后，
            // 5 分钟内仍可凭残留的 PENDING_ID + 原用户验证码经 /api/login/totp 冒名建立会话
            var staleSession = request.getSession(false);
            if (staleSession != null) {
                staleSession.removeAttribute(PENDING_KEY);
                staleSession.removeAttribute(PENDING_AT_KEY);
            }
            establishSession(auth, request, response, entity);
            audit.log(user, "LOGIN", via + " (" + clientIp(request) + ")");
            return ResponseEntity.ok(Map.of("username", user.getUsername(), "role", user.getRole().name()));
        } catch (AuthenticationException e) {
            recordFail(username, now, request);
            failDelay(); // v0.6.11：失败响应固定延迟（见方法注释），锁定阈值前的尝试不再可全速并发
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
        // v0.6.2：复查 enabled——待验证窗口内被停用的账号不得凭验证码完成登录（与第一步对齐）
        if (entity == null || !entity.isTotpEnabled() || !entity.isEnabled()) {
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
        ResponseEntity<?> ipLocked = ipLockedResponse(clientIp(request), now);
        if (ipLocked != null) return ipLocked;

        if (!verifySecondFactor(entity, req.code())) {
            int count = recordFail(username, now, request); // 直接用原子计数，不再回读（v0.6.5）
            int remain = Math.max(MAX_FAILS - count, 0);
            failDelay(); // v0.6.11：与密码失败路径一致的固定延迟
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "BAD_CODE", "message", "验证码错误（还剩 " + remain + " 次机会）"));
        }
        failStates.remove(username);
        session.removeAttribute(PENDING_KEY);
        session.removeAttribute(PENDING_AT_KEY);

        AppUserDetails user = new AppUserDetails(entity);
        Authentication auth = new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities());
        establishSession(auth, request, response, entity);
        if (Boolean.TRUE.equals(req.rememberDevice())) {
            addRememberCookie(response, entity);
        }
        audit.log(user, "LOGIN", "登录成功（TOTP 二次验证" + (Boolean.TRUE.equals(req.rememberDevice()) ? "，记住设备" : "") + ")（" + clientIp(request) + "）");
        return ResponseEntity.ok(Map.of("username", user.getUsername(), "role", user.getRole().name()));
    }

    /** 校验 6 位动态码；恢复码单次有效（命中即从哈希列表移除，F8.2）。
     *  v0.7：动态码增加重放防护——命中步进经 advanceTotpStep 原子推进（条件更新
     *  影响行数 0 = 同码/旧码重放），同一码在 90s 有效窗内二次提交被拒（RFC 6238 §5.2）。
     *  推进放在 REQUIRES_NEW 短事务里（与恢复码消费同一模板语义：独立提交，不随
     *  请求级上下文回滚）。 */
    private boolean verifySecondFactor(UserEntity entity, String code) {
        if (code == null || code.isBlank()) return false;
        try {
            String secret = new String(cipher.unsealBytes(entity.getTotpSecretCipher(), entity.getTotpNonce()),
                    StandardCharsets.UTF_8);
            long step = TotpUtil.verifyStep(secret, code);
            if (step > 0) {
                Integer advanced = recoveryTx.execute(t -> userRepo.advanceTotpStep(entity.getId(), step));
                return advanced != null && advanced > 0;
            }
        } catch (Exception e) {
            return false;
        }
        // 恢复码（存 SHA-256 哈希，命中即消费；消费全程持用户级锁 + REQUIRES_NEW 事务，
        // 基于最新已提交状态读-改-写，防止并发消费把已用码复活）
        String normalized = TotpUtil.normalizeRecoveryCode(code);
        if (normalized.length() != 8 || entity.getRecoveryCodes() == null) return false;
        synchronized (recoveryLocks.computeIfAbsent(entity.getId(), k -> new Object())) {
            Integer remaining = recoveryTx.execute(t -> {
                UserEntity fresh = userRepo.findById(entity.getId()).orElse(null);
                if (fresh == null || fresh.getRecoveryCodes() == null) return -1;
                try {
                    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                    var hashes = new java.util.ArrayList<>(
                            java.util.Arrays.asList(mapper.readValue(fresh.getRecoveryCodes(), String[].class)));
                    if (!hashes.remove(TotpUtil.sha256Hex(normalized))) return -1;
                    fresh.setRecoveryCodes(mapper.writeValueAsString(hashes));
                    userRepo.save(fresh); // 并入 REQUIRES_NEW 事务，随其提交
                    return hashes.size();
                } catch (Exception e) {
                    return -1;
                }
            });
            if (remaining == null || remaining < 0) return false;
            audit.log(null, "RECOVERY_CODE_USED", "用户 " + entity.getUsername()
                    + " 使用恢复码完成二次验证（剩余 " + remaining + " 个）");
            return true;
        }
    }

    private void establishSession(Authentication auth, HttpServletRequest request, HttpServletResponse response,
                                  UserEntity entity) {
        // 会话固定防护（v0.5.3）：认证成功后轮换 sessionId，预置会话 id 无法继承已认证上下文。
        // changeSessionId 保留会话属性（CSRF token 等）；TOTP 待验证属性在调用前已移除。
        if (request.getSession(false) != null) request.changeSessionId();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        contextRepository.saveContext(context, request, response);
        // v0.6.8：记录登录时的凭证纪元，供 AccountCheckFilter 对比改密后踢出旧会话
        request.getSession(true).setAttribute(AccountCheckFilter.EPOCH_ATTR,
                AccountCheckService.epochOf(entity));
    }

    /** v0.6.5：读-改-写整体放进 compute（ConcurrentHashMap 同 key 串行执行）——
     *  原先 getOrDefault→计算→put 三步分离，并发失败请求读到同一 prev 互相覆盖，
     *  计数永远到不了 MAX_FAILS，账号锁定可被并发爆破绕过。返回最新计数供调用方提示。
     *  v0.6.10：同时累计 IP 维度计数（跨用户名，阈值 webshell.security.login-max-fails-per-ip；
     *  0 = 关闭；成功登录只清用户名计数——穿插成功不应重置爆破窗口）。 */
    int recordFail(String username, long now, HttpServletRequest request) {
        evictStaleFailStates(now);
        FailState next = failStates.compute(username, (k, prev) -> {
            boolean staleWindow = prev == null || prev.firstFailAt() < now - LOCK_MS;
            int count = staleWindow ? 1 : prev.count() + 1; // 窗口外重新计数
            return new FailState(count, now, count >= MAX_FAILS ? now + LOCK_MS : 0);
        });
        if (next.count() == MAX_FAILS) {
            audit.log(null, "LOGIN_LOCKED", "连续 " + MAX_FAILS + " 次失败，账号锁定 10 分钟（用户: "
                    + username + "，来源: " + clientIp(request) + "）");
        }
        countIpFail(request, now);
        return next.count();
    }

    /** v0.6.11：登录失败（密码错/验证码错）响应前的固定延迟，webshell.security.login-fail-delay-ms，0 = 关闭。
     *  此前锁定阈值前的所有尝试可全速并发；固定延迟抬高在线爆破与"按用户名恶意锁定受害者"的时间成本。
     *  在 recordFail 之后调用（其内部 compute 锁已释放，不持锁睡眠）；锁定响应（423）不做凭据校验，不加延迟。 */
    void failDelay() {
        long ms = props.getSecurity().getLoginFailDelayMs();
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 恢复中断位并尽快返回
        }
    }

    /** IP 维度失败累计；达到阈值锁定 10 分钟并写审计。来源未知（mock/异常容器）时不计。 */
    private void countIpFail(HttpServletRequest request, long now) {
        int max = props.getSecurity().getLoginMaxFailsPerIp();
        String ip = clientIp(request);
        if (max <= 0 || ip == null) return;
        evictStaleIpFails(now);
        FailState next = ipFailStates.compute(ip, (k, prev) -> {
            boolean staleWindow = prev == null || prev.firstFailAt() < now - LOCK_MS;
            int count = staleWindow ? 1 : prev.count() + 1;
            return new FailState(count, now, count >= max ? now + LOCK_MS : 0);
        });
        if (next.count() == max) {
            audit.log(null, "LOGIN_IP_LOCKED", "来源 IP 连续 " + max
                    + " 次登录失败（跨用户名累计），该 IP 锁定 10 分钟（来源: " + ip + "）");
        }
    }

    /** IP 已锁定时返回 423 响应，否则 null（在用户名锁定检查之后、凭据校验之前拦截） */
    private ResponseEntity<?> ipLockedResponse(String ip, long now) {
        if (ip == null) return null;
        FailState s = ipFailStates.get(ip);
        if (s == null || s.lockedUntil() <= now) return null;
        long remainMin = (s.lockedUntil() - now) / 60000 + 1;
        return ResponseEntity.status(HttpStatus.LOCKED)
                .body(Map.of("code", "IP_LOCKED", "message", "该来源 IP 失败次数过多，已锁定，请 " + remainMin + " 分钟后再试"));
    }

    /** 防爆破状态过期淘汰（v0.5.3）：随机用户名攻击可无限撑大内存，超阈值时清除已过期条目 */
    private void evictStaleFailStates(long now) {
        if (failStates.size() < 256) return;
        failStates.entrySet().removeIf(e -> e.getValue().lockedUntil() <= now
                && e.getValue().firstFailAt() < now - LOCK_MS);
    }

    /** IP 计数淘汰（v0.6.10）：同 failStates 模式，阈值放宽到 1024（真实来源 IP 数量有限） */
    private void evictStaleIpFails(long now) {
        if (ipFailStates.size() < 1024) return;
        ipFailStates.entrySet().removeIf(e -> e.getValue().lockedUntil() <= now
                && e.getValue().firstFailAt() < now - LOCK_MS);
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
        cookie.setSecure(true); // 30 天 2FA 旁路凭证，不允许经明文 HTTP 暴露（v0.6.5）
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
                    // 常量时间比较（v0.6.5）：String.equals 短路逐位，签名比较存在计时侧信道
                    && MessageDigest.isEqual(
                            hmacSign(payload).getBytes(StandardCharsets.UTF_8),
                            parts[3].getBytes(StandardCharsets.UTF_8));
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
    public Map<String, Object> changePassword(@RequestBody @Validated PasswordRequest req,
                                              Authentication authentication, HttpServletRequest request) {
        AppUserDetails user = (AppUserDetails) authentication.getPrincipal();
        var entity = userRepo.findById(user.getId()).orElseThrow();
        if (!encoder.matches(req.oldPassword(), entity.getPasswordHash())) {
            throw new IllegalArgumentException("原密码错误");
        }
        entity.setPasswordHash(encoder.encode(req.newPassword()));
        entity.setPwdChangedAt(Instant.now());
        userRepo.save(entity);
        // v0.6.8：凭证纪元前移——其他在线会话被 AccountCheckFilter 踢出；
        // 当前会话同步刷新纪元（自己不必重新登录）。逐出缓存让复核立即看到新纪元。
        accountCheck.evict(user.getId());
        // v0.6.9：已建立的终端 WS 连接不经过 AccountCheckFilter，同样强制下线
        // （防密码泄露后旧终端窗口残留，重新连接即用新密码）。
        terminalManager.terminateUserSessions(user.getId(), "PASSWORD_CHANGED");
        var session = request.getSession(false);
        if (session != null) {
            session.setAttribute(AccountCheckFilter.EPOCH_ATTR, AccountCheckService.epochOf(entity));
        }
        audit.log(user, "PASSWORD_CHANGED", "修改自己的密码（其他在线会话已失效）");
        return Map.of("ok", true);
    }

    /** v0.6.10：经 ClientIps 统一解析（可信代理感知）。XFF 最左段可伪造，默认不采信——
     *  反向代理部署需配置 webshell.security.trusted-proxies 才恢复真实客户端 IP。 */
    private String clientIp(HttpServletRequest req) {
        return org.webshell.security.ClientIps.resolve(req, props.getSecurity().getTrustedProxies());
    }
}
