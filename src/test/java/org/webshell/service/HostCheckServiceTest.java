package org.webshell.service;

import org.apache.sshd.server.SshServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.webshell.MiniSshd;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialCipher;
import org.webshell.crypto.CredentialRecord;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.HostAclRepo;
import org.webshell.repo.HostRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.AddressGuard;
import org.webshell.ssh.SshConnectionPool;
import org.webshell.ssh.SshConnectionService;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批量连通性巡检（F10.3，v0.5）：真实 MiniSshd 链路——UP/DOWN 回填 last_check_*，
 * 无凭据主机明确报错，并发多台正常工作。
 */
class HostCheckServiceTest {

    private static SshServer sshd;
    private static AppProperties props;
    private static CredentialCipher cipher;
    private static final AuditService audit = mock(AuditService.class);
    private static final HostAclRepo aclRepo = mock(HostAclRepo.class);

    private static final AppUserDetails ADMIN = user(1L, "admin", UserEntity.Role.ADMIN);
    private static final AppUserDetails OTHER = user(2L, "bob", UserEntity.Role.USER);

    private HostRepo hostRepo;
    private Map<Long, HostEntity> db;
    private HostBulkService service;

    @BeforeAll
    static void startServer() throws Exception {
        sshd = MiniSshd.create(0, Files.createTempDirectory("webshell-check-home"));
        sshd.start();

        props = new AppProperties();
        props.setDataDir(Files.createTempDirectory("webshell-data").toString());
        props.getTargetGuard().setAllowLoopback(true); // 本机 MiniSshd 联调（AGENTS.md 约定）
        cipher = new CredentialCipher(props);
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (sshd != null) sshd.stop(true);
    }

    @BeforeEach
    void setUp() {
        hostRepo = mock(HostRepo.class);
        db = new ConcurrentHashMap<>();
        AtomicLong seq = new AtomicLong(0);
        when(hostRepo.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(db.get(i.getArgument(0))));
        when(hostRepo.save(any())).thenAnswer(i -> {
            HostEntity h = i.getArgument(0);
            if (h.getId() == null) h.setId(seq.incrementAndGet());
            db.put(h.getId(), h);
            return h;
        });
        // v0.6.6：recordCheck 改单语句 UPDATE，mock 需模拟其语义（写回内存库两列）
        when(hostRepo.updateCheckStatus(anyLong(), any(), anyString())).thenAnswer(i -> {
            HostEntity h = db.get(i.getArgument(0));
            if (h == null) return 0;
            h.setLastCheckAt(i.getArgument(1));
            h.setLastCheckStatus(i.getArgument(2));
            return 1;
        });

        SshConnectionService ssh = new SshConnectionService(props, new AddressGuard(props),
                new SshConnectionPool(props));
        HostService hostService = new HostService(hostRepo, aclRepo, cipher, ssh);
        service = new HostBulkService(hostRepo, hostService, audit, props);
    }

    private HostEntity host(String name, String password, long ownerId) {
        HostEntity h = new HostEntity();
        h.setName(name);
        h.setHostname("127.0.0.1");
        h.setPort(sshd.getPort());
        h.setSshUsername("test");
        h.setAuthType(HostEntity.AuthType.PASSWORD);
        CredentialCipher.Sealed sealed = cipher.seal(
                new CredentialRecord(HostEntity.AuthType.PASSWORD, password, ""));
        h.setSecretCipher(java.util.Base64.getEncoder().encodeToString(sealed.cipher()));
        h.setSecretNonce(java.util.Base64.getEncoder().encodeToString(sealed.nonce()));
        h.setOwnerId(ownerId);
        return hostRepo.save(h);
    }

    @Test
    void upHostRecordedAndFingerprintWritten() {
        HostEntity h = host("ok-host", "pw", ADMIN.getId());
        List<HostBulkService.CheckResult> rs = service.check(ADMIN, List.of(h.getId()));

        assertEquals(1, rs.size());
        assertTrue(rs.get(0).ok(), "MiniSshd 正确凭据应 UP: " + rs.get(0).error());
        assertEquals("UP", db.get(h.getId()).getLastCheckStatus());
        assertNotNull(db.get(h.getId()).getLastCheckAt());
        assertNotNull(db.get(h.getId()).getHostKeyFingerprint(), "巡检与单台测试同一链路：TOFU 首连回写");
        verify(audit, org.mockito.Mockito.atLeastOnce()).log(eq(ADMIN), eq("HOST_CHECK"), any());
    }

    @Test
    void badCredentialRecordedDown() {
        HostEntity h = host("bad-cred", "wrong-password", ADMIN.getId());
        List<HostBulkService.CheckResult> rs = service.check(ADMIN, List.of(h.getId()));

        assertFalse(rs.get(0).ok());
        assertNotNull(rs.get(0).error());
        assertEquals("DOWN", db.get(h.getId()).getLastCheckStatus());
    }

    @Test
    void credentialLessHostFailsWithClearMessage() {
        HostEntity h = host("no-cred", "pw", ADMIN.getId());
        h.setSecretCipher(""); // 模拟导入后未补填（F10.2）
        db.put(h.getId(), h);

        List<HostBulkService.CheckResult> rs = service.check(ADMIN, List.of(h.getId()));
        assertFalse(rs.get(0).ok());
        assertTrue(rs.get(0).error().contains("尚未设置 SSH 凭据"), rs.get(0).error());
        assertEquals("DOWN", db.get(h.getId()).getLastCheckStatus());
    }

    @Test
    void invisibleHostReportedNotFatal() {
        HostEntity h = host("other-owner-host", "pw", ADMIN.getId());
        // OTHER 无 ACL、非属主：该行报错，不影响其余主机
        HostEntity ok = host("ok-host", "pw", OTHER.getId());
        List<HostBulkService.CheckResult> rs = service.check(OTHER, List.of(h.getId(), ok.getId()));

        assertEquals(2, rs.size());
        assertFalse(rs.stream().filter(r -> r.hostId() == h.getId()).findFirst().orElseThrow().ok());
        assertTrue(rs.stream().filter(r -> r.hostId() == ok.getId()).findFirst().orElseThrow().ok());
    }

    @Test
    void concurrentChecksAllSucceed() {
        List<Long> ids = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) ids.add(host("host-" + i, "pw", ADMIN.getId()).getId());
        List<HostBulkService.CheckResult> rs = service.check(ADMIN, ids);

        assertEquals(4, rs.size());
        assertTrue(rs.stream().allMatch(HostBulkService.CheckResult::ok));
        assertTrue(db.values().stream().allMatch(x -> "UP".equals(x.getLastCheckStatus())));
    }

    @Test
    void batchLimitAndEmptyInputRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.check(ADMIN, List.of()));
        assertThrows(IllegalArgumentException.class, () -> service.check(ADMIN, null));
        List<Long> tooMany = new java.util.ArrayList<>();
        for (int i = 0; i < props.getHosts().getCheckBatchLimit() + 1; i++) tooMany.add((long) i);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.check(ADMIN, tooMany));
        assertTrue(e.getMessage().contains("最多"));
    }

    private static AppUserDetails user(long id, String name, UserEntity.Role role) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(name);
        u.setPasswordHash("x");
        u.setRole(role);
        u.setEnabled(true);
        return new AppUserDetails(u);
    }
}
