package org.webshell.repo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.domain.BatchTaskResultEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * v0.5.3：遗留任务结果行批修正（failPendingByTaskIds）的 H2 真实执行验证——
 * 覆盖 JPQL 枚举字面量解析与状态过滤（仅 PENDING/RUNNING 被改写）。
 */
@DataJpaTest
class BatchResultFailPendingTest {

    @Autowired
    private BatchTaskResultRepo repo;

    @Autowired
    private TransactionTemplate tx;

    private BatchTaskResultEntity result(long taskId, BatchTaskResultEntity.Status status) {
        BatchTaskResultEntity r = new BatchTaskResultEntity();
        r.setTaskId(taskId);
        r.setHostId(taskId * 10);
        r.setHostName("h" + taskId);
        r.setHostEndpoint("h" + taskId + ":22");
        r.setStatus(status);
        return repo.save(r);
    }

    @Test
    void pendingAndRunningFailedOthersUntouched() {
        BatchTaskResultEntity pending = result(1L, BatchTaskResultEntity.Status.PENDING);
        BatchTaskResultEntity running = result(1L, BatchTaskResultEntity.Status.RUNNING);
        BatchTaskResultEntity success = result(1L, BatchTaskResultEntity.Status.SUCCESS);
        BatchTaskResultEntity otherTask = result(2L, BatchTaskResultEntity.Status.RUNNING);

        // @Modifying 需在事务内执行
        tx.executeWithoutResult(t ->
                assertEquals(2, repo.failPendingByTaskIds(List.of(1L), "服务重启中断")));

        assertEquals(BatchTaskResultEntity.Status.FAILED, repo.findById(pending.getId()).orElseThrow().getStatus());
        assertEquals(BatchTaskResultEntity.Status.FAILED, repo.findById(running.getId()).orElseThrow().getStatus());
        assertEquals("服务重启中断", repo.findById(pending.getId()).orElseThrow().getErrorMsg());
        assertEquals(BatchTaskResultEntity.Status.SUCCESS, repo.findById(success.getId()).orElseThrow().getStatus());
        assertEquals(BatchTaskResultEntity.Status.RUNNING, repo.findById(otherTask.getId()).orElseThrow().getStatus());
    }
}
