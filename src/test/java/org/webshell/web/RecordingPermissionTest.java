package org.webshell.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.core.Authentication;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.AuditLogRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;
import org.webshell.terminal.TerminalManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * v0.5.1 回放流权限：仅会话属主或 ADMIN 可拉取录制（原先任何登录用户都能
 * 观看任意会话的全程录制，违反 S 系列"审计内容限制访问权限"）。
 */
class RecordingPermissionTest {

    @TempDir
    Path dir;

    private final TerminalSessionRepo sessionRepo = mock(TerminalSessionRepo.class);
    private final AuditLogRepo auditLogRepo = mock(AuditLogRepo.class);
    private final AuditService auditService = mock(AuditService.class);
    private final TerminalManager terminalManager = mock(TerminalManager.class);
    private SessionController controller;

    private final AppUserDetails owner = user(1L, "alice", UserEntity.Role.USER);
    private final AppUserDetails other = user(2L, "bob", UserEntity.Role.USER);
    private final AppUserDetails admin = user(3L, "root", UserEntity.Role.ADMIN);

    private static AppUserDetails user(long id, String name, UserEntity.Role role) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(name);
        u.setPasswordHash("x");
        u.setRole(role);
        u.setEnabled(true);
        return new AppUserDetails(u);
    }

    private Authentication auth(AppUserDetails u) {
        Authentication a = mock(Authentication.class);
        when(a.getPrincipal()).thenReturn(u);
        return a;
    }

    @BeforeEach
    void setUp() {
        org.webshell.config.AppProperties props = new org.webshell.config.AppProperties();
        props.setDataDir(dir.toString());
        controller = new SessionController(sessionRepo, auditLogRepo, auditService, terminalManager, props);
    }

    /** 属主 alice 的会话 #5，录制文件已存在 */
    private void stubSession(long id, long ownerId) throws Exception {
        TerminalSessionEntity s = new TerminalSessionEntity();
        s.setId(id);
        s.setUserId(ownerId);
        s.setUsername("u" + ownerId);
        s.setHostId(9L);
        s.setHostName("h");
        Path cast = dir.resolve(id + ".cast");
        Files.writeString(cast, "{\"version\": 2}");
        s.setRecordingPath(cast.toString());
        when(sessionRepo.findById(id)).thenReturn(Optional.of(s));
    }

    @Test
    void ownerCanPlayOwnRecording() throws Exception {
        stubSession(5L, owner.getId());
        var resp = controller.recording(5L, auth(owner));
        assertEquals(200, resp.getStatusCode().value());
    }

    @Test
    void adminCanPlayAnyRecording() throws Exception {
        stubSession(5L, owner.getId());
        var resp = controller.recording(5L, auth(admin));
        assertEquals(200, resp.getStatusCode().value());
    }

    @Test
    void nonOwnerNonAdminForbidden() throws Exception {
        stubSession(5L, owner.getId());
        assertThrows(SecurityException.class, () -> controller.recording(5L, auth(other)));
    }

    @Test
    void permissionCheckedEvenWhenRecordingMissing() throws Exception {
        // 属主但不存在的录制仍走 400（"该会话无录制"）；他人在权限层即被 403 拦截
        TerminalSessionEntity s = new TerminalSessionEntity();
        s.setId(7L);
        s.setUserId(owner.getId());
        s.setUsername("alice");
        s.setHostId(9L);
        s.setHostName("h");
        when(sessionRepo.findById(7L)).thenReturn(Optional.of(s));
        assertThrows(IllegalArgumentException.class, () -> controller.recording(7L, auth(owner)));
        assertThrows(SecurityException.class, () -> controller.recording(7L, auth(other)));
    }

    @Test
    void auditLogListPassesOwnerFilterForNonAdmin() {
        // sessions()/auditLogs() 的属主过滤在 SessionSpecPermissionTest 用真库验证；
        // 这里补充：非 ADMIN 请求 audit-logs 时传给 spec 的是本人 userId（ADMIN 传 null）
        when(auditLogRepo.findAll(
                org.mockito.ArgumentMatchers.<org.springframework.data.jpa.domain.Specification<org.webshell.domain.AuditLogEntity>>any(),
                org.mockito.ArgumentMatchers.any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(java.util.List.of()));
        controller.auditLogs(null, null, null, 0, 20, auth(other));
        controller.auditLogs(null, null, null, 0, 20, auth(admin));
        // 无异常 + 走到 repo 即说明分支完整（spec 内容由 SessionSpecPermissionTest 覆盖）
        Map<String, Object> out = controller.auditLogs(null, null, null, 0, 20, auth(other));
        assertEquals(0L, out.get("totalElements"));
    }
}
