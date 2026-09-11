package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.config.AppProperties;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.BatchTaskResultEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.BatchTaskResultRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.SshConnectionService;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 单结果全文查询（v0.3.3 按需加载）：权限沿用任务级校验（属主/ADMIN，S11），
 * task_id 与 resultId 双重约束防止跨任务读取。
 */
class BatchServiceResultTest {

    private final BatchTaskRepo taskRepo = mock(BatchTaskRepo.class);
    private final BatchTaskResultRepo resultRepo = mock(BatchTaskResultRepo.class);
    private final HostService hostService = mock(HostService.class);
    private final SshConnectionService sshService = mock(SshConnectionService.class);
    private final AuditService audit = mock(AuditService.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private BatchService service;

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

    @BeforeEach
    void setUp() {
        service = new BatchService(taskRepo, resultRepo, hostService, sshService,
                audit, new AppProperties(), tx, mock(WebhookService.class));
    }

    private BatchTaskEntity task(long id, long userId) {
        BatchTaskEntity t = new BatchTaskEntity();
        t.setId(id);
        t.setUserId(userId);
        t.setUsername("u" + userId);
        return t;
    }

    private BatchTaskResultEntity result(long id) {
        BatchTaskResultEntity r = new BatchTaskResultEntity();
        r.setId(id);
        r.setTaskId(10L);
        r.setHostId(2L);
        r.setHostName("h");
        r.setHostEndpoint("h:22");
        r.setStdout("full");
        return r;
    }

    @Test
    void ownerReadsFullResult() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(10L, owner.getId())));
        when(resultRepo.findByTaskIdAndId(10L, 77L)).thenReturn(Optional.of(result(77L)));

        assertEquals("full", service.result(10L, 77L, owner).getStdout());
    }

    @Test
    void adminReadsOthersTask() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(10L, owner.getId())));
        when(resultRepo.findByTaskIdAndId(10L, 77L)).thenReturn(Optional.of(result(77L)));

        assertEquals("full", service.result(10L, 77L, admin).getStdout());
    }

    @Test
    void nonOwnerRejectedBeforeResultLookup() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(10L, owner.getId())));

        assertThrows(SecurityException.class, () -> service.result(10L, 77L, other));
    }

    @Test
    void resultOfAnotherTaskNotFound() {
        when(taskRepo.findById(10L)).thenReturn(Optional.of(task(10L, owner.getId())));
        when(resultRepo.findByTaskIdAndId(10L, 77L)).thenReturn(Optional.empty());

        assertThrows(IllegalArgumentException.class, () -> service.result(10L, 77L, owner));
    }
}
