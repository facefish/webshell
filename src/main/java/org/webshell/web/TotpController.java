package org.webshell.web;

import com.fasterxml.jackson.databind.ObjectMapper;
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

/**
 * 用户自助管理 TOTP 双因子认证（F8）：开通（S14：密钥加密存储、恢复码仅存哈希）。
 */
@RestController
@RequestMapping("/api/me/totp")
@Validated
public class TotpController {

    record TotpCodeRequest(@jakarta.validation.constraints.NotBlank String code) {}

    private final UserRepo userRepo;
    private final CredentialCipher cipher;
    private final AuditService audit;
    private final ObjectMapper mapper = new ObjectMapper();

    public TotpController(UserRepo userRepo, CredentialCipher cipher, AuditService audit) {
        this.userRepo = userRepo;
        this.cipher = cipher;
        this.audit = audit;
    }

    @GetMapping
    public Map<String, Object> status(Authentication auth) {
        UserEntity u = current(auth);
        return Map.of(
                "enabled", u.isTotpEnabled(),
                "enrolledAt", u.getTotpEnrolledAt() == null ? "" : u.getTotpEnrolledAt().toString());
    }

    /** 第一步：生成密钥（激活前可反复重新生成） */
    @PostMapping("/setup")
    public Map<String, Object> setup(Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        UserEntity u = current(auth);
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

    /** 第二步：首次验证码通过即激活，并一次性返回 10 个恢复码 */
    @PostMapping("/enable")
    public Map<String, Object> enable(@RequestBody @Validated TotpCodeRequest req, Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        UserEntity u = current(auth);
        if (u.getTotpSecretCipher() == null) throw new IllegalArgumentException("请先生成二维码（setup）");
        String secret = new String(cipher.unsealBytes(u.getTotpSecretCipher(), u.getTotpNonce()), StandardCharsets.UTF_8);
        if (!TotpUtil.verify(secret, req.code())) throw new IllegalArgumentException("验证码错误，请确认手机时间后重试");

        List<String> codes = TotpUtil.generateRecoveryCodes(10);
        List<String> hashes = codes.stream().map(c -> TotpUtil.sha256Hex(TotpUtil.normalizeRecoveryCode(c))).toList();
        u.setTotpEnabled(true);
        u.setTotpEnrolledAt(Instant.now());
        u.setRecoveryCodes(hashesJson(hashes));
        userRepo.save(u);
        audit.log(me, "TOTP_ENABLED", "两步验证已开启");
        return Map.of("enabled", true, "recoveryCodes", codes);
    }

    /** 关闭 2FA：需当前动态码确认（F8.5）；同时使全部"记住设备"Cookie 失效（开通时间被清除） */
    @PostMapping("/disable")
    public Map<String, Object> disable(@RequestBody @Validated TotpCodeRequest req, Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        UserEntity u = current(auth);
        if (!u.isTotpEnabled()) throw new IllegalArgumentException("尚未开启两步验证");
        String secret = new String(cipher.unsealBytes(u.getTotpSecretCipher(), u.getTotpNonce()), StandardCharsets.UTF_8);
        if (!TotpUtil.verify(secret, req.code())) throw new IllegalArgumentException("验证码错误");
        wipeTotp(u);
        userRepo.save(u);
        audit.log(me, "TOTP_DISABLED", "两步验证已关闭");
        return Map.of("enabled", false);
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
