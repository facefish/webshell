package org.webshell.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.repo.UserRepo;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.5.1 启动修正：非优雅停止遗留的 ACTIVE/PARKED 会话统一标记
 * CLOSED（SERVER_RESTART）——否则审计页永远显示"进行中"，保留清理也永不回收这些行。
 */
class StartupInitializerTest {

    @TempDir
    Path dir;

    private final AppProperties props = new AppProperties();
    private final UserRepo userRepo = mock(UserRepo.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final BatchTaskRepo batchTaskRepo = mock(BatchTaskRepo.class);
    private final org.webshell.repo.BatchTaskResultRepo batchTaskResultRepo =
            mock(org.webshell.repo.BatchTaskResultRepo.class);
    private final TerminalSessionRepo sessionRepo = mock(TerminalSessionRepo.class);
    private final CredentialCipher cipher = mock(CredentialCipher.class);
    private final org.springframework.jdbc.core.JdbcTemplate jdbc =
            mock(org.springframework.jdbc.core.JdbcTemplate.class);
    private StartupInitializer initializer;

    @BeforeEach
    void setUp() {
        props.setDataDir(dir.toString());
        when(userRepo.count()).thenReturn(1L); // 已有管理员，跳过创建
        when(batchTaskRepo.findIdsByStatusAndCreatedAtBefore(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of());
        initializer = new StartupInitializer(props, userRepo, encoder, batchTaskRepo,
                batchTaskResultRepo, sessionRepo, cipher, jdbc);
    }

    private TerminalSessionEntity session(long id, String state) {
        TerminalSessionEntity e = new TerminalSessionEntity();
        e.setId(id);
        e.setUserId(1L);
        e.setUsername("alice");
        e.setHostId(9L);
        e.setHostName("h");
        e.setState(state);
        return e;
    }

    @Test
    void marksOrphanActiveAndParkedSessionsClosed() throws Exception {
        TerminalSessionEntity active = session(1L, "ACTIVE");
        TerminalSessionEntity parked = session(2L, "PARKED");
        parked.setParkedUntil(Instant.now().plusSeconds(300));
        when(sessionRepo.findByStateIn(List.of("ACTIVE", "PARKED")))
                .thenReturn(List.of(active, parked));

        initializer.run();

        verify(sessionRepo).saveAll(List.of(active, parked));
        assertEquals("CLOSED", active.getState());
        assertEquals("SERVER_RESTART", active.getEndReason());
        assertEquals("CLOSED", parked.getState());
        assertEquals("SERVER_RESTART", parked.getEndReason());
        assertNull(parked.getParkedUntil());
        assertEquals(active.getEndedAt(), parked.getEndedAt(), "同批修正使用同一结束时间");
    }

    @Test
    void noOrphansNoSave() throws Exception {
        when(sessionRepo.findByStateIn(List.of("ACTIVE", "PARKED"))).thenReturn(List.of());
        initializer.run();
        verify(sessionRepo, never()).saveAll(anyList());
    }

    /** v0.6.2：遗留 RUNNING 任务的结果行一并批修正，不再等到次日 03:30 的清理任务。
     *  v0.6.8：任务行改 id 投影 + 批量 UPDATE（不再加载整实体含 LOB）。 */
    @Test
    void staleRunningTaskResultsFailedAtBoot() throws Exception {
        when(batchTaskRepo.findIdsByStatusAndCreatedAtBefore(
                org.mockito.ArgumentMatchers.eq(BatchTaskEntity.Status.RUNNING), org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of(5L));
        when(sessionRepo.findByStateIn(List.of("ACTIVE", "PARKED"))).thenReturn(List.of());

        initializer.run();

        verify(batchTaskRepo).markByIds(org.mockito.ArgumentMatchers.eq(List.of(5L)),
                org.mockito.ArgumentMatchers.eq(BatchTaskEntity.Status.PARTIAL),
                org.mockito.ArgumentMatchers.any(Instant.class));
        verify(batchTaskResultRepo).failPendingByTaskIds(List.of(5L), "服务重启中断");
    }

    // ---------- v0.8（F12）：H2 原生枚举列扩容（存量库新增 CANCELLED 取值的前提） ----------

    @Test
    void widensBothBatchStatusEnumColumns() {
        initializer.widenBatchStatusEnums();

        verify(jdbc).execute(org.mockito.ArgumentMatchers.contains("batch_tasks"));
        verify(jdbc).execute(org.mockito.ArgumentMatchers.contains("batch_task_results"));
    }

    /** PG 部署的 status 列是 varchar（该 ALTER 语法非法）——失败仅 debug 跳过，不阻断启动 */
    @Test
    void nonH2FailureSwallowed() {
        org.mockito.Mockito.doThrow(new RuntimeException("Syntax error in SQL statement"))
                .when(jdbc).execute(org.mockito.ArgumentMatchers.anyString());

        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> initializer.widenBatchStatusEnums());
    }
}
