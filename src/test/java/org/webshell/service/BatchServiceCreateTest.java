package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.config.AppProperties;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.BatchTaskResultRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.ExecResult;
import org.webshell.ssh.SshConnectionService;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.6.2 创建/重跑路径回归：
 * 1) 每用户运行中任务上限改为"先原子占位、超限回退"——被拒后计数器必须归零，
 *    否则一次被拒就永久占用一个并发名额；
 * 2) rerun 不再对已渲染的 commandText 二次渲染——变量值本身含 {{xxx}} 时，
 *    原先重跑命令会被再次展开（值恰为既有变量名时命令被改写，否则报"占位符未填写"）。
 */
class BatchServiceCreateTest {

    private final BatchTaskRepo taskRepo = mock(BatchTaskRepo.class);
    private final BatchTaskResultRepo resultRepo = mock(BatchTaskResultRepo.class);
    private final HostService hostService = mock(HostService.class);
    private final SshConnectionService sshService = mock(SshConnectionService.class);
    private final AuditService audit = mock(AuditService.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final AppProperties props = new AppProperties();
    private BatchService service;

    private final AppUserDetails owner = user(1L, "alice");

    private static AppUserDetails user(long id, String name) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(name);
        u.setPasswordHash("x");
        u.setRole(UserEntity.Role.USER);
        u.setEnabled(true);
        return new AppUserDetails(u);
    }

    @BeforeEach
    void setUp() {
        service = new BatchService(taskRepo, resultRepo, hostService, sshService, audit, props, tx, org.mockito.Mockito.mock(org.webshell.service.WebhookService.class));
        when(tx.execute(any())).thenAnswer(inv ->
                inv.getArgument(0, TransactionCallback.class).doInTransaction(null));
        org.mockito.Mockito.doAnswer(inv -> {
            inv.getArgument(0, java.util.function.Consumer.class).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        when(taskRepo.save(any(BatchTaskEntity.class))).thenAnswer(inv -> {
            BatchTaskEntity t = inv.getArgument(0);
            if (t.getId() == null) t.setId(99L);
            return t;
        });
        when(resultRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(resultRepo.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        // v0.6.5：创建路径改走批量鉴权 getVisibleHosts（单台 getVisibleHost 保留给 SFTP/终端等）
        when(hostService.getVisibleHosts(any(), any())).thenAnswer(inv ->
                java.util.List.of(host()));
        when(hostService.getVisibleHost(anyLong(), any())).thenReturn(host());
        // v0.8：批量路径改调 7 参 exec（末参取消源）；stub 必须匹配新签名，否则默认 null → NPE
        when(sshService.exec(any(), any(), anyString(), anyInt(), anyLong(), any(), any()))
                .thenReturn(new ExecResult(0, "", "", false, 1, false, null));
    }

    private HostEntity host() {
        HostEntity h = new HostEntity();
        h.setId(2L);
        h.setName("h");
        h.setHostname("h");
        h.setPort(22);
        return h;
    }

    @Test
    void perUserLimitRollsBackCounterAfterReject() {
        props.getBatch().setPerUserRunning(0);
        assertThrows(IllegalArgumentException.class, () -> service.create(owner, "ip",
                new BatchService.CreateInput("uptime", Map.of(), java.util.List.of(2L), 30)));

        // 被拒不留占位：上限放宽到 1 后同一用户能再次提交（若未回退，此处仍会被拒）
        props.getBatch().setPerUserRunning(1);
        BatchTaskEntity t = service.create(owner, "ip",
                new BatchService.CreateInput("uptime", Map.of(), java.util.List.of(2L), 30));
        assertEquals(BatchTaskEntity.Status.RUNNING, t.getStatus());
    }

    /** v0.6.5：批量鉴权抛出含 id 的异常 → 整单拒绝（REJECTED 落库、不执行任何命令） */
    @Test
    void unauthorizedHostRejectsWholeTask() {
        when(hostService.getVisibleHosts(any(), any()))
                .thenThrow(new SecurityException("包含未授权主机 #9"));
        BatchTaskEntity t = service.create(owner, "ip",
                new BatchService.CreateInput("uptime", Map.of(), java.util.List.of(2L, 9L), 30));
        assertEquals(BatchTaskEntity.Status.REJECTED, t.getStatus());
        assertEquals(0, t.getTotalHosts());
        verify(sshService, never()).exec(any(), any(), anyString(), anyInt(), anyLong(), any(), any());
        verify(audit).log(any(), org.mockito.ArgumentMatchers.eq("BATCH_REJECTED"), anyString());
    }

    @Test
    void rerunKeepsRenderedCommandVerbatim() {
        // 原任务：模板 echo {{name}} 以 name={{other}}, other=X 渲染 → 落库 "echo {{other}}"
        BatchTaskEntity old = new BatchTaskEntity();
        old.setId(10L);
        old.setUserId(owner.getId());
        old.setUsername(owner.getUsername());
        old.setCommandText("echo {{other}}");
        old.setVariablesJson("{\"name\":\"{{other}}\",\"other\":\"X\"}");
        old.setTimeoutSec(30);
        old.setStatus(BatchTaskEntity.Status.FINISHED);
        when(taskRepo.findById(10L)).thenReturn(Optional.of(old));
        when(resultRepo.findHostIdsByTaskId(10L)).thenReturn(java.util.List.of(2L));

        Map<String, String> vars = new HashMap<>();
        vars.put("name", "{{other}}");
        vars.put("other", "X");
        // 对照：旧实现按模板+变量重渲染会得到 "echo X"（命令被二次展开改写）
        assertEquals("echo X", org.webshell.service.PlaceholderUtil.render("echo {{other}}", vars));

        BatchTaskEntity rerun = service.rerun(10L, owner, "ip");
        assertEquals("echo {{other}}", rerun.getCommandText(), "rerun 必须原样复用已渲染文本");
    }

    // ---------- v0.6.7：命令文本长度上限（渲染后文本校验，0 = 不限制） ----------

    /** v0.6.8：非空校验前移到渲染之前——原先 renderCommand 先跑，null 直接 NPE→500 */
    @Test
    void nullCommandTextRejectedAsBadRequest() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.create(owner, "ip",
                new BatchService.CreateInput(null, Map.of(), java.util.List.of(2L), 30)));
        assertEquals("命令内容不能为空", e.getMessage());
        verify(taskRepo, never()).save(any(BatchTaskEntity.class));
    }

    @Test
    void commandOverLimitRejectedBeforeSaving() {
        props.getBatch().setMaxCommandChars(10);
        assertThrows(IllegalArgumentException.class, () -> service.create(owner, "ip",
                new BatchService.CreateInput("a".repeat(11), Map.of(), java.util.List.of(2L), 30)));
        verify(taskRepo, never()).save(any(BatchTaskEntity.class));
    }

    @Test
    void commandAtExactLimitPasses() {
        props.getBatch().setMaxCommandChars(10);
        BatchTaskEntity t = service.create(owner, "ip",
                new BatchService.CreateInput("a".repeat(10), Map.of(), java.util.List.of(2L), 30));
        assertEquals(BatchTaskEntity.Status.RUNNING, t.getStatus());
    }

    @Test
    void renderedInflationBeyondLimitRejected() {
        // 模板 9 字符 ≤ 上限，但变量展开后远超——落库/执行的是渲染后文本，必须按它校验
        props.getBatch().setMaxCommandChars(16);
        assertThrows(IllegalArgumentException.class, () -> service.create(owner, "ip",
                new BatchService.CreateInput("echo {{x}}", Map.of("x", "b".repeat(50)),
                        java.util.List.of(2L), 30)));
        verify(taskRepo, never()).save(any(BatchTaskEntity.class));
    }

    @Test
    void zeroLimitDisablesCap() {
        props.getBatch().setMaxCommandChars(0);
        BatchTaskEntity t = service.create(owner, "ip",
                new BatchService.CreateInput("c".repeat(100_000), Map.of(), java.util.List.of(2L), 30));
        assertEquals(BatchTaskEntity.Status.RUNNING, t.getStatus());
    }
}
