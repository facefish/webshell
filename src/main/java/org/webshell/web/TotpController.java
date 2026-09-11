package org.webshell.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.security.TotpUtil;
import org.webshell.service.AuditService;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户自助管理 TOTP 双因子认证（F8）：开通（S14：密钥加密存储、恢复码仅存哈希）。
 * v0.6.6：enable/disable 的动态码校验增加按用户防爆破（5 次失败锁 10 分钟）——
 * 登录两步验证的验证码已并入 failStates 防护，但已登录会话调本接口原先无任何限速，
 * 会话被劫持者可对 disable 在线穷举 6 位动态码绕过 2FA。
 */
@RestController
@RequestMapping("/api/me/totp")
@Validated
public class TotpController {

    record TotpCodeRequest(@jakarta.validation.constraints.NotBlank String code) {}

    private static final int MAX_FAILS = 5;
    private static final long LOCK_MS = 10 * 60_000L;

    private final UserRepo userRepo;
    private final CredentialCipher cipher;
    private final AuditService audit;
    private final ObjectMapper mapper = new ObjectMapper();

    /** v0.7：步进推进专用短事务（REQUIRES_NEW）——advanceTotpStep 是 @Modifying 更新，
     *  需独立事务提交；enable/disable 方法本身无 @Transactional。 */
    private final org.springframework.transaction.support.TransactionTemplate totpTx;

    /** 验证码失败计数（compute 原子写，风格对齐 AuthController.recordFail） */
    private final Map<Long, FailCount> verifyFails = new ConcurrentHashMap<>();

    /** v0.6.8：enable 按用户串行化——并发两次 enable 各自生成不同的恢复码集，
     *  后写覆盖先写，响应 A 返回的恢复码可能并非库中那套（紧急恢复时全部无效）。
     *  锁内重读实体并复查已启用状态，第二次直接拒绝。 */
    private final Map<Long, Object> enableLocks = new ConcurrentHashMap<>();

    private record FailCount(int count, long firstAt, long lockedUntil) {}

    public TotpController(UserRepo userRepo, CredentialCipher cipher, AuditService audit,
                          org.springframework.transaction.PlatformTransactionManager txManager) {
        this.userRepo = userRepo;
        this.cipher = cipher;
        this.audit = audit;
        this.totpTx = new org.springframework.transaction.support.TransactionTemplate(txManager);
        this.totpTx.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @GetMapping
    public Map<String, Object> status(Authentication auth) {
        UserEntity u = current(auth);
        return Map.of(
                "enabled", u.isTotpEnabled(),
                "enrolledAt", u.getTotpEnrolledAt() == null ? "" : u.getTotpEnrolledAt().toString());
    }

    /** 第一步：生成密钥（激活前可反复重新生成）。已开启者必须先经 disable（带动态码）关闭，防止 setup 成为无验证停用口（v0.5.3） */
    @PostMapping("/setup")
    public Map<String, Object> setup(Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        UserEntity u = current(auth);
        if (u.isTotpEnabled()) throw new IllegalArgumentException("已开启两步验证，请先关闭后再重新开通");
        String secret = TotpUtil.generateSecret();
        CredentialCipher.Sealed sealed = cipher.sealBytes(secret.getBytes(StandardCharsets.UTF_8));
        u.setTotpSecretCipher(sealed.cipher());
        u.setTotpNonce(sealed.nonce());
        u.setTotpEnabled(false);
        u.setRecoveryCodes(null);
        u.setTotpEnrolledAt(null);
        userRepo.save(u);

        String otpauth = "otpauth://totp/WebShell:" + me.getUsername()
                + "?secret=" + secret + "&issuer=WebShell&algorithm=SHA1&digits=6&period=30";
        audit.log(me, "TOTP_SETUP_STARTED", "开始开通两步验证");
        return Map.of("secret", secret, "otpauth", otpauth);
    }

    /** 第二步：首次验证码通过即激活，并一次性返回 10 个恢复码。
     *  v0.6.8：全程持用户级锁，锁内重读实体复查——并发重复 enable 只有一次生效，
     *  保证「返回给用户的恢复码」与「落库的那套」永远一致。 */
    @PostMapping("/enable")
    public Map<String, Object> enable(@RequestBody @Validated TotpCodeRequest req, Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        synchronized (enableLocks.computeIfAbsent(me.getId(), k -> new Object())) {
            UserEntity u = current(auth);
            if (u.isTotpEnabled()) throw new IllegalArgumentException("两步验证已开启，请勿重复操作");
            if (u.getTotpSecretCipher() == null) throw new IllegalArgumentException("请先生成二维码（setup）");
            String secret = new String(cipher.unsealBytes(u.getTotpSecretCipher(), u.getTotpNonce()), StandardCharsets.UTF_8);
            verifyCodeWithLimit(me, u, secret, req.code(), "验证码错误，请确认手机时间后重试");

            List<String> codes = TotpUtil.generateRecoveryCodes(10);
            List<String> hashes = codes.stream().map(c -> TotpUtil.sha256Hex(TotpUtil.normalizeRecoveryCode(c))).toList();
            u.setTotpEnabled(true);
            u.setTotpEnrolledAt(Instant.now());
            u.setRecoveryCodes(hashesJson(hashes));
            userRepo.save(u);
            audit.log(me, "TOTP_ENABLED", "两步验证已开启");
            return Map.of("enabled", true, "recoveryCodes", codes);
        }
    }

    /** 关闭 2FA：需当前动态码确认（F8.5）；同时使全部"记住设备"Cookie 失效（开通时间被清除） */
    @PostMapping("/disable")
    public Map<String, Object> disable(@RequestBody @Validated TotpCodeRequest req, Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        UserEntity u = current(auth);
        if (!u.isTotpEnabled()) throw new IllegalArgumentException("尚未开启两步验证");
        String secret = new String(cipher.unsealBytes(u.getTotpSecretCipher(), u.getTotpNonce()), StandardCharsets.UTF_8);
        verifyCodeWithLimit(me, u, secret, req.code(), "验证码错误");
        wipeTotp(u); // 不清 lastTotpStep：保留步进水位，重放窗不因关闭/重开 2FA 重新打开
        userRepo.save(u);
        audit.log(me, "TOTP_DISABLED", "两步验证已关闭");
        return Map.of("enabled", false);
    }

    // ---------- v0.6.6 验证码防爆破（enable/disable 共用） ----------
    // v0.7：动态码增加重放防护——命中步进经 advanceTotpStep 原子推进（0 行 = 重放），
    // 与登录路径（AuthController.verifySecondFactor）同一套语义。

    private void verifyCodeWithLimit(AppUserDetails me, UserEntity u, String secret, String code, String failMsg) {
        FailCount f = verifyFails.get(me.getId());
        if (f != null && f.lockedUntil() > System.currentTimeMillis()) {
            throw new ApiException(HttpStatus.LOCKED, "TOTP_LOCKED", "验证失败次数过多，请 10 分钟后再试");
        }
        long step = verifyTotpStep(secret, code);
        if (step > 0) {
            Integer advanced = totpTx.execute(t -> userRepo.advanceTotpStep(me.getId(), step));
            if (advanced != null && advanced > 0) {
                // 步进同步回内存快照：enable/disable 随后 userRepo.save(u) 是 merge 落回
                // 脱管实体全字段，不同步会把刚推进的 last_totp_step 覆盖回 null（击穿重放防护）
                u.setLastTotpStep(step);
                verifyFails.remove(me.getId());
                return;
            }
            // 步进未推进 = 同码/旧码重放，按验证失败处理（同样计入防爆破计数）
        }
        recordVerifyFail(me);
        throw new IllegalArgumentException(failMsg);
    }

    /** 包级供测试隔离真实 TOTP 计算（HMAC 时间窗本身无确定性注入点）；返回命中的绝对步进 */
    long verifyTotpStep(String secret, String code) {
        return TotpUtil.verifyStep(secret, code);
    }

    /** 失败计数（窗口外重新计数；达阈值锁定并写审计） */
    private void recordVerifyFail(AppUserDetails me) {
        FailCount next = verifyFails.compute(me.getId(), (k, prev) -> {
            long now = System.currentTimeMillis();
            boolean staleWindow = prev == null || prev.firstAt() < now - LOCK_MS;
            int count = staleWindow ? 1 : prev.count() + 1;
            return new FailCount(count, now, count >= MAX_FAILS ? now + LOCK_MS : 0);
        });
        if (next.count() == MAX_FAILS) {
            audit.log(me, "TOTP_VERIFY_LOCKED", "两步验证码连续 " + MAX_FAILS + " 次失败，锁定 10 分钟（用户: "
                    + me.getUsername() + "）");
        }
    }

    static void wipeTotp(UserEntity u) {
        u.setTotpSecretCipher(null);
        u.setTotpNonce(null);
        u.setTotpEnabled(false);
        u.setRecoveryCodes(null);
        u.setTotpEnrolledAt(null);
    }

    private UserEntity current(Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        return userRepo.findById(me.getId()).orElseThrow();
    }

    private String hashesJson(List<String> hashes) {
        try {
            return mapper.writeValueAsString(hashes);
        } catch (Exception e) {
            throw new IllegalStateException("恢复码序列化失败", e);
        }
    }
}
