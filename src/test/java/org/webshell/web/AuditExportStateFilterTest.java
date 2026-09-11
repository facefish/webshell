package org.webshell.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.security.core.Authentication;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.AuditLogRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;
import org.webshell.terminal.TerminalManager;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * v0.6.4 审计导出 state 过滤：前端导出一直携带 state 参数但后端没有该形参
 * （Spring 静默忽略），"筛选进行中后导出"导出的却是全部状态的会话（所见非所得）。
 * 修复后 exportAudit 复用 sessionSpec（含 state），本测试用真库端到端验证 CSV 内容。
 */
@DataJpaTest
class AuditExportStateFilterTest {

    @TempDir
    Path dir;

    @Autowired
    private TerminalSessionRepo sessionRepo;

    @Autowired
    private AuditLogRepo auditLogRepo;

    private final AuditService auditService = mock(AuditService.class);
    private final TerminalManager terminalManager = mock(TerminalManager.class);
    private SessionController controller;

    private final AppUserDetails admin = user(1L, "root", UserEntity.Role.ADMIN);

    private static AppUserDetails user(long id, String name, UserEntity.Role role) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(name);
        u.setPasswordHash("x");
        u.setRole(role);
        u.setEnabled(true);
        return new AppUserDetails(u);
    }

    private Authentication auth(AppUserDetails u) {
        Authentication a = mock(Authentication.class);
        when(a.getPrincipal()).thenReturn(u);
        return a;
    }

    @BeforeEach
    void setUp() {
        org.webshell.config.AppProperties props = new org.webshell.config.AppProperties();
        props.setDataDir(dir.toString());
        controller = new SessionController(sessionRepo, auditLogRepo, auditService, terminalManager, props);
    }

    private void session(long userId, String username, String state) {
        TerminalSessionEntity e = new TerminalSessionEntity();
        e.setUserId(userId);
        e.setUsername(username);
        e.setHostId(1L);
        e.setHostName("h");
        e.setState(state);
        sessionRepo.save(e);
    }

    /** 执行导出的 StreamingResponseBody，返回 CSV 文本 */
    private String exportCsv(String state) throws Exception {
        var resp = controller.exportAudit(null, null, state, null, null, "sessions", auth(admin));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        resp.getBody().writeTo(out);
        return out.toString(StandardCharsets.UTF_8);
    }

    /** CSV 数据行（去掉 BOM 与表头） */
    private static List<String> dataRows(String csv) {
        var lines = csv.replace("\uFEFF", "").split("\n");
        return java.util.Arrays.stream(lines).skip(1)
                .filter(l -> !l.isBlank()).toList();
    }

    @Test
    void exportHonorsStateFilter() throws Exception {
        session(2L, "alice", "ACTIVE");
        session(2L, "alice", "PARKED");
        session(2L, "alice", "CLOSED");
        sessionRepo.flush();

        String csv = exportCsv("CLOSED");
        var rows = dataRows(csv);
        assertEquals(1, rows.size(), "state=CLOSED 只导出已结束会话");
        assertTrue(rows.get(0).endsWith("CLOSED"), "状态列应为 CLOSED: " + rows.get(0));
    }

    @Test
    void exportWithoutStateReturnsAll() throws Exception {
        session(2L, "alice", "ACTIVE");
        session(2L, "alice", "CLOSED");
        sessionRepo.flush();

        assertEquals(2, dataRows(exportCsv(null)).size(), "不传 state 导出全部状态");
        assertEquals(2, dataRows(exportCsv("")).size(), "空白 state 视为不过滤");
    }
}
