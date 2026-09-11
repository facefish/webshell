package org.webshell.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.security.core.Authentication;
import org.webshell.domain.AuditLogEntity;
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
 * v0.6.10 审计导出 id 游标分批：原先一次 findAll 取满 5 万行物化进堆；改为每批
 * {@code exportBatch} 行 keyset 翻页（id &lt; 游标）。本测试把批调小为 10，验证
 * 多批循环不丢行、不重行、行序 id 降序、总行数上限截断（sessions 与 logs 两条路径）。
 */
@DataJpaTest
class AuditExportPagingTest {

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

    @BeforeEach
    void setUp() {
        org.webshell.config.AppProperties props = new org.webshell.config.AppProperties();
        props.setDataDir(dir.toString());
        controller = new SessionController(sessionRepo, auditLogRepo, auditService, terminalManager, props);
        controller.exportBatch = 10; // 25 行 → 3 批（10+10+5）
    }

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

    private String exportCsv(String type) throws Exception {
        var resp = controller.exportAudit(null, null, null, null, null, type, auth(admin));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        resp.getBody().writeTo(out);
        return out.toString(StandardCharsets.UTF_8);
    }

    /** CSV 数据行的 id 列（去掉 BOM 与表头），按出现顺序 */
    private static List<Long> rowIds(String csv) {
        return java.util.Arrays.stream(csv.replace("\uFEFF", "").split("\n"))
                .skip(1).filter(l -> !l.isBlank())
                .map(l -> Long.parseLong(l.split(",", 2)[0]))
                .toList();
    }

    private void session(String username) {
        TerminalSessionEntity e = new TerminalSessionEntity();
        e.setUserId(2L);
        e.setUsername(username);
        e.setHostId(1L);
        e.setHostName("h");
        e.setState("CLOSED");
        sessionRepo.save(e);
    }

    private void log(String username) {
        AuditLogEntity e = new AuditLogEntity();
        e.setUserId(2L);
        e.setUsername(username);
        e.setAction("LOGIN");
        e.setDetail("d");
        auditLogRepo.save(e);
    }

    @Test
    void sessionsPagedExportKeepsAllRowsInIdOrder() throws Exception {
        for (int i = 0; i < 25; i++) session("alice");
        sessionRepo.flush();

        List<Long> ids = rowIds(exportCsv("sessions"));
        assertEquals(25, ids.size(), "跨 3 批必须导出全部 25 行（不丢行）");
        assertEquals(ids.size(), ids.stream().distinct().count(), "keyset 游标不得产生重复行");
        for (int i = 1; i < ids.size(); i++) {
            assertTrue(ids.get(i) < ids.get(i - 1), "行序应为 id 降序: " + ids);
        }
    }

    @Test
    void logsPagedExportKeepsAllRowsInIdOrder() throws Exception {
        for (int i = 0; i < 25; i++) log("alice");
        auditLogRepo.flush();

        List<Long> ids = rowIds(exportCsv("logs"));
        assertEquals(25, ids.size(), "logs 路径同样跨批不丢行");
        for (int i = 1; i < ids.size(); i++) {
            assertTrue(ids.get(i) < ids.get(i - 1), "行序应为 id 降序");
        }
    }

    @Test
    void exportTruncatedAtMaxRows() throws Exception {
        controller.exportMaxRows = 17; // 上限独立于批大小（17 = 10+7，覆盖"最后一批不满"）
        for (int i = 0; i < 25; i++) session("alice");
        sessionRepo.flush();

        assertEquals(17, rowIds(exportCsv("sessions")).size(), "达到上限后停止翻页（保留 5 万行上限语义）");
    }
}
