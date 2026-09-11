package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.HostAclRepo;
import org.webshell.repo.HostRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.SshConnectionService;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * v0.6.11 主机 REST 路径字段长度上限：
 * 此前 apply() 只校验非空/端口，超长字段穿透到 DB 抛 DataIntegrityViolationException
 * 落入兜底 handler 返回 500；上限与实体列宽及 CSV 导入路径（HostCsv.parseRow）一致。
 */
class HostServiceFieldLimitTest {

    private final HostRepo hostRepo = mock(HostRepo.class);
    private final HostAclRepo aclRepo = mock(HostAclRepo.class);
    private final SshConnectionService ssh = mock(SshConnectionService.class);
    private HostService service;

    private static final AppUserDetails OWNER = new AppUserDetails(userEntity());

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties();
        CredentialCipher cipher = new CredentialCipher(props);
        service = new HostService(hostRepo, aclRepo, cipher, ssh);
        AtomicLong seq = new AtomicLong(10);
        when(hostRepo.save(any())).thenAnswer(i -> {
            HostEntity h = i.getArgument(0);
            if (h.getId() == null) h.setId(seq.incrementAndGet());
            return h;
        });
        when(hostRepo.findById(anyLong())).thenAnswer(i -> Optional.empty());
    }

    private static UserEntity userEntity() {
        UserEntity u = new UserEntity();
        u.setId(1L);
        u.setUsername("admin");
        u.setPasswordHash("x");
        u.setRole(UserEntity.Role.ADMIN);
        u.setEnabled(true);
        return u;
    }

    private static String repeat(char c, int n) {
        return String.valueOf(c).repeat(n);
    }

    private IllegalArgumentException rejected(Runnable call, String fieldHint) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call::run);
        assertTrue(e.getMessage().contains(fieldHint), "unexpected message: " + e.getMessage());
        return e;
    }

    @Test
    void createRejectsOversizedFields() {
        rejected(() -> service.create(OWNER, repeat('n', 129), "h", 22, "root",
                HostEntity.AuthType.PASSWORD, "pw", null, true, "", "", null), "名称过长");
        rejected(() -> service.create(OWNER, "name", repeat('h', 256), 22, "root",
                HostEntity.AuthType.PASSWORD, "pw", null, true, "", "", null), "主机地址过长");
        rejected(() -> service.create(OWNER, "name", "h", 22, repeat('u', 65),
                HostEntity.AuthType.PASSWORD, "pw", null, true, "", "", null), "SSH 用户名过长");
        rejected(() -> service.create(OWNER, "name", "h", 22, "root",
                HostEntity.AuthType.PASSWORD, "pw", null, true, repeat('g', 65), "", null), "分组过长");
        rejected(() -> service.create(OWNER, "name", "h", 22, "root",
                HostEntity.AuthType.PASSWORD, "pw", null, true, "", repeat('r', 513), null), "备注过长");
    }

    @Test
    void createRejectsOversizedCredential() {
        rejected(() -> service.create(OWNER, "name", "h", 22, "root",
                HostEntity.AuthType.PASSWORD, repeat('p', 65537), null, true, "", "", null), "凭据过长");
        rejected(() -> service.create(OWNER, "name", "h", 22, "root",
                HostEntity.AuthType.KEY, "key", repeat('x', 129), true, "", "", null), "密钥口令过长");
    }

    @Test
    void boundaryLengthsPass() {
        // 恰好等长的字段必须通过（≤ 与 < 的边界）；凭据占 65536 上限内
        HostEntity h = assertDoesNotThrow(() -> service.create(OWNER, repeat('n', 128), repeat('h', 255), 22,
                repeat('u', 64), HostEntity.AuthType.PASSWORD, repeat('p', 65536), repeat('x', 128),
                true, repeat('g', 64), repeat('r', 512), null));
        assertEquals(255, h.getHostname().length());
    }
}
