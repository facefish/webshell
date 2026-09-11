package org.webshell.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.webshell.domain.AuditLogEntity;
import org.webshell.repo.AuditLogRepo;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 审计导出过滤下推（F12.1）：用户名包含（忽略大小写）与时间范围在 SQL 层生效，
 * 不再依赖"取最新 5 万行后内存过滤"（那会静默丢失更早的匹配行）。
 */
@DataJpaTest
class AuditLogFilterTest {

    @Autowired
    private AuditLogRepo repo;

    private void row(String username, Instant at) {
        AuditLogEntity e = new AuditLogEntity();
        e.setUsername(username);
        e.setAction("TEST");
        e.setDetail("d");
        e.setCreatedAt(at);
        repo.save(e);
    }

    @Test
    void filtersByUserContainsIgnoreCase() {
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        row("alice", t);
        row("Alice-ops", t.plusSeconds(1));
        row("bob", t.plusSeconds(2));
        repo.flush();

        var page = repo.findAll(AuditService.auditLogSpec("ALICE", null, null),
                PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "createdAt")));
        assertEquals(2, page.getContent().size(), "用户名过滤应忽略大小写且为包含匹配");
    }

    @Test
    void filtersByTimeRangeInclusive() {
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        row("u", t);
        row("u", t.plusSeconds(3600));
        row("u", t.plusSeconds(7200));
        repo.flush();

        var page = repo.findAll(AuditService.auditLogSpec(null, t, t.plusSeconds(3600)),
                PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "createdAt")));
        assertEquals(2, page.getContent().size(), "时间范围应为闭区间");
        assertEquals(t.plusSeconds(3600), page.getContent().get(0).getCreatedAt(), "按创建时间倒序");
    }

    @Test
    void noFilterReturnsAll() {
        row("alice", Instant.now());
        row("bob", Instant.now());
        repo.flush();

        var page = repo.findAll(AuditService.auditLogSpec(null, null, null),
                PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "createdAt")));
        assertEquals(2, page.getContent().size());
    }

    @Test
    void oldRowsBeyondAnyLimitAreStillMatched() {
        // 模拟"新日志很多 + 过滤命中较老行"的场景：SQL 过滤不受取数顺序影响
        Instant old = Instant.parse("2020-01-01T00:00:00Z");
        for (int i = 0; i < 10; i++) row("newcomer", Instant.now().plusSeconds(i));
        row("veteran", old);
        repo.flush();

        var page = repo.findAll(AuditService.auditLogSpec("veteran", null, null),
                PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "createdAt")));
        List<Instant> times = page.getContent().stream().map(AuditLogEntity::getCreatedAt).toList();
        assertEquals(1, times.size());
        assertEquals(old, times.get(0));
    }

    @Test
    void likeWildcardsAreEscapedNotInterpreted() {
        // v0.6.3：过滤输入中的 % / _ 必须按字面匹配，不得被当作 SQL 通配符
        row("alice", Instant.now());
        row("bob", Instant.now());
        row("car_l", Instant.now()); // 用户名本身含字面下划线
        row("100%", Instant.now());  // 用户名本身含字面百分号
        repo.flush();

        assertEquals(1, repo.findAll(AuditService.auditLogSpec("%", null, null), PageRequest.of(0, 50))
                .getTotalElements(), "输入 % 只匹配字面含 % 的行，而非全部 4 行");
        assertEquals(1, repo.findAll(AuditService.auditLogSpec("_", null, null), PageRequest.of(0, 50))
                .getTotalElements(), "输入 _ 只匹配字面含 _ 的行，而非全部 4 行");
        assertEquals(1, repo.findAll(AuditService.auditLogSpec("car_", null, null), PageRequest.of(0, 50))
                .getTotalElements(), "包含 _ 的真实用户名仍可按字面命中");
        assertEquals(1, repo.findAll(AuditService.auditLogSpec("00%", null, null), PageRequest.of(0, 50))
                .getTotalElements(), "包含 % 的真实用户名仍可按字面命中");
    }
}
