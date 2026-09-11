package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.config.AppProperties;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.BatchTaskResultEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.BatchTaskResultRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.SshConnectionService;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.7：收尾路径两件事——
 * 1) finalizeTask 提交后把收尾事务内取到的字段交给 WebhookService（事件构造正确性）；
 * 2) 收尾抛异常时 safeFallbackFinalize 兜底：任务标 PARTIAL、遗留 PENDING/RUNNING
 *    结果行批 FAILED（此前任务会停留 RUNNING 最长 24h 等每日清理）。
 */
class BatchFinalizeTest {

    private final BatchTaskRepo taskRepo = mock(BatchTaskRepo.class);
    private final BatchTaskResultRepo resultRepo = mock(BatchTaskResultRepo.class);
    private final HostService hostService = mock(HostService.class);
    private final SshConnectionService sshService = mock(SshConnectionService.class);
    private final AuditService audit = mock(AuditService.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final WebhookService webhook = mock(WebhookService.class);
    private BatchService service;

    private final AppUserDetails owner = new AppUserDetails(userEntity());

    private static UserEntity userEntity() {
        UserEntity u = new UserEntity();
        u.setId(1L);
        u.setUsername("alice");
        u.setPasswordHash("x");
        u.setRole(UserEntity.Role.USER);
        u.setEnabled(true);
        return u;
    }

    private BatchTaskEntity task() {
        BatchTaskEntity t = new BatchTaskEntity();
        t.setId(10L);
        t.setUserId(1L);
        t.setUsername("alice");
        t.setStatus(BatchTaskEntity.Status.RUNNING);
        t.setTotalHosts(3);
        t.setCreatedAt(Instant.parse("2026-09-11T01:00:00Z"));
        return t;
    }

    @BeforeEach
    void setUp() {
        service = new BatchService(taskRepo, resultRepo, hostService, sshService,
                audit, new AppProperties(), tx, webhook);
        // 让事务模板直接执行回调（无真实事务）
        Mockito.doAnswer(inv -> {
            inv.getArgument(0, java.util.function.Consumer.class).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
    }

    @Test
    void finalizeHandsEventToWebhookAfterCommit() {
        when(resultRepo.findStatusesByTaskId(10L)).thenReturn(List.of(
                BatchTaskResultEntity.Status.SUCCESS,
                BatchTaskResultEntity.Status.SUCCESS,
                BatchTaskResultEntity.Status.FAILED));
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task()));

        service.finalizeTask(10L, owner);

        // 2 成功 / 1 失败 → PARTIAL；事件字段来自收尾事务内加载的任务行
        verify(webhook).notifyBatchFinished(argThat(e -> e != null
                && e.taskId() == 10L
                && "PARTIAL".equals(e.status())
                && "alice".equals(e.username())
                && e.totalHosts() == 3
                && e.successCount() == 2
                && e.failedCount() == 1
                && e.finishedAt() != null));
    }

    @Test
    void taskRowMissingSendsNothing() {
        when(resultRepo.findStatusesByTaskId(10L)).thenReturn(List.of());
        when(taskRepo.findById(10L)).thenReturn(Optional.empty()); // 并发清理已删任务行

        service.finalizeTask(10L, owner);

        verify(webhook, never()).notifyBatchFinished(any());
    }

    @Test
    void fallbackMarksTaskPartialAndFailsPendingResults() {
        service.safeFallbackFinalize(10L);

        verify(taskRepo).markByIds(org.mockito.ArgumentMatchers.eq(List.of(10L)),
                org.mockito.ArgumentMatchers.eq(BatchTaskEntity.Status.PARTIAL), any(Instant.class));
        verify(resultRepo).failPendingByTaskIds(List.of(10L), "任务收尾失败（服务端兜底修正）");
    }

    /** 兜底自身失败（DB 不可用的极端情形）不向调用方抛出，留给每日清理作最后防线 */
    @Test
    void fallbackSwallowsItsOwnFailure() {
        Mockito.doThrow(new RuntimeException("db down"))
                .when(tx).executeWithoutResult(any());

        assertDoesNotThrow(() -> service.safeFallbackFinalize(10L));
        verify(taskRepo, never()).markByIds(anyList(), any(), any());
    }

    /** finalizeTask 自身抛错（DB 抖动）时异常上抛给 runTask 的 catch（由兜底接住，
     *  上两用例分别覆盖兜底动作与兜底自身失败），且不发送 Webhook 事件 */
    @Test
    void finalizeExceptionPropagatesWithoutWebhook() {
        when(resultRepo.findStatusesByTaskId(10L)).thenThrow(new IllegalStateException("db jitter"));

        try {
            service.finalizeTask(10L, owner);
            org.junit.jupiter.api.Assertions.fail("finalizeTask 应把事务异常上抛给 runTask 的 catch");
        } catch (IllegalStateException expected) {
            assertEquals("db jitter", expected.getMessage());
        }
        verify(webhook, never()).notifyBatchFinished(any());
    }
}
