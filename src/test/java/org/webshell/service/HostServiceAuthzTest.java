package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.HostAclEntity;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.HostAclRepo;
import org.webshell.repo.HostRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.SshConnectionService;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * v0.5.2 主机变更权限：修改/删除仅限 owner 或 ADMIN；
 * ACL 用户仅保留连接/测试等使用权限（getVisibleHost 语义不变）。
 */
class HostServiceAuthzTest {

    private final HostRepo hostRepo = mock(HostRepo.class);
    private final HostAclRepo aclRepo = mock(HostAclRepo.class);
    private final SshConnectionService ssh = mock(SshConnectionService.class);

    private final AppUserDetails admin = user(1L, "admin", UserEntity.Role.ADMIN);
    private final AppUserDetails owner = user(2L, "alice", UserEntity.Role.USER);
    private final AppUserDetails aclUser = user(3L, "bob", UserEntity.Role.USER);

    private HostService service;
    private Map<Long, HostEntity> db;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties();
        CredentialCipher cipher = new CredentialCipher(props);
        service = new HostService(hostRepo, aclRepo, cipher, ssh);
        db = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicLong seq = new AtomicLong(10);
        when(hostRepo.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(db.get(i.getArgument(0))));
        when(hostRepo.save(any())).thenAnswer(i -> {
            HostEntity h = i.getArgument(0);
            if (h.getId() == null) h.setId(seq.incrementAndGet());
            db.put(h.getId(), h);
            return h;
        });
        // alice 拥有主机 100；bob 被授权访问
        db.put(100L, host(100L, 2L));
        when(aclRepo.findByUserId(3L)).thenReturn(List.of(acl(100L, 3L)));
        // v0.6.3：getVisibleHost 的 ACL 判定改为 exists 探测
        when(aclRepo.existsByUserIdAndHostId(3L, 100L)).thenReturn(true);
    }

    private static HostAclEntity acl(long hostId, long userId) {
        HostAclEntity a = new HostAclEntity();
        a.setHostId(hostId);
        a.setUserId(userId);
        return a;
    }

    private static HostEntity host(long id, long ownerId) {
        HostEntity h = new HostEntity();
        h.setId(id);
        h.setOwnerId(ownerId);
        h.setName("h" + id);
        return h;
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

    private void update(AppUserDetails u, long id) {
        service.update(u, id, "new-name", "10.0.0.1", 22, "root",
                HostEntity.AuthType.PASSWORD, null, null, true, "", "", null);
    }

    @Test
    void aclUserCannotUpdateOthersHost() {
        SecurityException e = assertThrows(SecurityException.class, () -> update(aclUser, 100L));
        assertTrue(e.getMessage().contains("所有者或管理员"), e.getMessage());
    }

    @Test
    void aclUserCannotDeleteOthersHost() {
        SecurityException e = assertThrows(SecurityException.class, () -> service.delete(aclUser, 100L));
        assertTrue(e.getMessage().contains("所有者或管理员"), e.getMessage());
    }

    @Test
    void ownerCanUpdateAndDelete() {
        assertDoesNotThrow(() -> update(owner, 100L));
        assertDoesNotThrow(() -> service.delete(owner, 100L));
    }

    @Test
    void adminCanUpdateAndDeleteOthersHost() {
        assertDoesNotThrow(() -> update(admin, 100L));
        assertDoesNotThrow(() -> service.delete(admin, 100L));
    }

    @Test
    void aclUserStillSeesGrantedHost() {
        // ACL 语义不变：连接/测试等使用类操作仍放行
        assertDoesNotThrow(() -> service.getVisibleHost(100L, aclUser));
        SecurityException e = assertThrows(SecurityException.class, () -> service.getVisibleHost(100L, user(4L, "carol", UserEntity.Role.USER)));
        assertTrue(e.getMessage().contains("无权访问"), e.getMessage());
    }

    // ---------- v0.6.9：listVisible 已删除，可见性三分支语义改由 hostListRows 验证（同一分流） ----------

    private static org.webshell.domain.HostListRow row(long id, String name) {
        return new org.webshell.domain.HostListRow(id, name, name + ".local", 22, "root",
                HostEntity.AuthType.PASSWORD, true, "g", null, null, true, null, null, 2L);
    }

    @Test
    void hostListRowsFilterInSqlForNonAdmin() {
        // v0.6.3：非 ADMIN 的可见性过滤下推 SQL（findByOwnerIdOrIdIn），
        // 不再 findAll() 整表读入内存过滤（避免加载不可见主机的凭据密文 LOB）
        when(hostRepo.listRowsByOwnerIdOrIdIn(3L, List.of(100L)))
                .thenReturn(List.of(row(100L, "h100")));
        assertEquals(List.of(100L), service.hostListRows(aclUser).stream()
                .map(org.webshell.domain.HostListRow::id).toList());
        org.mockito.Mockito.verify(hostRepo).listRowsByOwnerIdOrIdIn(3L, List.of(100L));
        org.mockito.Mockito.verify(hostRepo, org.mockito.Mockito.never()).listRowsAll();
    }

    @Test
    void hostListRowsWithoutAclUsesOwnerOnlyQuery() {
        // 无任何 ACL 授权时走单条件查询，避免空 IN 列表的方言差异
        when(aclRepo.findByUserId(4L)).thenReturn(List.of());
        when(hostRepo.listRowsByOwnerId(4L)).thenReturn(List.of());
        assertTrue(service.hostListRows(user(4L, "carol", UserEntity.Role.USER)).isEmpty());
        org.mockito.Mockito.verify(hostRepo).listRowsByOwnerId(4L);
        org.mockito.Mockito.verify(hostRepo, org.mockito.Mockito.never()).listRowsAll();
    }

    @Test
    void hostListRowsStillFullForAdmin() {
        when(hostRepo.listRowsAll()).thenReturn(List.of(row(100L, "h100")));
        assertEquals(1, service.hostListRows(admin).size());
    }

    // ---------- v0.6.5：批量鉴权（批量任务创建路径，固定 2 条 SQL） ----------

    private void stubFindAllById() {
        when(hostRepo.findAllById(any())).thenAnswer(i -> {
            Iterable<Long> ids = i.getArgument(0);
            java.util.List<HostEntity> out = new java.util.ArrayList<>();
            for (Long id : ids) {
                HostEntity h = db.get(id);
                if (h != null) out.add(h);
            }
            return out;
        });
    }

    @Test
    void getVisibleHostsKeepsOrderAndOwnerSkipsAcl() {
        db.put(200L, host(200L, 2L)); // alice 的另一台
        stubFindAllById();
        // 重复 id 去重、顺序与入参一致；非 ADMIN 无论多少台都只查一次 ACL（N+1 修复的要点）
        List<Long> got = service.getVisibleHosts(List.of(200L, 100L, 200L), owner)
                .stream().map(HostEntity::getId).toList();
        assertEquals(List.of(200L, 100L), got);
        org.mockito.Mockito.verify(aclRepo, org.mockito.Mockito.times(1)).findByUserId(2L);
    }

    @Test
    void getVisibleHostsAllowsAclAndRejectsUnauthorizedOrMissing() {
        db.put(300L, host(300L, 9L)); // 他人主机
        stubFindAllById();
        assertDoesNotThrow(() -> service.getVisibleHosts(List.of(100L), aclUser));
        // 含未授权主机：抛出的消息必须带上 id（整单拒绝的审计文案依赖它）
        SecurityException e = assertThrows(SecurityException.class,
                () -> service.getVisibleHosts(List.of(100L, 300L), aclUser));
        assertTrue(e.getMessage().contains("#300"), e.getMessage());
        // 不存在的主机：ADMIN 也拒绝
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> service.getVisibleHosts(List.of(999L), admin));
        assertTrue(missing.getMessage().contains("999"), missing.getMessage());
    }

    /** v0.6.8：invalidateHost 延迟到事务提交后——提交前失效存在窗口，窗口内并发
     *  borrow 按旧 DB 行建连回池，提交后最长 max-idle-sec 仍被复用旧地址/旧凭据。 */
    @Test
    void pooledConnectionsInvalidatedOnlyAfterCommit() {
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            update(owner, 100L);
            org.mockito.Mockito.verify(ssh, org.mockito.Mockito.never()).invalidateHost(100L);
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .getSynchronizations().forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
            org.mockito.Mockito.verify(ssh).invalidateHost(100L);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void pooledConnectionsInvalidatedWithoutTransaction() {
        // 测试/非事务直调路径：无活动事务时同步失效，行为不丢
        update(owner, 100L);
        org.mockito.Mockito.verify(ssh).invalidateHost(100L);
    }
}
