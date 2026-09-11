package org.webshell.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.TotpUtil;
import org.webshell.service.AuditService;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.6.2 两步登录安全修复：
 * 1) 待验证窗口内被停用的账号不得凭正确验证码完成登录（原先 loginTotp 只查 totpEnabled）；
 * 2) 恢复码消费串行化（用户级锁）+ 使用审计——同一恢复码并发提交仅一次成功。
 * v0.6.6：恢复码读-改-写移入锁内 REQUIRES_NEW 事务——原先解析的是锁外加载的请求级实体快照，
 * mock 固定返回同一对象会掩盖该缺陷；并发用例改为忠实 DB 语义（每次加载返回新副本、
 * save 写回"库"），两路并发不同恢复码必须都恰好消费一次且不复活。
 */
class AuthControllerTest {

    private final AuthenticationManager authManager = mock(AuthenticationManager.class);
    private final UserRepo userRepo = mock(UserRepo.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final AppProperties props = new AppProperties();
    private final AuditService audit = mock(AuditService.class);
    private final CredentialCipher cipher = mock(CredentialCipher.class);
    private org.webshell.terminal.TerminalManager terminalManager;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        // v0.6.11：失败响应默认延迟置 0——既有用例大量走失败路径，默认 500ms 会拖慢全量测试；
        // 延迟行为由 failedLoginResponseHonorsFailDelay 单独覆盖
        props.getSecurity().setLoginFailDelayMs(0);
        // REQUIRES_NEW 模板基于 mock 事务管理器：getTransaction 返回 null 状态，
        // TransactionTemplate.execute 仍同步执行回调（读-改-写逻辑得到真实运行）
        org.springframework.transaction.PlatformTransactionManager txManager =
                mock(org.springframework.transaction.PlatformTransactionManager.class);
        terminalManager = mock(org.webshell.terminal.TerminalManager.class);
        controller = new AuthController(authManager, userRepo, encoder, props, audit, cipher,
                mock(org.webshell.security.AccountCheckService.class), terminalManager, txManager);
        // unseal 返回合法 Base32 密钥：TOTP 校验对恢复码格式的输入自然返回 false，
        // 流程落到恢复码分支（返回 null 会 NPE→直接 return false，测不到该分支）
        when(cipher.unsealBytes(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(TotpUtil.generateSecret().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private UserEntity totpUser(boolean enabled, String... recoveryHashes) {
        UserEntity u = new UserEntity();
        u.setId(7L);
        u.setUsername("alice");
        u.setPasswordHash("x");
        u.setRole(UserEntity.Role.USER);
        u.setEnabled(enabled);
        u.setTotpEnabled(true);
        u.setTotpEnrolledAt(Instant.now().minusSeconds(3600));
        try {
            u.setRecoveryCodes(new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(List.of(recoveryHashes)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return u;
    }

    /** 待验证会话：PENDING_KEY=7L，PENDING_AT=now */
    private HttpServletRequest requestWithPendingSession() {
        HttpSession session = mock(HttpSession.class);
        when(session.getAttribute("TOTP_PENDING_ID")).thenReturn(7L);
        when(session.getAttribute("TOTP_PENDING_AT")).thenReturn(System.currentTimeMillis());
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getSession(false)).thenReturn(session);
        when(req.getSession(true)).thenReturn(session);
        return req;
    }

    private AuthController.TotpRequest totp(String code) {
        return new AuthController.TotpRequest(code, null);
    }

    @SuppressWarnings("unchecked")
    private static String code(ResponseEntity<?> resp) {
        return (String) ((Map<String, Object>) resp.getBody()).get("code");
    }

    /** P1：窗口内停用的账号，第二步一律拒绝，即使验证码正确 */
    @Test
    void loginTotpRejectsUserDisabledDuringPendingWindow() {
        when(userRepo.findById(7L)).thenReturn(Optional.of(totpUser(false)));
        HttpServletResponse resp = mock(HttpServletResponse.class);

        ResponseEntity<?> out = controller.loginTotp(totp("123456"),
                requestWithPendingSession(), resp);

        assertEquals(HttpStatus.UNAUTHORIZED, out.getStatusCode());
        assertEquals("TOTP_EXPIRED", code(out));
        verify(userRepo, never()).save(org.mockito.ArgumentMatchers.any());
    }

    /** P2：恢复码命中即消费并写审计；同一码再次使用失败（单次有效） */
    @Test
    void recoveryCodeConsumedOnceAndAudited() {
        String code = "ABCD-1234"; // 归一化为 ABCD1234
        UserEntity user = totpUser(true, TotpUtil.sha256Hex("ABCD1234"));
        when(userRepo.findById(7L)).thenReturn(Optional.of(user));

        ResponseEntity<?> ok = controller.loginTotp(totp(code),
                requestWithPendingSession(), mock(HttpServletResponse.class));
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        verify(userRepo).save(user);
        verify(audit).log(isNull(), eq("RECOVERY_CODE_USED"), contains("alice"));

        // 单次有效：同一恢复码第二次必须失败（哈希已从列表移除）
        ResponseEntity<?> again = controller.loginTotp(totp(code),
                requestWithPendingSession(), mock(HttpServletResponse.class));
        assertEquals(HttpStatus.UNAUTHORIZED, again.getStatusCode());
        assertEquals("BAD_CODE", code(again));
    }

    /**
     * P2：并发提交同一恢复码，恰好一次成功（用户级锁 + 锁内 REQUIRES_NEW 重读）。
     * v0.6.6：mock 固定返回同一实体对象会掩盖"锁外快照读"缺陷，改为忠实 DB 语义——
     * 每次 findById 返回当前状态的**新副本**、save 即写回。锁外读旧快照的实现在该
     * 语义下会多路同时消费成功（或终态残留已消费码）。
     */
    @Test
    void concurrentRecoveryCodeUseSucceedsExactlyOnce() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> db =
                new java.util.concurrent.atomic.AtomicReference<>(codesJson(TotpUtil.sha256Hex("ABCD1234")));
        when(userRepo.findById(7L)).thenAnswer(i -> Optional.of(userWithCodes(db.get())));
        when(userRepo.save(org.mockito.ArgumentMatchers.any())).thenAnswer(i -> {
            db.set(((UserEntity) i.getArgument(0)).getRecoveryCodes());
            return i.getArgument(0);
        });

        int threads = 4;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger success = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            Thread.ofVirtual().start(() -> {
                try {
                    barrier.await();
                    ResponseEntity<?> out = controller.loginTotp(totp("ABCD-1234"),
                            requestWithPendingSession(), mock(HttpServletResponse.class));
                    if (out.getStatusCode() == HttpStatus.OK) success.incrementAndGet();
                } catch (Exception ignore) {
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();

        assertEquals(1, success.get(), "同一恢复码无论并发多少路，只允许消费一次");
        assertEquals(codesJson(), db.get(), "终态必须是空列表（唯一一次消费已生效）");
    }

    /** v0.6.6：两路并发消费不同恢复码——均恰好一次，后写者不得复活先写者已消费的码 */
    @Test
    void concurrentDistinctRecoveryCodesBothConsumedWithoutResurrection() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> db =
                new java.util.concurrent.atomic.AtomicReference<>(codesJson(
                        TotpUtil.sha256Hex("ABCD1234"), TotpUtil.sha256Hex("EFGH5678")));
        when(userRepo.findById(7L)).thenAnswer(i -> Optional.of(userWithCodes(db.get())));
        when(userRepo.save(org.mockito.ArgumentMatchers.any())).thenAnswer(i -> {
            db.set(((UserEntity) i.getArgument(0)).getRecoveryCodes());
            return i.getArgument(0);
        });

        CyclicBarrier barrier = new CyclicBarrier(2);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger success = new AtomicInteger();
        for (String code : new String[]{"ABCD-1234", "EFGH-5678"}) {
            Thread.ofVirtual().start(() -> {
                try {
                    barrier.await();
                    ResponseEntity<?> out = controller.loginTotp(totp(code),
                            requestWithPendingSession(), mock(HttpServletResponse.class));
                    if (out.getStatusCode() == HttpStatus.OK) success.incrementAndGet();
                } catch (Exception ignore) {
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();

        assertEquals(2, success.get(), "两个不同恢复码各消费一次，均应成功");
        assertEquals(codesJson(), db.get(), "终态必须为空：任一码残留即为并发复活（单次有效被突破）");
    }

    private static String codesJson(String... hashes) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(hashes.length == 0 ? List.of() : List.of(hashes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 独立副本构造（模拟各请求自己的持久化上下文各持一份实体快照） */
    private static UserEntity userWithCodes(String recoveryCodesJson) {
        UserEntity u = new UserEntity();
        u.setId(7L);
        u.setUsername("alice");
        u.setPasswordHash("x");
        u.setRole(UserEntity.Role.USER);
        u.setEnabled(true);
        u.setTotpEnabled(true);
        u.setTotpEnrolledAt(Instant.now().minusSeconds(3600));
        u.setRecoveryCodes(recoveryCodesJson);
        return u;
    }

    /** v0.7：动态码重放防护——首次使用推进步进（1 行）登录成功；同码二次提交
     *  条件更新命中 0 行（步进不大于已存值），按验证码失败拒绝（RFC 6238 §5.2）。 */
    @Test
    void totpCodeReplayRejectedOnSecondFactor() {
        String secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"; // RFC 向量密钥
        when(cipher.unsealBytes(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(userRepo.findById(7L)).thenReturn(Optional.of(userWithCodes(codesJson()))); // 无恢复码
        when(userRepo.advanceTotpStep(eq(7L), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(1) // 首次：步进推进
                .thenReturn(0); // 重放：0 行
        String code = currentTotpCode(secret);

        ResponseEntity<?> first = controller.loginTotp(totp(code),
                requestWithPendingSession(), mock(HttpServletResponse.class));
        assertEquals(HttpStatus.OK, first.getStatusCode());

        ResponseEntity<?> replay = controller.loginTotp(totp(code),
                requestWithPendingSession(), mock(HttpServletResponse.class));
        assertEquals(HttpStatus.UNAUTHORIZED, replay.getStatusCode());
        assertEquals("BAD_CODE", code(replay));
    }

    /** 与 TotpUtil 相同算法计算当前步进的 6 位码（hotp 包级不可见，测试内内联复刻） */
    private static String currentTotpCode(String base32Secret) {
        byte[] key = TotpUtil.base32Decode(base32Secret);
        long step = System.currentTimeMillis() / 1000L / 30L;
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(java.nio.ByteBuffer.allocate(8).putLong(step).array());
            int off = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[off] & 0x7F) << 24) | ((hash[off + 1] & 0xFF) << 16)
                    | ((hash[off + 2] & 0xFF) << 8) | (hash[off + 3] & 0xFF);
            return String.format("%06d", binary % 1_000_000);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** v0.6.5：防爆破计数原子化——并发失败不得互相覆盖计数，锁定阈值必须能达成。
     *  原先 getOrDefault→计算→put 三步分离，并发请求同读 prev=0 各写 1，
     *  MAX_FAILS 永远到不了，账号锁定可被并发爆破绕过。 */
    @Test
    void concurrentFailuresReachLockoutThreshold() throws Exception {
        int threads = 8, perThread = 3; // 共 24 次失败 > MAX_FAILS(5)
        CyclicBarrier barrier = new CyclicBarrier(threads);
        CountDownLatch done = new CountDownLatch(threads);
        HttpServletRequest req = mock(HttpServletRequest.class);
        for (int i = 0; i < threads; i++) {
            Thread.ofVirtual().start(() -> {
                try {
                    barrier.await();
                    for (int k = 0; k < perThread; k++) {
                        controller.recordFail("brute", System.currentTimeMillis(), req);
                    }
                } catch (Exception ignore) {
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();

        // 走 login() 断言锁定语义：继续失败必须拿到 423 LOCKED，而不是仍然 401
        when(authManager.authenticate(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.security.authentication.BadCredentialsException("x"));
        AuthController.LoginRequest bad = new AuthController.LoginRequest("brute", "wrong");
        ResponseEntity<?> out = controller.login(bad, req, mock(HttpServletResponse.class));
        assertEquals(HttpStatus.LOCKED, out.getStatusCode(),
                "24 次并发失败后计数必须已达到 MAX_FAILS 并锁定");
        assertEquals("LOCKED", code(out));
    }

    /** v0.6.8：非 TOTP 登录成功必须清除上一用户残留的待验证属性——否则同会话另一用户
     *  登录后，5 分钟内仍可凭残留的 PENDING_ID + 原用户验证码经 /api/login/totp 冒名登录。 */
    @Test
    void plainLoginClearsStalePendingTotpAttributes() {
        UserEntity user = totpUser(true);
        user.setTotpEnabled(false); // 未开启 2FA → 直接建立会话的路径
        when(userRepo.findById(7L)).thenReturn(Optional.of(user));
        org.springframework.security.core.Authentication auth =
                mock(org.springframework.security.core.Authentication.class);
        when(auth.getPrincipal()).thenReturn(new org.webshell.security.AppUserDetails(user));
        when(authManager.authenticate(org.mockito.ArgumentMatchers.any())).thenReturn(auth);

        HttpServletRequest req = requestWithPendingSession(); // 复用带残留 PENDING 属性的会话
        ResponseEntity<?> out = controller.login(new AuthController.LoginRequest("alice", "pw"),
                req, mock(HttpServletResponse.class));

        assertEquals(HttpStatus.OK, out.getStatusCode());
        HttpSession session = req.getSession(false);
        verify(session).removeAttribute("TOTP_PENDING_ID");
        verify(session).removeAttribute("TOTP_PENDING_AT");
    }

    // ---------- v0.6.10：IP 维度防爆破 ----------

    private HttpServletRequest requestFrom(String ip) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn(ip);
        return req;
    }

    /** IP 维度跨用户名累计：单 IP 低频遍历用户名（每用户名不触发锁定）达到阈值 → 423 IP_LOCKED */
    @Test
    void ipDimensionLocksSprayingSourceIp() {
        props.getSecurity().setLoginMaxFailsPerIp(2);
        when(authManager.authenticate(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.security.authentication.BadCredentialsException("x"));
        HttpServletRequest req = requestFrom("203.0.113.9");

        // 两个不同用户名各失败一次：用户名维度都不锁定（401），但 IP 计数累计到阈值
        assertEquals(HttpStatus.UNAUTHORIZED,
                controller.login(new AuthController.LoginRequest("user-a", "x"), req, mock(HttpServletResponse.class)).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED,
                controller.login(new AuthController.LoginRequest("user-b", "x"), req, mock(HttpServletResponse.class)).getStatusCode());
        verify(audit).log(isNull(), eq("LOGIN_IP_LOCKED"), contains("203.0.113.9"));

        // 第三个用户名（甚至密码正确）也被 IP 锁定拦截——校验发生在凭据校验之前
        ResponseEntity<?> out = controller.login(new AuthController.LoginRequest("user-c", "x"),
                req, mock(HttpServletResponse.class));
        assertEquals(HttpStatus.LOCKED, out.getStatusCode());
        assertEquals("IP_LOCKED", code(out));
    }

    /** 阈值 0 = 关闭 IP 维度：同 IP 反复失败只受用户名维度约束（回退到 v0.6.9 行为） */
    @Test
    void ipDimensionDisabledWhenThresholdZero() {
        props.getSecurity().setLoginMaxFailsPerIp(0);
        when(authManager.authenticate(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.security.authentication.BadCredentialsException("x"));
        HttpServletRequest req = requestFrom("203.0.113.9");

        for (int i = 0; i < 6; i++) {
            controller.login(new AuthController.LoginRequest("same-user", "x"), req, mock(HttpServletResponse.class));
        }
        // 锁定来自用户名维度（同一用户名 → LOCKED），且从未写过 IP 锁定审计
        ResponseEntity<?> out = controller.login(new AuthController.LoginRequest("same-user", "x"),
                req, mock(HttpServletResponse.class));
        assertEquals(HttpStatus.LOCKED, out.getStatusCode());
        assertEquals("LOCKED", code(out));
        verify(audit, never()).log(isNull(), eq("LOGIN_IP_LOCKED"), org.mockito.ArgumentMatchers.anyString());
    }

    /** IP 维度按来源隔离：A 地址锁定不影响 B 地址正常失败（仍 401 而非 423） */
    @Test
    void ipDimensionIsolatedPerSource() {
        props.getSecurity().setLoginMaxFailsPerIp(2);
        when(authManager.authenticate(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.security.authentication.BadCredentialsException("x"));
        HttpServletRequest bad = requestFrom("203.0.113.9");
        controller.login(new AuthController.LoginRequest("u1", "x"), bad, mock(HttpServletResponse.class));
        controller.login(new AuthController.LoginRequest("u2", "x"), bad, mock(HttpServletResponse.class));

        ResponseEntity<?> other = controller.login(new AuthController.LoginRequest("u3", "x"),
                requestFrom("198.51.100.7"), mock(HttpServletResponse.class));
        assertEquals(HttpStatus.UNAUTHORIZED, other.getStatusCode(), "其他来源不受该 IP 锁定影响");
    }

    /** v0.6.11：登录失败响应固定延迟——配置生效且 0 = 关闭（成功路径不受影响） */
    @Test
    void failedLoginResponseHonorsFailDelay() {
        when(authManager.authenticate(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.security.authentication.BadCredentialsException("x"));
        HttpServletRequest req = requestFrom("203.0.113.77");

        props.getSecurity().setLoginFailDelayMs(150);
        long t0 = System.nanoTime();
        ResponseEntity<?> out = controller.login(new AuthController.LoginRequest("delay-user", "x"),
                req, mock(HttpServletResponse.class));
        assertEquals(HttpStatus.UNAUTHORIZED, out.getStatusCode());
        assertEquals("BAD_CREDENTIALS", code(out));
        long elapsed = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(elapsed >= 150, "失败响应应被延迟，实际 " + elapsed + "ms");

        props.getSecurity().setLoginFailDelayMs(0);
        long t1 = System.nanoTime();
        ResponseEntity<?> out2 = controller.login(new AuthController.LoginRequest("delay-user2", "x"),
                req, mock(HttpServletResponse.class));
        assertEquals(HttpStatus.UNAUTHORIZED, out2.getStatusCode());
        long elapsed2 = (System.nanoTime() - t1) / 1_000_000;
        assertTrue(elapsed2 < 150, "延迟=0 时不应睡眠，实际 " + elapsed2 + "ms");
    }
}
