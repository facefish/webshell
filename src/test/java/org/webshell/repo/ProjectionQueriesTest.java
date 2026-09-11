package org.webshell.repo;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.GroupHealthRow;
import org.webshell.domain.HostAclEntity;
import org.webshell.domain.HostEntity;
import org.webshell.domain.HostExportRow;
import org.webshell.domain.RecentTaskRow;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.domain.UserEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v0.6.6：真实 JPA 上下文验证新投影查询（JPQL 构造表达式为字符串，笔误只在运行时暴露）——
 * 主机导出投影、分组健康聚合（全量/owner/owner-or-ACL）、最近任务 61 字符截断、
 * 巡检结果单语句回填。凭据列不进投影由类型保证（HostExportRow/GroupHealthRow 无该访问器）。
 */
@DataJpaTest
class ProjectionQueriesTest {

    @Autowired HostRepo hostRepo;
    @Autowired HostAclRepo aclRepo;
    @Autowired BatchTaskRepo batchRepo;
    @Autowired UserRepo userRepo;
    @Autowired TerminalSessionRepo sessionRepo;
    @Autowired org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager em;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    private HostEntity web1;

    @BeforeEach
    void seed() {
        web1 = hostRepo.save(host("web1", "g1", "UP", 1L));
        hostRepo.save(host("web2", "g1", "UP", 1L));
        hostRepo.save(host("web3", "g1", "DOWN", 1L));
        hostRepo.save(host("db1", "", null, 2L));
    }

    private static HostEntity host(String name, String group, String status, long owner) {
        HostEntity h = new HostEntity();
        h.setName(name);
        h.setHostname(name + ".local");
        h.setPort(22);
        h.setSshUsername("root");
        h.setAuthType(HostEntity.AuthType.PASSWORD);
        h.setSecretCipher("CIPHER-" + name); // 凭据密文：导出/聚合投影绝不能带回该列
        h.setSecretNonce("NONCE");
        h.setGroupName(group);
        h.setLastCheckStatus(status);
        h.setOwnerId(owner);
        return h;
    }

    @Test
    void exportProjectionReturnsExportColumnsOnly() {
        List<HostExportRow> rows = hostRepo.findAllForExport();
        assertEquals(4, rows.size());
        HostExportRow r = rows.stream().filter(x -> x.name().equals("web1")).findFirst().orElseThrow();
        assertEquals("web1.local", r.hostname());
        assertEquals(22, r.port());
        assertEquals("root", r.sshUsername());
        assertEquals(HostEntity.AuthType.PASSWORD, r.authType());
        assertEquals("g1", r.groupName());
        // HostExportRow 无 secretCipher 访问器——凭据列在 SQL 层即未选取（编译期保证）
    }

    @Test
    void groupHealthAggregatesByGroupAndStatus() {
        List<GroupHealthRow> all = hostRepo.groupHealthAll();
        // (g1,UP,2) (g1,DOWN,1) ("",null,1)
        assertEquals(3, all.size());
        assertEquals(new GroupHealthRow("g1", "UP", 2), all.stream()
                .filter(r -> "g1".equals(r.groupName()) && "UP".equals(r.lastCheckStatus())).findFirst().orElseThrow());
        assertEquals(new GroupHealthRow("g1", "DOWN", 1), all.stream()
                .filter(r -> "DOWN".equals(r.lastCheckStatus())).findFirst().orElseThrow());
        assertEquals(new GroupHealthRow("", null, 1), all.stream()
                .filter(r -> r.groupName() == null || r.groupName().isEmpty()).findFirst().orElseThrow());

        // owner=1 仅有前三台
        assertEquals(3, hostRepo.groupHealthByOwnerId(1L).stream().mapToLong(GroupHealthRow::total).sum());

        // owner=2 或被 ACL 授权（把 web1 授权给用户 9）
        HostAclEntity acl = new HostAclEntity();
        acl.setHostId(web1.getId());
        acl.setUserId(9L);
        aclRepo.save(acl);
        long total = hostRepo.groupHealthByOwnerIdOrIdIn(2L, List.of(acl.getHostId())).stream()
                .mapToLong(GroupHealthRow::total).sum();
        assertEquals(2, total, "owner=2 的 db1 + 被授权的 web1");
    }

    @Test
    void recentTasksProjectionTruncatesCommandTo61Chars() {
        BatchTaskEntity t = new BatchTaskEntity();
        t.setCommandText("c".repeat(200));
        t.setUserId(5L);
        t.setUsername("alice");
        t.setStatus(BatchTaskEntity.Status.FINISHED);
        t.setTotalHosts(2);
        t.setSuccessCount(2);
        batchRepo.save(t);

        List<RecentTaskRow> all = batchRepo.findRecentTasks(PageRequest.of(0, 5));
        assertEquals(1, all.size());
        RecentTaskRow r = all.get(0);
        assertEquals(61, r.command().length(), "DB 侧 substring(…,1,61)，服务端再裁 60+…");
        assertEquals(BatchTaskEntity.Status.FINISHED, r.status());
        assertEquals("alice", r.username());
        assertEquals(2, r.totalHosts());
        assertEquals(2, r.successCount());
        assertNotNull(r.createdAt());

        assertEquals(1, batchRepo.findRecentTasksByUserId(5L, PageRequest.of(0, 5)).size());
        assertEquals(0, batchRepo.findRecentTasksByUserId(99L, PageRequest.of(0, 5)).size());
    }

    // ---------- v0.6.9 新增投影/聚合查询（真实 JPA 验证：JPQL 构造表达式与 cast 表达式是字符串，笔误只在运行时暴露） ----------

    private static BatchTaskEntity task(Long userId, String username, String cmd, BatchTaskEntity.Status status) {
        BatchTaskEntity t = new BatchTaskEntity();
        t.setUserId(userId);
        t.setUsername(username);
        t.setCommandText(cmd);
        t.setStatus(status);
        t.setTotalHosts(1);
        t.setSuccessCount(1);
        return t;
    }

    /** v0.6.9：批量历史列表投影——commandText DB 侧截 121 字符 + 分页计数 + 状态过滤/属主范围 */
    @Test
    void batchListRowsTruncateCommandAndRespectFilters() {
        batchRepo.saveAll(java.util.List.of(
                task(7L, "u7", "x".repeat(300), BatchTaskEntity.Status.FINISHED),
                task(7L, "u7", "ls -l", BatchTaskEntity.Status.PARTIAL),
                task(8L, "u8", "uptime", BatchTaskEntity.Status.FINISHED)));

        var page = batchRepo.findListRows(PageRequest.of(0, 2));
        assertEquals(3, page.getTotalElements());
        assertEquals(2, page.getContent().size(), "分页生效");

        var longRow = batchRepo.findListRows(PageRequest.of(0, 10)).getContent().stream()
                .filter(r -> r.commandPreview().startsWith("xxxx")).findFirst().orElseThrow();
        assertEquals(121, longRow.commandPreview().length(), "DB 侧 substring(…,1,121)");
        assertEquals(BatchTaskEntity.Status.FINISHED, longRow.status());
        assertEquals("u7", longRow.username());
        assertNotNull(longRow.createdAt());

        var finished = batchRepo.findListRowsByStatus(BatchTaskEntity.Status.FINISHED, PageRequest.of(0, 10));
        assertEquals(2, finished.getTotalElements());
        assertTrue(finished.getContent().stream().allMatch(r -> r.status() == BatchTaskEntity.Status.FINISHED));

        assertEquals(2, batchRepo.findListRowsByUserId(7L, PageRequest.of(0, 10)).getTotalElements());
        assertEquals(1, batchRepo.findListRowsByUserIdAndStatus(7L, BatchTaskEntity.Status.PARTIAL,
                PageRequest.of(0, 10)).getTotalElements());
        assertEquals(0, batchRepo.findListRowsByUserId(99L, PageRequest.of(0, 10)).getTotalElements());
    }

    /** v0.6.9：仪表盘趋势按天聚合——cast(Instant as LocalDate) 日界与 JVM 时区一致，一天一行 */
    @Test
    void dailyCountAggregatesGroupByLocalDate() {
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        java.time.LocalDate today = java.time.LocalDate.now(zone);
        java.time.Instant t0 = today.atStartOfDay(zone).toInstant();
        java.time.Instant yesterday = t0.minusSeconds(86400);

        sessionRepo.saveAll(java.util.List.of(
                session(1L, t0.plusSeconds(3600), "ACTIVE", null),
                session(1L, t0.plusSeconds(7200), "CLOSED", t0.plusSeconds(7300)),
                session(2L, yesterday.plusSeconds(60), "CLOSED", yesterday.plusSeconds(120))));
        batchRepo.saveAll(java.util.List.of(
                task(1L, "u1", "a", BatchTaskEntity.Status.FINISHED),
                task(1L, "u1", "b", BatchTaskEntity.Status.PARTIAL)));

        java.time.Instant since = t0.minusSeconds(86400 * 2);
        java.util.Map<java.time.LocalDate, Long> sessions = new java.util.HashMap<>();
        for (Object[] row : sessionRepo.countDailySince(since)) {
            sessions.put((java.time.LocalDate) row[0], ((Number) row[1]).longValue());
        }
        assertEquals(2L, sessions.get(today), "今日两条会话聚成一行");
        assertEquals(1L, sessions.get(today.minusDays(1)));

        java.util.Map<java.time.LocalDate, Long> mine = new java.util.HashMap<>();
        for (Object[] row : sessionRepo.countDailyByUserIdSince(1L, since)) {
            mine.put((java.time.LocalDate) row[0], ((Number) row[1]).longValue());
        }
        assertEquals(2L, mine.get(today));
        assertNull(mine.get(today.minusDays(1)), "userId 过滤：他人的会话不计入");

        java.util.Map<java.time.LocalDate, Long> tasks = new java.util.HashMap<>();
        for (Object[] row : batchRepo.countDailySince(since)) {
            tasks.put((java.time.LocalDate) row[0], ((Number) row[1]).longValue());
        }
        assertEquals(2L, tasks.get(today));

        // 窗口计数派生查询（cutoff = 今日零点前 1 小时：昨日结束的 CLOSED 不计入，
        // 把 cutoff 放宽到昨日则两条 CLOSED 都计入）
        assertEquals(1L, sessionRepo.countByStateAndEndedAtAfter("CLOSED", t0.minusSeconds(3600)));
        assertEquals(2L, sessionRepo.countByStateAndEndedAtAfter("CLOSED", yesterday));
        assertEquals(0L, sessionRepo.countByStateAndEndedAtAfterAndUserId("CLOSED",
                t0.minusSeconds(3600), 99L));
        assertEquals(2L, batchRepo.countByCreatedAtAfter(since));
        assertEquals(2L, batchRepo.countByUserIdAndCreatedAtAfter(1L, since));
        assertEquals(1L, batchRepo.countByStatusAndCreatedAtAfter(BatchTaskEntity.Status.FINISHED, since));
        assertEquals(1L, batchRepo.countByStatusAndUserIdAndCreatedAtAfter(
                BatchTaskEntity.Status.PARTIAL, 1L, since));
    }

    private static TerminalSessionEntity session(long userId, java.time.Instant started,
                                                 String state, java.time.Instant ended) {
        TerminalSessionEntity s = new TerminalSessionEntity();
        s.setUserId(userId);
        s.setUsername("u" + userId);
        s.setHostId(1L);
        s.setHostName("h");
        s.setStartedAt(started);
        s.setState(state);
        s.setEndedAt(ended);
        return s;
    }

    /** v0.6.9：hosts 列表属主名解析走用户投影（findByIdIn → UserListRow，敏感列不出库） */
    @Test
    void findByIdInReturnsSafeUserProjection() {
        UserEntity a = new UserEntity();
        a.setUsername("alpha");
        a.setPasswordHash("HASH-SECRET");
        a.setRole(UserEntity.Role.USER);
        a.setEnabled(true);
        a = userRepo.save(a);
        UserEntity b = new UserEntity();
        b.setUsername("beta");
        b.setPasswordHash("HASH-SECRET");
        b.setRole(UserEntity.Role.ADMIN);
        b.setEnabled(true);
        userRepo.save(b);

        List<org.webshell.domain.UserListRow> rows = userRepo.findByIdIn(java.util.List.of(a.getId()));
        assertEquals(1, rows.size());
        assertEquals("alpha", rows.get(0).getUsername());
        assertEquals(0, userRepo.findByIdIn(java.util.List.of()).size());
    }

    @Test
    void updateCheckStatusWritesOnlyCheckColumns() {
        java.time.Instant at = java.time.Instant.now();
        new TransactionTemplate(txManager).executeWithoutResult(t ->
                hostRepo.updateCheckStatus(web1.getId(), at, "DOWN"));

        em.clear(); // @Modifying 直写 DB，清一级缓存后重读
        HostEntity reloaded = hostRepo.findById(web1.getId()).orElseThrow();
        assertEquals("DOWN", reloaded.getLastCheckStatus());
        // H2 TIMESTAMP 微秒位有舍入（非截断），按毫秒精度比对
        assertEquals(at.truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
                reloaded.getLastCheckAt().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
        assertEquals("CIPHER-web1", reloaded.getSecretCipher(), "凭据等其他列不受影响");
        assertNull(reloaded.getHostKeyFingerprint(), "不应触碰其他列");
    }

    /** v0.6.7：主机列表投影——hasCredential 由 SQL 计算为布尔（密文不出库），可见性三分支与 listVisible 一致 */
    @Test
    void hostListRowsComputeHasCredentialAndScopeVisibility() {
        // owner=1 的"未设凭据"主机（导入创建的空占位，HostListRow.hasCredential 必须为 false）
        HostEntity imported = host("imported", "g1", null, 1L);
        imported.setSecretCipher(""); // NOT NULL 列的空占位
        hostRepo.save(imported);

        List<org.webshell.domain.HostListRow> all = hostRepo.listRowsAll();
        assertEquals(5, all.size());
        assertEquals(all.stream().map(org.webshell.domain.HostListRow::id).sorted().toList(),
                all.stream().map(org.webshell.domain.HostListRow::id).toList(), "order by id");

        org.webshell.domain.HostListRow r = all.stream()
                .filter(x -> x.name().equals("web1")).findFirst().orElseThrow();
        assertEquals("web1.local", r.hostname());
        assertEquals(22, r.port());
        assertEquals("root", r.sshUsername());
        assertEquals(HostEntity.AuthType.PASSWORD, r.authType());
        assertEquals("g1", r.groupName());
        assertEquals("UP", r.lastCheckStatus());
        assertEquals(1L, r.ownerId());
        assertTrue(r.hasCredential(), "密文非空 → true");
        // HostListRow 无 secretCipher 访问器——凭据列在 SQL 层即未选取（编译期保证）

        org.webshell.domain.HostListRow blank = all.stream()
                .filter(x -> x.name().equals("imported")).findFirst().orElseThrow();
        assertFalse(blank.hasCredential(), "空占位密文 → false（length('')=0）");

        // owner=2 仅自有 db1 + imported 不属于他
        assertEquals(List.of("db1"), hostRepo.listRowsByOwnerId(2L).stream()
                .map(org.webshell.domain.HostListRow::name).toList());

        // owner=2 + ACL 授权 web1 → db1 与 web1（自有或被授权）
        HostAclEntity acl = new HostAclEntity();
        acl.setHostId(web1.getId());
        acl.setUserId(9L);
        aclRepo.save(acl);
        List<String> visible = hostRepo.listRowsByOwnerIdOrIdIn(2L, List.of(web1.getId())).stream()
                .map(org.webshell.domain.HostListRow::name).toList();
        assertEquals(2, visible.size());
        assertTrue(visible.contains("web1") && visible.contains("db1"));
    }

    // ---------- v0.6.8：用户列表投影 / 保留清理投影 / 遗留任务批量改判 ----------

    @Test
    void userListRowProjectionReturnsSafeColumnsOnly() {
        org.webshell.domain.UserEntity u = new org.webshell.domain.UserEntity();
        u.setUsername("alice");
        u.setPasswordHash("HASH");
        u.setRole(org.webshell.domain.UserEntity.Role.USER);
        u.setTotpEnabled(true);
        u.setRecoveryCodes("[\"h1\"]");
        userRepo.save(u);

        List<org.webshell.domain.UserListRow> rows = userRepo.findAllByOrderByCreatedAtAsc();
        assertEquals(1, rows.size());
        org.webshell.domain.UserListRow r = rows.get(0);
        assertEquals("alice", r.getUsername());
        assertEquals(org.webshell.domain.UserEntity.Role.USER, r.getRole());
        assertTrue(r.isEnabled());
        assertTrue(r.isTotpEnabled());
        assertNotNull(r.getCreatedAt());
        // UserListRow 无 passwordHash/totpSecretCipher/recoveryCodes 访问器（编译期保证）
    }

    @Test
    void sessionPurgeRowsPagedByIdProjection() {
        new TransactionTemplate(txManager).executeWithoutResult(t -> {
            for (int i = 0; i < 3; i++) {
                org.webshell.domain.TerminalSessionEntity e = new org.webshell.domain.TerminalSessionEntity();
                e.setUserId(1L);
                e.setUsername("alice");
                e.setHostId(2L);
                e.setHostName("h");
                e.setState("CLOSED");
                e.setEndedAt(java.time.Instant.now().minusSeconds(86400 * 100));
                e.setRecordingPath(i == 2 ? null : "/tmp/" + i + ".cast");
                sessionRepo.save(e);
            }
            // 未结束/未超期的不入清理集
            org.webshell.domain.TerminalSessionEntity active = new org.webshell.domain.TerminalSessionEntity();
            active.setUserId(1L);
            active.setUsername("alice");
            active.setHostId(2L);
            active.setHostName("h");
            active.setState("ACTIVE");
            sessionRepo.save(active);
        });

        java.time.Instant cutoff = java.time.Instant.now().minusSeconds(86400 * 90);
        List<org.webshell.domain.SessionPurgeRow> page1 = sessionRepo.findPurgeRows("CLOSED", cutoff,
                PageRequest.of(0, 2, org.springframework.data.domain.Sort.by("id")));
        assertEquals(2, page1.size());
        assertEquals("/tmp/0.cast", page1.get(0).recordingPath());

        List<org.webshell.domain.SessionPurgeRow> page2 = sessionRepo.findPurgeRows("CLOSED", cutoff,
                PageRequest.of(1, 2, org.springframework.data.domain.Sort.by("id")));
        assertEquals(1, page2.size());
        assertNull(page2.get(0).recordingPath(), "无录制文件的会话 recordingPath 为 null，行照删");
    }

    @Test
    void markByIdsBulkUpdatesStatusAndFinishedAt() {
        Long id1 = new TransactionTemplate(txManager).execute(t -> {
            BatchTaskEntity t1 = new BatchTaskEntity();
            t1.setCommandText("uptime");
            t1.setUserId(5L);
            t1.setUsername("alice");
            t1.setStatus(BatchTaskEntity.Status.RUNNING);
            return batchRepo.save(t1).getId();
        });
        java.time.Instant at = java.time.Instant.now();
        batchRepo.markByIds(List.of(id1), BatchTaskEntity.Status.PARTIAL, at);
        em.clear(); // @Modifying(clearAutomatically) 在真实调用路径处理；手动清空保证重读 DB
        assertEquals(BatchTaskEntity.Status.PARTIAL, em.find(BatchTaskEntity.class, id1).getStatus());
        assertEquals(at.truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
                em.find(BatchTaskEntity.class, id1).getFinishedAt()
                        .truncatedTo(java.time.temporal.ChronoUnit.MILLIS), "H2 微秒精度按毫秒比较");
    }
}
