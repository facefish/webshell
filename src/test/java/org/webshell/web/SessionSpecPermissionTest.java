package org.webshell.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.repo.AuditLogRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.service.AuditService;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v0.5.1 审计属主过滤（S 系列"审计内容限制访问权限"）：
 * 非 ADMIN 的会话列表/操作日志只返回本人数据；ADMIN（ownerUserId=null）全量。
 */
@DataJpaTest
class SessionSpecPermissionTest {

    @Autowired
    private TerminalSessionRepo sessionRepo;

    @Autowired
    private AuditLogRepo auditLogRepo;

    private void session(long userId, String username, String state) {
        TerminalSessionEntity e = new TerminalSessionEntity();
        e.setUserId(userId);
        e.setUsername(username);
        e.setHostId(1L);
        e.setHostName("h");
        e.setState(state);
        sessionRepo.save(e);
    }

    private void auditLog(Long userId, String username) {
        var e = new org.webshell.domain.AuditLogEntity();
        e.setUserId(userId);
        e.setUsername(username);
        e.setAction("TEST");
        e.setDetail("d");
        e.setCreatedAt(Instant.now());
        auditLogRepo.save(e);
    }

    @Test
    void sessionSpecFiltersByOwnerForNonAdmin() {
        session(1L, "alice", "ACTIVE");
        session(1L, "alice", "CLOSED");
        session(2L, "bob", "ACTIVE");
        sessionRepo.flush();

        var mine = sessionRepo.findAll(SessionController.sessionSpec(null, null, null, null, null, 1L),
                PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "startedAt")));
        assertEquals(2, mine.getTotalElements(), "非 ADMIN 只能看到本人会话");

        var all = sessionRepo.findAll(SessionController.sessionSpec(null, null, null, null, null, null),
                PageRequest.of(0, 50));
        assertEquals(3, all.getTotalElements(), "ADMIN（ownerUserId=null）全量可见");
    }

    @Test
    void sessionSpecOwnerCombinedWithStateFilter() {
        session(1L, "alice", "ACTIVE");
        session(1L, "alice", "CLOSED");
        session(2L, "bob", "ACTIVE");

        var page = sessionRepo.findAll(
                SessionController.sessionSpec(null, null, "ACTIVE", null, null, 1L),
                PageRequest.of(0, 50));
        assertEquals(1, page.getTotalElements(), "属主过滤与状态过滤叠加生效");
        assertEquals("alice", page.getContent().get(0).getUsername());
    }

    @Test
    void auditLogSpecFiltersByUserId() {
        auditLog(1L, "alice");
        auditLog(1L, "alice");
        auditLog(2L, "bob");
        auditLog(null, "-"); // 系统事件（RetentionService 以 null 用户写审计）
        auditLogRepo.flush();

        var mine = auditLogRepo.findAll(AuditService.auditLogSpec(null, null, null, 1L),
                PageRequest.of(0, 50));
        assertEquals(2, mine.getTotalElements(), "非 ADMIN 只能看到本人操作日志");

        var all = auditLogRepo.findAll(AuditService.auditLogSpec(null, null, null, null),
                PageRequest.of(0, 50));
        assertEquals(4, all.getTotalElements(), "ADMIN 全量可见（含系统事件）");
        assertTrue(auditLogRepo.findAll(AuditService.auditLogSpec(null, null, null, 1L),
                        PageRequest.of(0, 50)).getContent().stream()
                .allMatch(l -> l.getUsername().equals("alice")));
    }
}
