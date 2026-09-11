package org.webshell.terminal;

import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.SessionChannel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;
import org.webshell.domain.UserEntity;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;
import org.webshell.service.HostService;
import org.webshell.ssh.SshConnectionService;
import org.webshell.ssh.TerminalSshHandle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * v0.6.6：closeParked 竞态修复——终结权以原子 remove 判定。
 * 原先 get→remove 两步分离且忽略 remove 返回值：与 tryResume 并发时，closeParked 在
 * get 拿到会话后、remove 前被恢复请求抢先移除并 attach 进 active，随后仍无条件 finalize，
 * 会误杀刚恢复、正在使用的终端（SSH 通道被关、审计行误标 CLOSED）。
 */
class TerminalManagerTest {

    private TerminalManager manager;
    private final TerminalSessionRepo sessionRepo = mock(TerminalSessionRepo.class);

    @BeforeEach
    void setUp() {
        manager = new TerminalManager(new AppProperties(), mock(HostService.class), sessionRepo,
                mock(AuditService.class), mock(SshConnectionService.class));
        // finishEntity 空转即可（不关心审计行落库细节）
        when(sessionRepo.findById(any())).thenReturn(java.util.Optional.empty());
    }

    private static AppUserDetails user(long id, boolean admin) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername("u" + id);
        u.setPasswordHash("x");
        u.setRole(admin ? UserEntity.Role.ADMIN : UserEntity.Role.USER);
        u.setEnabled(true);
        return new AppUserDetails(u);
    }

    /** 构造一个处于暂留表的会话（handle 的 shell mock 保持 open，使 isClosed() 反映 closed 标志） */
    private TerminalSession parkedSession(long sessionId, long userId) {
        SessionChannel ch = mock(SessionChannel.class);
        when(ch.isOpen()).thenReturn(true);
        TerminalSshHandle handle = new TerminalSshHandle(mock(SSHClient.class), ch, ch, "SHA256:test");
        TerminalSession s = new TerminalSession(null, handle, null, sessionId, userId, "host (10.0.0.1)");
        manager.parkedForTest().put(sessionId, s);
        return s;
    }

    @Test
    void ownerCanCloseOwnParkedSession() {
        TerminalSession s = parkedSession(9, 7);
        assertTrue(manager.closeParked(9, user(7, false)));
        assertTrue(s.isClosed(), "属主关闭应真正终结会话");
        assertFalse(manager.parkedForTest().containsKey(9L));
    }

    @Test
    void adminCanCloseOthersParkedSession() {
        TerminalSession s = parkedSession(9, 7);
        assertTrue(manager.closeParked(9, user(1, true)));
        assertTrue(s.isClosed());
    }

    @Test
    void nonOwnerRejectedWithoutTouchingSession() {
        TerminalSession s = parkedSession(9, 7);
        assertThrows(IllegalArgumentException.class, () -> manager.closeParked(9, user(8, false)));
        assertFalse(s.isClosed(), "越权请求不得触碰会话");
        assertTrue(manager.parkedForTest().containsKey(9L), "越权请求后仍在暂留表");
    }

    /** 核心回归：get 之后、remove 之前被恢复（或清扫）并发抢占 → 不得再终结该会话 */
    @Test
    void finalizeSkippedWhenConcurrentlyTakenOver() {
        TerminalSession s = parkedSession(9, 7);
        manager.parkedForTest().remove(9L); // 模拟 tryResume 抢先 remove 成功并 attach 进 active
        assertFalse(manager.finalizeIfStillParked(9L, s, "CLIENT_CLOSED"),
                "remove 落空（所有权已被并发方拿走）必须返回 false");
        assertFalse(s.isClosed(), "刚恢复进 active 的会话不得被误杀");
    }

    @Test
    void closeParkedReturnsFalseWhenAlreadyResumed() {
        TerminalSession s = parkedSession(9, 7);
        manager.parkedForTest().remove(9L);
        assertFalse(manager.closeParked(9, user(7, false)));
        assertFalse(s.isClosed());
    }

    /** 构造一个处于在线表的会话（mock WS + mock shell 保持 open） */
    private TerminalSession activeSession(String wsId, long sessionId, long userId) {
        SessionChannel ch = mock(SessionChannel.class);
        when(ch.isOpen()).thenReturn(true);
        TerminalSshHandle handle = new TerminalSshHandle(mock(SSHClient.class), ch, ch, "SHA256:test");
        TerminalSession s = new TerminalSession(mock(org.springframework.web.socket.WebSocketSession.class),
                handle, null, sessionId, userId, "host (10.0.0.1)");
        manager.activeForTest().put(wsId, s);
        return s;
    }

    /** v0.6.9：terminateUserSessions（停用/降权/改密路径）终结该用户全部在线与暂留会话，
     *  其他用户的会话不受影响（不复原先"被停用账号的终端可无限存活"的缺口）。 */
    @Test
    void terminateUserSessionsClosesActiveAndParkedOnlyForTargetUser() {
        TerminalSession activeMine = activeSession("ws-1", 21, 7);
        TerminalSession activeOther = activeSession("ws-2", 22, 8);
        TerminalSession parkedMine = parkedSession(11, 7);
        TerminalSession parkedOther = parkedSession(12, 8);

        int n = manager.terminateUserSessions(7L, "ACCOUNT_DISABLED");

        assertEquals(2, n);
        assertTrue(activeMine.isClosed(), "目标用户的在线会话被终结");
        assertTrue(parkedMine.isClosed(), "目标用户的暂留会话被终结");
        assertFalse(manager.activeForTest().containsKey("ws-1"));
        assertFalse(manager.parkedForTest().containsKey(11L));
        assertFalse(activeOther.isClosed(), "其他用户的会话不受影响");
        assertFalse(parkedOther.isClosed());
        assertTrue(manager.activeForTest().containsKey("ws-2"));
        assertTrue(manager.parkedForTest().containsKey(12L));
    }

    @Test
    void terminateUserSessionsWithNoSessionsReturnsZero() {
        assertEquals(0, manager.terminateUserSessions(99L, "ACCOUNT_DISABLED"));
    }

    /** v0.6.9：WS 会话经 ConcurrentWebSocketSessionDecorator 包装（发送时限/缓冲上限来自配置）；
     *  ws-send-timeout-ms=0 时回退直发（关闭保护）。 */
    @Test
    void wrapsSessionWithSendGuardDecorator() {
        AppProperties props = new AppProperties();
        TerminalManager m = new TerminalManager(props, mock(HostService.class), sessionRepo,
                mock(AuditService.class), mock(SshConnectionService.class));
        org.springframework.web.socket.WebSocketSession ws =
                mock(org.springframework.web.socket.WebSocketSession.class);
        assertTrue(m.decorate(ws)
                instanceof org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator);
        props.getTerminal().setWsSendTimeoutMs(0);
        assertSame(ws, m.decorate(ws), "0 = 关闭装饰保护，原样返回");
    }
}
