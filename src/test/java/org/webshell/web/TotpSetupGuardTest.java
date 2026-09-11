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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.5.3：已开启 2FA 的用户调用 setup 必须被拒绝——
 * 否则 setup 成为绕过 disable（需动态码确认）的无验证停用口。
 */
class TotpSetupGuardTest {

    private final UserRepo userRepo = mock(UserRepo.class);
    private final CredentialCipher cipher = mock(CredentialCipher.class);
    private final AuditService audit = mock(AuditService.class);
    private final Authentication auth = mock(Authentication.class);

    private TotpController controller;
    private UserEntity entity;

    @BeforeEach
    void setUp() {
        controller = new TotpController(userRepo, cipher, audit,
                mock(org.springframework.transaction.PlatformTransactionManager.class));
        entity = new UserEntity();
        entity.setId(7L);
        entity.setUsername("alice");
        when(userRepo.findById(7L)).thenReturn(Optional.of(entity));
        when(auth.getPrincipal()).thenReturn(new AppUserDetails(entity));
    }

    @Test
    void setupRejectedWhenAlreadyEnabled() {
        entity.setTotpEnabled(true);
        entity.setTotpEnrolledAt(java.time.Instant.now());

        assertThrows(IllegalArgumentException.class, () -> controller.setup(auth));
        assertEquals(true, entity.isTotpEnabled(), "已开启状态不得被 setup 改动");
        verify(userRepo, never()).save(entity);
        verify(cipher, never()).sealBytes(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void setupAllowedWhenNotEnabled() {
        entity.setTotpEnabled(false);
        when(cipher.sealBytes(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new CredentialCipher.Sealed(new byte[]{1}, new byte[]{2}));

        var out = controller.setup(auth);

        assertEquals(false, entity.isTotpEnabled());
        assertEquals(32, out.get("secret").toString().length(), "20 字节密钥的 Base32（无填充）恒为 32 字符");
        verify(userRepo).save(entity);
        verify(audit).log(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("TOTP_SETUP_STARTED"),
                org.mockito.ArgumentMatchers.anyString());
    }
}
