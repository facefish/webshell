package org.webshell.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.webshell.domain.AuditLogEntity;
import org.webshell.repo.AuditLogRepo;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 审计清理（v0.5.1 单语句批删 → v0.6.9 id 分批循环）：超期行删除、保留行不受影响、
 * 返回删除计数、跨批续删（超过单批 1000 行时循环不提前退出）。
 */
@DataJpaTest
class AuditServiceCleanupTest {

    @Autowired
    private AuditLogRepo repo;

    private AuditService service() {
        return new AuditService(repo);
    }

    private void row(Instant at) {
        AuditLogEntity e = new AuditLogEntity();
        e.setUsername("u");
        e.setAction("TEST");
        e.setDetail("d");
        e.setCreatedAt(at);
        repo.save(e);
    }

    @Test
    void deletesOnlyRowsBeforeCutoffAndReturnsCount() {
        Instant cutoff = Instant.parse("2026-01-01T00:00:00Z");
        row(cutoff.minusSeconds(1));
        row(cutoff.minusSeconds(2));
        row(cutoff);                       // 恰好等于阈值：不删（< 语义与原先一致）
        row(cutoff.plusSeconds(1));
        repo.flush();

        int deleted = service().cleanup(cutoff);

        assertEquals(2, deleted);
        assertEquals(2, repo.count());
    }

    @Test
    void nothingToDeleteReturnsZero() {
        row(Instant.now());
        repo.flush();
        assertEquals(0, service().cleanup(Instant.parse("2020-01-01T00:00:00Z")));
        assertEquals(1, repo.count());
    }

    /** v0.6.9：超过单批（1000 行）时循环必须继续取下一批，不能首批后误判"删完" */
    @Test
    void loopsAcrossBatchesWhenMoreThanOneBatchExpired() {
        Instant cutoff = Instant.parse("2026-01-01T00:00:00Z");
        java.util.List<AuditLogEntity> expired = new java.util.ArrayList<>();
        for (int i = 0; i < 1001; i++) {
            AuditLogEntity e = new AuditLogEntity();
            e.setUsername("u");
            e.setAction("TEST");
            e.setDetail("d");
            e.setCreatedAt(cutoff.minusSeconds(3600 + i));
            expired.add(e);
        }
        row(cutoff.plusSeconds(1)); // 保留行
        repo.saveAll(expired);
        repo.flush();

        int deleted = service().cleanup(cutoff);

        assertEquals(1001, deleted);
        assertEquals(1, repo.count());
    }
}
