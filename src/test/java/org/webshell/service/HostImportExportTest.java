package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.HostAclRepo;
import org.webshell.repo.HostRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.SshConnectionService;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 主机 CSV 导出/导入（F10.1/F10.2）：S18 无凭据、dry-run 无副作用、upsert 只动非凭据字段。 */
class HostImportExportTest {

    private static final String HEAD = HostCsv.HEADER + "\r\n";

    private final HostRepo hostRepo = mock(HostRepo.class);
    private final HostAclRepo aclRepo = mock(HostAclRepo.class);
    private final AuditService audit = mock(AuditService.class);
    private final SshConnectionService ssh = mock(SshConnectionService.class);

    private final AppUserDetails admin = user(1L, "admin", UserEntity.Role.ADMIN);
    private final AppUserDetails user = user(2L, "bob", UserEntity.Role.USER);

    private HostBulkService service;
    private HostService hostService;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties();
        CredentialCipher cipher = new CredentialCipher(props);
        hostService = new HostService(hostRepo, aclRepo, cipher, ssh);
        service = new HostBulkService(hostRepo, hostService, audit, props);
        // 内存版 repo：save 透传并分配 id
        java.util.Map<Long, HostEntity> db = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicLong seq = new AtomicLong(10);
        when(hostRepo.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(db.get(i.getArgument(0))));
        when(hostRepo.findAll()).thenAnswer(i -> new java.util.ArrayList<>(db.values()));
        when(hostRepo.save(any())).thenAnswer(i -> {
            HostEntity h = i.getArgument(0);
            if (h.getId() == null) h.setId(seq.incrementAndGet());
            db.put(h.getId(), h);
            return h;
        });
        when(hostRepo.findAllByHostnameAndPortAndSshUsernameAllIgnoreCase(any(), org.mockito.ArgumentMatchers.anyInt(), any()))
                .thenAnswer(i -> db.values().stream()
                        .filter(h -> h.getHostname().equalsIgnoreCase(i.getArgument(0))
                                && h.getPort() == (Integer) i.getArgument(1)
                                && h.getSshUsername().equalsIgnoreCase(i.getArgument(2)))
                        .collect(java.util.stream.Collectors.toList()));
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

    // ---------- 导出（F10.1） ----------

    @Test
    void exportForbiddenForNonAdmin() {
        assertThrows(SecurityException.class, () -> service.exportCsv(user));
    }

    @Test
    void exportContainsRowsButNeverCredentials() {
        // v0.6.6：导出改走 findAllForExport 投影（仅导出列，不加载 secret_cipher LOB）
        when(hostRepo.findAllForExport()).thenReturn(java.util.List.of(
                new org.webshell.domain.HostExportRow("web1", "10.0.0.1", 2222, "root",
                        HostEntity.AuthType.PASSWORD, "g1", "含,逗号")));

        byte[] bytes = service.exportCsv(admin);
        String csv = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(csv.startsWith("﻿" + HEAD), "UTF-8 BOM + 表头");
        assertTrue(csv.contains("web1,10.0.0.1,2222,root,PASSWORD,g1,\"含,逗号\"\r\n"));
        verify(audit).log(eq(admin), eq("HOST_EXPORT"), any());
    }

    // ---------- 导入（F10.2） ----------

    @Test
    void importForbiddenForNonAdmin() {
        assertThrows(SecurityException.class,
                () -> service.importCsv(user, HEAD + "a,h,22,u,PASSWORD,,\r\n", true));
    }

    @Test
    void dryRunReportsWithoutSideEffectsOrAudit() {
        String csv = HEAD
                + "web1,10.0.0.1,22,root,PASSWORD,grp,备注\r\n"
                + "bad,h2,99999,u,PASSWORD,,\r\n"; // 端口非法
        HostBulkService.ImportReport r = service.importCsv(admin, csv, true);

        assertEquals(2, r.total());
        assertEquals(1, r.okCount());
        assertEquals(1, r.errorCount());
        assertEquals(1, r.createCount());
        assertFalse(r.applied());
        assertEquals("CREATE", r.rows().get(0).action());
        assertTrue(r.rows().get(1).reason().contains("端口"));
        verify(hostRepo, never()).save(any());
        verify(audit, never()).log(any(), any(), any());
    }

    @Test
    void applyCreatesHostWithEmptyCredentialPlaceholder() {
        String csv = HEAD + "web1,10.0.0.1,22,root,PASSWORD,grp,备注\r\n";
        HostBulkService.ImportReport r = service.importCsv(admin, csv, false);

        assertTrue(r.applied());
        assertEquals(1, r.createCount());
        ArgumentCaptor<HostEntity> cap = ArgumentCaptor.forClass(HostEntity.class);
        verify(hostRepo).save(cap.capture());
        HostEntity saved = cap.getValue();
        assertEquals("web1", saved.getName());
        assertEquals("", saved.getSecretCipher(), "导入创建空凭据占位，导入后补填");
        assertEquals("", saved.getSecretNonce());
        assertEquals(admin.getId(), saved.getOwnerId());
        verify(audit).log(eq(admin), eq("HOST_IMPORT"), org.mockito.ArgumentMatchers.contains("新建 1"));

        // 未补填凭据前，连接类操作统一被拦
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> hostService.loadCredential(saved));
        assertTrue(e.getMessage().contains("尚未设置 SSH 凭据"));
    }

    @Test
    void applyUpdatesOnlyNonCredentialFields() {
        HostEntity existing = new HostEntity();
        existing.setId(5L);
        existing.setName("旧名");
        existing.setHostname("10.0.0.1");
        existing.setPort(22);
        existing.setSshUsername("root");
        existing.setAuthType(HostEntity.AuthType.PASSWORD);
        existing.setSecretCipher("KEEP-ME");
        existing.setSecretNonce("N");
        existing.setOwnerId(user.getId());
        when(hostRepo.findAllByHostnameAndPortAndSshUsernameAllIgnoreCase(eq("10.0.0.1"), eq(22), eq("root")))
                .thenReturn(java.util.List.of(existing));

        String csv = HEAD + "新名,10.0.0.1,22,root,KEY,新组,新备注\r\n";
        HostBulkService.ImportReport r = service.importCsv(admin, csv, false);

        assertEquals(1, r.updateCount());
        assertEquals(0, r.createCount());
        assertEquals("UPDATE", r.rows().get(0).action());
        assertNotNull(r.rows().get(0).reason(), "认证类型变化应提示重填凭据");
        assertEquals("新名", existing.getName());
        assertEquals(HostEntity.AuthType.KEY, existing.getAuthType());
        assertEquals("新组", existing.getGroupName());
        assertEquals("新备注", existing.getRemark());
        assertEquals("10.0.0.1", existing.getHostname(), "匹配键不参与更新");
        assertEquals(22, existing.getPort());
        assertEquals("KEEP-ME", existing.getSecretCipher(), "凭据不随导入变更");
        assertEquals(user.getId(), existing.getOwnerId(), "属主不变");
    }

    @Test
    void inFileDuplicateAndBadRowsAreReportedNotApplied() {
        String csv = HEAD
                + "a,h,22,u,PASSWORD,,\r\n"
                + "b,H,22,U,PASSWORD,,\r\n"   // 与第一行同键（忽略大小写）→ 文件内重复
                + "c,h2,,u,BADTYPE,,\r\n";    // 认证类型非法
        HostBulkService.ImportReport r = service.importCsv(admin, csv, false);

        assertEquals(3, r.total());
        assertEquals(1, r.okCount());
        assertEquals(2, r.errorCount());
        assertTrue(r.rows().get(1).reason().contains("文件内重复"));
        assertTrue(r.rows().get(2).reason().contains("认证类型"));
        verify(hostRepo).save(any()); // 只应用了 1 行
    }

    @Test
    void reportLineNumbersSkipHeader() {
        // 导入报告行号从 2 开始（1 为表头）；正常行 reason 为空
        String csv = HEAD + "a,h,22,u,PASSWORD,,\r\n";
        HostBulkService.ImportReport r = service.importCsv(admin, csv, true);
        assertEquals(2, r.rows().get(0).line());
        assertNull(r.rows().get(0).reason());
    }

    /** v0.6.1：库内同键主机多于一台时报行级错误，不再抛 IncorrectResultSizeDataAccessException 变 500 */
    @Test
    void duplicateKeyHostsInDbReportedAsRowError() {
        HostEntity a = new HostEntity();
        a.setId(11L); a.setName("dup-a"); a.setHostname("10.0.0.9"); a.setPort(22);
        a.setSshUsername("root"); a.setAuthType(HostEntity.AuthType.PASSWORD);
        HostEntity b = new HostEntity();
        b.setId(12L); b.setName("dup-b"); b.setHostname("10.0.0.9"); b.setPort(22);
        b.setSshUsername("root"); b.setAuthType(HostEntity.AuthType.PASSWORD);
        when(hostRepo.findAllByHostnameAndPortAndSshUsernameAllIgnoreCase(eq("10.0.0.9"), eq(22), eq("root")))
                .thenReturn(java.util.List.of(a, b));

        HostBulkService.ImportReport r = service.importCsv(admin,
                HEAD + "dup,10.0.0.9,22,root,PASSWORD,,\r\n", false);

        assertEquals(1, r.total());
        assertEquals(0, r.okCount());
        assertEquals(1, r.errorCount());
        assertFalse(r.rows().get(0).ok());
        assertTrue(r.rows().get(0).reason().contains("同键主机"),
                "应提示重复键原因: " + r.rows().get(0).reason());
        verify(hostRepo, never()).save(any());
    }
}
