package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.config.AppProperties;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.BatchTaskResultEntity;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.BatchTaskResultRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.ExecResult;
import org.webshell.ssh.SshConnectionService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.8（F12）取消链路：
 * 1) cancel 端点语义——RUNNING 可取消（内存标志 + markCancelRequested 落库 + 审计），
 *    已结束 400 / 非属主非 ADMIN 403；
 * 2) worker 短路——取消后 runTask 全部结果行判 CANCELLED、exec 零调用、
 *    收尾聚合 CANCELLED、内存标志清除；
 * 3) finalize 聚合——CANCELLED 行单独计数（不入 failed）、存在即整任务 CANCELLED，
 *    Webhook 事件携带 cancelledCount。
 */
class BatchServiceCancelTest {

    private final BatchTaskRepo taskRepo = mock(BatchTaskRepo.class);
    private final BatchTaskResultRepo resultRepo = mock(BatchTaskResultRepo.class);
    private final HostService hostService = mock(HostService.class);
    private final SshConnectionService sshService = mock(SshConnectionService.class);
    private final AuditService audit = mock(AuditService.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final WebhookService webhook = mock(WebhookService.class);
    private BatchService service;

    private final AppUserDetails owner = user(1L, "alice");
    private final AppUserDetails other = user(2L, "bob");

    /** 每主机最新落库状态（updateResult 对同一行先 RUNNING 后终态，取最后一次 save） */
    private final Map<Long, BatchTaskResultEntity.Status> latestByHost = new ConcurrentHashMap<>();

    private static AppUserDetails user(long id, String name) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(name);
        u.setPasswordHash("x");
        u.setRole(UserEntity.Role.USER);
        u.setEnabled(true);
        return new AppUserDetails(u);
    }

    private BatchTaskEntity task(BatchTaskEntity.Status status) {
        BatchTaskEntity t = new BatchTaskEntity();
        t.setId(10L);
        t.setUserId(1L);
        t.setUsername("alice");
        t.setStatus(status);
        t.setTotalHosts(3);
        t.setCreatedAt(Instant.parse("2026-09-11T01:00:00Z"));
        return t;
    }

    private HostEntity host(long id) {
        HostEntity h = new HostEntity();
        h.setId(id);
        h.setName("h" + id);
        h.setHostname("h" + id);
        h.setPort(22);
        return h;
    }

    @BeforeEach
    void setUp() {
        service = new BatchService(taskRepo, resultRepo, hostService, sshService,
                audit, new AppProperties(), tx, webhook);
        Mockito.doAnswer(inv -> {
            inv.getArgument(0, java.util.function.Consumer.class).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        when(taskRepo.findById(10L)).thenAnswer(inv ->
                Optional.of(task(BatchTaskEntity.Status.RUNNING)));
        when(taskRepo.save(any(BatchTaskEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(resultRepo.save(any())).thenAnswer(inv -> {
            BatchTaskResultEntity r = inv.getArgument(0);
            latestByHost.put(r.getHostId(), r.getStatus());
            return r;
        });
        when(resultRepo.findByTaskIdAndHostIdIn(anyLong(), anyList())).thenAnswer(inv -> {
            Long taskId = inv.getArgument(0);
            List<Long> hostIds = inv.getArgument(1);
            List<BatchTaskResultEntity> out = new ArrayList<>();
            for (Long hid : hostIds) {
                BatchTaskResultEntity r = new BatchTaskResultEntity();
                r.setTaskId(taskId);
                r.setHostId(hid);
                r.setHostName("h" + hid);
                r.setHostEndpoint("h" + hid + ":22");
                r.setStatus(BatchTaskResultEntity.Status.PENDING);
                out.add(r);
            }
            return out;
        });
        when(resultRepo.findStatusesByTaskId(anyLong()))
                .thenAnswer(inv -> new ArrayList<>(latestByHost.values()));
    }

    // ---------- cancel 端点语义 ----------

    @Test
    void cancelRunningTaskMarksFlagAndAudits() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(BatchTaskEntity.Status.RUNNING)));

        BatchTaskEntity t = service.cancel(10L, owner);

        verify(taskRepo).markCancelRequested(10L);
        verify(audit).log(any(), Mockito.eq("BATCH_CANCELLED"), Mockito.contains("#10"));
        assertEquals(BatchTaskEntity.Status.RUNNING, t.getStatus(), "收尾前状态保持 RUNNING");
    }

    @Test
    void cancelRejectedForFinishedTask() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(BatchTaskEntity.Status.FINISHED)));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.cancel(10L, owner));
        assertTrue(e.getMessage().contains("已结束"));
        verify(taskRepo, never()).markCancelRequested(anyLong());
    }

    @Test
    void cancelRejectedForRejectedTask() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(BatchTaskEntity.Status.REJECTED)));
        assertThrows(IllegalArgumentException.class, () -> service.cancel(10L, owner));
    }

    @Test
    void cancelRejectedForForeignTask() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(BatchTaskEntity.Status.RUNNING)));
        assertThrows(SecurityException.class, () -> service.cancel(10L, other));
        verify(taskRepo, never()).markCancelRequested(anyLong());
    }

    // ---------- worker 短路与收尾聚合（端到端驱动 runTask） ----------

    @Test
    void cancelledTaskSkipsAllHostsAndFinalizesCancelled() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(BatchTaskEntity.Status.RUNNING)));
        service.cancel(10L, owner); // 取消先于 worker 启动（检查点 A 全量短路）

        service.runTask(10L, List.of(host(1), host(2), host(3)), "uptime", 30, owner);

        verify(sshService, never()).exec(any(), any(), any(), Mockito.anyInt(),
                Mockito.anyLong(), any(), any());
        assertEquals(3, latestByHost.size());
        latestByHost.values().forEach(s -> assertEquals(BatchTaskResultEntity.Status.CANCELLED, s));
        verify(taskRepo).save(argThat(t -> t.getStatus() == BatchTaskEntity.Status.CANCELLED
                && t.getCancelledCount() == 3
                && t.getFailedCount() == 0));
        verify(webhook).notifyBatchFinished(argThat(e -> e != null
                && "CANCELLED".equals(e.status())
                && e.cancelledCount() == 3
                && e.totalHosts() == 3));
    }

    /** 取消行单独计数、不入 failed；存在任一取消行即整任务 CANCELLED（用户意图优先） */
    @Test
    void finalizeAggregatesCancelledSeparately() {
        when(resultRepo.findStatusesByTaskId(10L)).thenReturn(java.util.List.of(
                BatchTaskResultEntity.Status.SUCCESS,
                BatchTaskResultEntity.Status.CANCELLED,
                BatchTaskResultEntity.Status.FAILED));
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(BatchTaskEntity.Status.RUNNING)));

        service.finalizeTask(10L, owner);

        verify(taskRepo).save(argThat(t -> t.getStatus() == BatchTaskEntity.Status.CANCELLED
                && t.getSuccessCount() == 1
                && t.getFailedCount() == 1
                && t.getCancelledCount() == 1));
        verify(webhook).notifyBatchFinished(argThat(e -> e != null
                && "CANCELLED".equals(e.status())
                && e.successCount() == 1 && e.failedCount() == 1
                && e.timeoutCount() == 0 && e.cancelledCount() == 1));
    }

    /** 无取消行时收尾规则不变（回归保护；FINISHED/PARTIAL 语义沿用 v0.6 前） */
    @Test
    void finalizeWithoutCancelledRowsStillFinished() {
        when(resultRepo.findStatusesByTaskId(10L)).thenReturn(java.util.List.of(
                BatchTaskResultEntity.Status.SUCCESS, BatchTaskResultEntity.Status.SUCCESS));
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(BatchTaskEntity.Status.RUNNING)));

        service.finalizeTask(10L, owner);

        verify(taskRepo).save(argThat(t -> t.getStatus() == BatchTaskEntity.Status.FINISHED
                && t.getCancelledCount() == 0));
    }

    // ---------- ExecResult 兼容构造 ----------

    @Test
    void legacyExecResultConstructorDefaultsNotCancelled() {
        ExecResult r = new ExecResult(0, "out", "", false, 5, false, null);
        assertFalse(r.cancelled());
        assertTrue(r.ok());
    }
}
