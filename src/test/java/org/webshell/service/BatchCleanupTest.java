package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.config.AppProperties;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.HostEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.BatchTaskResultRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.SshConnectionService;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.5.1 批量任务清理去 N+1：过期 FINISHED/PARTIAL 任务的结果与任务行
 * 各一条批删语句完成（原先逐任务读出结果再删）；遗留 RUNNING 仍修正为 PARTIAL。
 * v0.6.5：过期任务改 id 投影查询（findIdsByStatusAndCreatedAtBefore），不再整实体加载。
 */
class BatchCleanupTest {

    private final BatchTaskRepo taskRepo = mock(BatchTaskRepo.class);
    private final BatchTaskResultRepo resultRepo = mock(BatchTaskResultRepo.class);
    private final HostService hostService = mock(HostService.class);
    private final SshConnectionService sshService = mock(SshConnectionService.class);
    private final AuditService audit = mock(AuditService.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private BatchService service;

    @BeforeEach
    void setUp() {
        service = new BatchService(taskRepo, resultRepo, hostService, sshService,
                audit, new AppProperties(), tx, mock(WebhookService.class));
        // 让 executeWithoutResult 直接执行回调（无真实事务）
        Mockito.doAnswer(inv -> {
            inv.getArgument(0, java.util.function.Consumer.class).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
    }

    private BatchTaskEntity task(long id, BatchTaskEntity.Status status, Instant createdAt) {
        BatchTaskEntity t = new BatchTaskEntity();
        t.setId(id);
        t.setUserId(1L);
        t.setUsername("alice");
        t.setStatus(status);
        t.setCreatedAt(createdAt);
        return t;
    }

    @Test
    void expiredTasksDeletedInBulk() {
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.FINISHED), any()))
                .thenReturn(List.of(11L));
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.PARTIAL), any()))
                .thenReturn(List.of(12L));
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.RUNNING), any()))
                .thenReturn(List.of());

        service.cleanup();

        verify(resultRepo).deleteByTaskIdIn(List.of(11L, 12L));
        verify(taskRepo).deleteAllByIdInBatch(List.of(11L, 12L));
        // 旧的逐任务路径不应再被触达
        verify(resultRepo, never()).findByTaskIdOrderByIdAsc(any());
        verify(resultRepo, never()).deleteAll(anyList());
        verify(taskRepo, never()).delete(any(BatchTaskEntity.class));
    }

    /** v0.6.8：遗留 RUNNING 改 id 投影 + 批量 UPDATE（不再整实体加载 LOB 后逐条 save） */
    @Test
    void staleRunningStillMarkedPartial() {
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.RUNNING), any()))
                .thenReturn(List.of(21L));

        service.cleanup();

        verify(taskRepo).markByIds(Mockito.eq(List.of(21L)),
                Mockito.eq(BatchTaskEntity.Status.PARTIAL), any(Instant.class));
        verify(taskRepo, Mockito.never()).save(any(BatchTaskEntity.class));
    }

    /** v0.5.3：遗留任务的结果行一并批修正为 FAILED，不再以假"执行中"展示 */
    @Test
    void staleRunningResultsFailedInBulk() {
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.RUNNING), any()))
                .thenReturn(List.of(31L));

        service.cleanup();

        verify(resultRepo).failPendingByTaskIds(List.of(31L), "服务重启中断");
    }

    /** v0.6.2：REJECTED 任务同样纳入过期清理（原先永不回收，被拒记录无限膨胀） */
    @Test
    void rejectedTasksPurgedToo() {
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.REJECTED), any()))
                .thenReturn(List.of(41L));
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.FINISHED), any()))
                .thenReturn(List.of());
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.PARTIAL), any()))
                .thenReturn(List.of());
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(Mockito.eq(BatchTaskEntity.Status.RUNNING), any()))
                .thenReturn(List.of());

        service.cleanup();

        verify(resultRepo).deleteByTaskIdIn(List.of(41L)); // 无结果行也是安全的批量删除
        verify(taskRepo).deleteAllByIdInBatch(List.of(41L));
    }

    @Test
    void nothingExpiredNoDeletes() {
        when(taskRepo.findIdsByStatusAndCreatedAtBefore(any(), any())).thenReturn(List.of());

        service.cleanup();

        verify(resultRepo, never()).deleteByTaskIdIn(any());
        verify(taskRepo, never()).deleteAllByIdInBatch(anyList());
    }
}
