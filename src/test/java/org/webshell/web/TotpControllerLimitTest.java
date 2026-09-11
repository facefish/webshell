package org.webshell.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.6.6：enable/disable 的动态码防爆破——5 次失败锁 10 分钟（TOTP_LOCKED/423），
 * 成功校验清零计数。原先已登录会话可对 disable 在线穷举 6 位动态码绕过 2FA。
 * verifyTotpStep（v0.7 由布尔 verifyTotpCode 演化，返回命中步进）抽为包级方法供
 * spy 隔离（TOTP 时间窗无确定性注入点）。
 * v0.7：动态码重放防护——步进推进（advanceTotpStep）0 行时按验证失败处理。
 */
class TotpControllerLimitTest {

    private final UserRepo userRepo = mock(UserRepo.class);
    private final CredentialCipher cipher = mock(CredentialCipher.class);
    private final AuditService audit = mock(AuditService.class);
    private final Authentication auth = mock(Authentication.class);

    private TotpController controller;
    private UserEntity entity;

    /** spy 成功路径注入的假步进值（只需 > 0 且推进成功） */
    private static final long STEP = 60_000_000L;

    @BeforeEach
    void setUp() {
        // REQUIRES_NEW 模板基于 mock 事务管理器：getTransaction 返回 null，
        // TransactionTemplate.execute 仍同步执行回调（与 AuthControllerTest 同一手法）
        org.springframework.transaction.PlatformTransactionManager txManager =
                mock(org.springframework.transaction.PlatformTransactionManager.class);
        controller = org.mockito.Mockito.spy(new TotpController(userRepo, cipher, audit, txManager));
        entity = new UserEntity();
        entity.setId(7L);
        entity.setUsername("alice");
        entity.setTotpEnabled(true);
        entity.setTotpSecretCipher(new byte[]{1});
        entity.setTotpNonce(new byte[]{2});
        when(userRepo.findById(7L)).thenReturn(Optional.of(entity));
        when(auth.getPrincipal()).thenReturn(new AppUserDetails(entity));
        when(cipher.unsealBytes(any(), any())).thenReturn("SECRET".getBytes());
        // 默认步进推进成功（重放用例单独改写为 0）
        when(userRepo.advanceTotpStep(anyLong(), anyLong())).thenReturn(1);
        doReturn(-1L).when(controller).verifyTotpStep(anyString(), anyString());
    }

    private TotpController.TotpCodeRequest code(String c) {
        return new TotpController.TotpCodeRequest(c);
    }

    @Test
    void disableLockedAfterFiveFailures() {
        for (int i = 0; i < 5; i++) {
            assertThrows(IllegalArgumentException.class, () -> controller.disable(code("000000"), auth),
                    "前 5 次失败是普通验证码错误，不是锁定");
        }
        ApiException e = assertThrows(ApiException.class, () -> controller.disable(code("000000"), auth));
        assertEquals(org.springframework.http.HttpStatus.LOCKED, e.getStatus());
        assertEquals("TOTP_LOCKED", e.getCode());
        verify(audit).log(any(), eq("TOTP_VERIFY_LOCKED"), contains("alice"));
    }

    @Test
    void lockedUserCannotUnlockEvenWithCorrectCode() {
        for (int i = 0; i < 5; i++) {
            assertThrows(IllegalArgumentException.class, () -> controller.disable(code("000000"), auth));
        }
        // 锁定期内即使动态码正确也直接拒绝（防"锁定后继续穷举"）
        doReturn(STEP).when(controller).verifyTotpStep(anyString(), anyString());
        ApiException e = assertThrows(ApiException.class, () -> controller.disable(code("123456"), auth));
        assertEquals("TOTP_LOCKED", e.getCode());
        assertTrue(entity.isTotpEnabled(), "锁定期内 2FA 不得被关闭");
    }

    @Test
    void successResetsFailureCount() {
        entity.setTotpEnabled(false); // 走 enable 路径（成功后不清 secretCipher，可继续复用）
        for (int i = 0; i < 4; i++) {
            assertThrows(IllegalArgumentException.class, () -> controller.enable(code("000000"), auth));
        }
        doReturn(STEP).when(controller).verifyTotpStep(anyString(), anyString());
        assertEquals(true, controller.enable(code("123456"), auth).get("enabled"), "正确码应成功开通");

        // 计数已清零：需再连续失败 5 次才进入锁定，第 5 次仍是普通错误。
        // 换 disable 路径（enable 已成功，v0.6.8 起重复 enable 在锁内复查即被拒，
        // 不再进入验证码校验/计数；enable/disable 共用同一限速器）
        doReturn(-1L).when(controller).verifyTotpStep(anyString(), anyString());
        for (int i = 0; i < 5; i++) {
            assertThrows(IllegalArgumentException.class, () -> controller.disable(code("000000"), auth));
        }
        assertThrows(ApiException.class, () -> controller.disable(code("000000"), auth));
    }

    @Test
    void enableSharesTheSameLimiter() {
        entity.setTotpEnabled(false); // enable 前置：尚未开启
        for (int i = 0; i < 5; i++) {
            assertThrows(IllegalArgumentException.class, () -> controller.enable(code("000000"), auth));
        }
        ApiException e = assertThrows(ApiException.class, () -> controller.enable(code("000000"), auth));
        assertEquals("TOTP_LOCKED", e.getCode());
    }

    /** v0.6.8：enable 锁内复查已启用——并发/重复 enable 第二次直接拒绝，
     *  保证返回给用户的恢复码与落库的那套永远一致（原先后写覆盖先写）。 */
    @Test
    void enableRejectsWhenAlreadyEnabled() {
        entity.setTotpEnabled(true); // setUp 默认已开启
        doReturn(STEP).when(controller).verifyTotpStep(anyString(), anyString());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> controller.enable(code("123456"), auth));
        assertTrue(e.getMessage().contains("已开启"), e.getMessage());
        verify(userRepo, never()).save(any());
    }

    /** v0.7：码值正确但步进推进 0 行（同码重放/旧码）——disable/enable 一律按验证失败拒绝，
     *  且计入防爆破计数（连续 5 次重放同样触发锁定）。 */
    @Test
    void replayedCodeRejectedWhenStepNotAdvanced() {
        doReturn(STEP).when(controller).verifyTotpStep(anyString(), anyString());
        when(userRepo.advanceTotpStep(anyLong(), anyLong())).thenReturn(0); // 步进未推进 = 重放

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> controller.disable(code("123456"), auth));
        assertTrue(e.getMessage().contains("验证码错误"), e.getMessage());
        assertTrue(entity.isTotpEnabled(), "重放码不得关闭 2FA");
        verify(userRepo, never()).save(any());
    }
}
