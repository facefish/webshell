package org.webshell.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.HostBulkService;
import org.webshell.service.HostService;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.5.1 主机列表 N+1 修复：属主名与 ACL 批量取回（findByIdIn / findByHostIdIn），
 * 不再逐台 findById / findByHostId；输出字段语义与原先一致。
 * v0.6.9：属主名改走用户投影（findByIdIn → UserListRow），不再加载用户敏感列。
 */
class HostControllerListTest {

    private final HostService hostService = mock(HostService.class);
    private final HostBulkService bulkService = mock(HostBulkService.class);
    private final UserRepo userRepo = mock(UserRepo.class);
    private HostController controller;

    private final AppUserDetails admin = user(1L, "root", UserEntity.Role.ADMIN);
    private final AppUserDetails user = user(2L, "alice", UserEntity.Role.USER);

    private static AppUserDetails user(long id, String name, UserEntity.Role role) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(name);
        u.setPasswordHash("x");
        u.setRole(role);
        u.setEnabled(true);
        return new AppUserDetails(u);
    }

    /** v0.6.9：属主名投影行（HostController 只读 id/username） */
    private static org.webshell.domain.UserListRow userRow(long id, String name) {
        return new org.webshell.domain.UserListRow() {
            @Override public Long getId() { return id; }
            @Override public String getUsername() { return name; }
            @Override public UserEntity.Role getRole() { return UserEntity.Role.USER; }
            @Override public boolean isEnabled() { return true; }
            @Override public boolean isTotpEnabled() { return false; }
            @Override public java.time.Instant getCreatedAt() { return java.time.Instant.EPOCH; }
        };
    }

    private static HostEntity host(long id, long ownerId, String name) {
        HostEntity h = new HostEntity();
        h.setId(id);
        h.setOwnerId(ownerId);
        h.setName(name);
        h.setHostname("192.0.2." + id);
        h.setPort(22);
        h.setSshUsername("root");
        h.setAuthType(HostEntity.AuthType.PASSWORD);
        return h;
    }

    /** v0.6.7：列表改走 HostListRow 投影（不再加载凭据 LOB），helper 同步转投影行 */
    private static org.webshell.domain.HostListRow row(HostEntity h) {
        return new org.webshell.domain.HostListRow(h.getId(), h.getName(), h.getHostname(), h.getPort(),
                h.getSshUsername(), h.getAuthType(), h.isAllowRecording(), h.getGroupName(), h.getRemark(),
                h.getHostKeyFingerprint(), h.getSecretCipher() != null && !h.getSecretCipher().isBlank(),
                h.getLastCheckStatus(), h.getLastCheckAt(), h.getOwnerId());
    }

    private Authentication auth(AppUserDetails u) {
        Authentication a = mock(Authentication.class);
        when(a.getPrincipal()).thenReturn(u);
        return a;
    }

    @BeforeEach
    void setUp() {
        controller = new HostController(hostService, bulkService, userRepo);
    }

    @Test
    void adminListResolvesOwnersAndAclsInBulk() {
        HostEntity a = host(101L, 2L, "web1");
        HostEntity b = host(102L, 2L, "web2");
        HostEntity c = host(103L, 9L, "db1"); // 属主已被删除 → "?"
        when(hostService.hostListRows(admin)).thenReturn(List.of(row(a), row(b), row(c)));
        when(userRepo.findByIdIn(anyCollection()))
                .thenReturn(List.of(userRow(2L, "alice")));
        when(hostService.aclUserIdsByHost(any()))
                .thenReturn(Map.of(101L, List.of(5L, 6L)));

        List<Map<String, Object>> out = controller.list(auth(admin));

        assertEquals(3, out.size());
        assertEquals("alice", out.get(0).get("owner"));
        assertEquals("alice", out.get(1).get("owner"));
        assertEquals("?", out.get(2).get("owner"), "属主用户已不存在时回退 ?");
        assertEquals(List.of(5L, 6L), out.get(0).get("aclUserIds"));
        assertEquals(List.of(), out.get(1).get("aclUserIds"));
        // N+1 修复：属主与 ACL 都走批量接口
        verify(userRepo).findByIdIn(anyCollection());
        verify(userRepo, never()).findById(any());
        verify(hostService, never()).aclUserIds(any());
    }

    @Test
    void userListSkipsAclAndHidesIt() {
        when(hostService.hostListRows(user)).thenReturn(List.of(row(host(201L, 2L, "web1"))));
        when(userRepo.findByIdIn(anyCollection())).thenReturn(List.of(userRow(2L, "alice")));

        List<Map<String, Object>> out = controller.list(auth(user));

        assertEquals(1, out.size());
        assertEquals("alice", out.get(0).get("owner"));
        assertEquals(List.of(), out.get(0).get("aclUserIds"), "非 ADMIN 不查询也不返回 ACL");
        verify(hostService, never()).aclUserIdsByHost(any());
    }
}
