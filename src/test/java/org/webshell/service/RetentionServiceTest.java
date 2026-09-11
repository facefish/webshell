package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.webshell.config.AppProperties;
import org.webshell.domain.SessionPurgeRow;
import org.webshell.repo.TerminalSessionRepo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * 保留清理：只删 CLOSED+超期会话（连同录制文件）；文件删不掉则保留行；
 * 两个开关独立（0 = 永久保留）；清理动作写审计摘要。
 * v0.6.8：投影 + 分批循环——文件删不动的行保留待重试，整批全失败时退出不死循环。
 */
class RetentionServiceTest {

    @TempDir
    Path dir;

    private final TerminalSessionRepo sessionRepo = mock(TerminalSessionRepo.class);
    private final AuditService auditService = mock(AuditService.class);
    private final AppProperties props = new AppProperties();
    private RetentionService service;

    @BeforeEach
    void setUp() {
        service = new RetentionService(props, sessionRepo, auditService);
    }

    private SessionPurgeRow row(long id, String recordingPath) {
        return new SessionPurgeRow(id, recordingPath);
    }

    @Test
    void purgesExpiredClosedSessionsWithRecordingFiles() throws Exception {
        props.getRetention().setSessionDays(90);
        Path cast = dir.resolve("1.cast");
        Files.writeString(cast, "{\"version\":2}");
        when(sessionRepo.findPurgeRows(eq("CLOSED"), any(), any()))
                .thenReturn(List.of(row(1, cast.toString())), List.of());

        service.purge();

        verify(sessionRepo).deleteAllByIdInBatch(List.of(1L));
        assertTrue(Files.notExists(cast), "录制文件应随会话行一起删除");
        verify(auditService).log(isNull(), eq("RETENTION_PURGED"), contains("会话 1 条"));
    }

    @Test
    void keepsRowWhenRecordingFileCannotBeDeleted() throws Exception {
        props.getRetention().setSessionDays(90);
        // 非空目录模拟删不掉的文件（deleteIfExists 抛 DirectoryNotEmptyException）
        Path undeletable = Files.createDirectory(dir.resolve("2.cast"));
        Files.writeString(undeletable.resolve("child"), "x");
        when(sessionRepo.findPurgeRows(eq("CLOSED"), any(), any()))
                .thenReturn(List.of(row(2, undeletable.toString())), List.of());

        service.purge();

        verify(sessionRepo, never()).deleteAllByIdInBatch(anyList());
        assertTrue(Files.exists(undeletable), "文件未被删除");
        // 无任何清理发生 → 不写审计摘要
        verify(auditService, never()).log(any(), any(), any());
    }

    /** v0.6.8：分批循环——第一批删完后继续取下一批，直到空批 */
    @Test
    void purgesAcrossMultipleBatches() throws Exception {
        props.getRetention().setSessionDays(90);
        Path a = dir.resolve("a.cast");
        Files.writeString(a, "{}");
        when(sessionRepo.findPurgeRows(eq("CLOSED"), any(), any()))
                .thenReturn(List.of(row(1, null)), List.of(row(2, a.toString())), List.of());

        service.purge();

        verify(sessionRepo).deleteAllByIdInBatch(List.of(1L));
        verify(sessionRepo).deleteAllByIdInBatch(List.of(2L));
        verify(auditService).log(isNull(), eq("RETENTION_PURGED"), contains("会话 2 条"));
    }

    /** v0.6.8：同批部分失败——可删行照删；随后一批全部失败（只剩失败行）时退出，不死循环 */
    @Test
    void mixedBatchDeletesWhatItCanThenStops() throws Exception {
        props.getRetention().setSessionDays(90);
        Path undeletable = Files.createDirectory(dir.resolve("b.cast"));
        Files.writeString(undeletable.resolve("child"), "x");
        when(sessionRepo.findPurgeRows(eq("CLOSED"), any(), any()))
                .thenReturn(List.of(row(1, null), row(2, undeletable.toString())),
                        List.of(row(2, undeletable.toString())));

        service.purge();

        verify(sessionRepo, times(1)).deleteAllByIdInBatch(List.of(1L));
        // 失败行保留，且第二批全失败后不再发起第三批
        verify(sessionRepo, times(2)).findPurgeRows(eq("CLOSED"), any(), any());
    }

    @Test
    void sessionRetentionDisabledWhenZero() {
        props.getRetention().setSessionDays(0);
        service.purge();
        verifyNoInteractions(sessionRepo);
        verify(auditService, never()).cleanup(any());
    }

    @Test
    void auditLogsPurgedOnlyWhenDaysPositive() {
        props.getRetention().setAuditLogDays(30);
        when(auditService.cleanup(any())).thenReturn(5);

        service.purge();

        verify(auditService).cleanup(any());
        verify(auditService).log(isNull(), eq("RETENTION_PURGED"), contains("审计日志 5 条"));
    }

    @Test
    void auditRetentionDisabledWhenZero() {
        service.purge();
        verify(auditService, never()).cleanup(any());
    }

    @Test
    void sessionsWithoutRecordingPurgedDirectly() {
        props.getRetention().setSessionDays(90);
        when(sessionRepo.findPurgeRows(eq("CLOSED"), any(), any()))
                .thenReturn(List.of(row(3, null)), List.of());

        service.purge();

        verify(sessionRepo).deleteAllByIdInBatch(List.of(3L));
    }
}
