package org.webshell.service;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.GroupHealthRow;
import org.webshell.domain.RecentTaskRow;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.CommandRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 运营概览聚合（v0.6）：ADMIN 全量 / USER 本人范围（对齐 v0.5.1 审计属主过滤），
 * 主机健康与分组统计、近 7 天趋势分桶（系统时区）、成功率与截断行为。
 * v0.6.9：趋势改 DB 按天聚合（countDaily* 返回 [LocalDate, count] 行）+ 窗口独立计数查询。
 */
class StatsServiceTest {

    private final HostService hostService = mock(HostService.class);
    private final TerminalSessionRepo sessionRepo = mock(TerminalSessionRepo.class);
    private final BatchTaskRepo batchRepo = mock(BatchTaskRepo.class);
    private final CommandRepo commandRepo = mock(CommandRepo.class);
    private final StatsService service = new StatsService(hostService, sessionRepo, batchRepo, commandRepo);

    private static final AppUserDetails ADMIN = user(1L, "admin", UserEntity.Role.ADMIN);
    private static final AppUserDetails BOB = user(2L, "bob", UserEntity.Role.USER);

    private static final ZoneId ZONE = ZoneId.systemDefault();

    /** DB 聚合行的形态模拟：Object[]{LocalDate, Long} */
    private static Object[] day(LocalDate d, long n) {
        return new Object[]{d, n};
    }

    @Test
    void adminSeesGlobalAggregates() {
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(ZONE);
        // v0.6.6：主机健康改走分组聚合投影（分组×状态一行，total 为台数）
        when(hostService.hostGroupHealth(ADMIN)).thenReturn(List.of(
                new GroupHealthRow("生产", "UP", 1),
                new GroupHealthRow("生产", "DOWN", 1),
                new GroupHealthRow("", null, 1),
                new GroupHealthRow(null, "UP", 1)));

        // v0.6.9：趋势走 DB 按天聚合（今日 2 条会话，昨日 1 条；今日 3 个任务，5 天前 2 个）
        when(sessionRepo.countDailySince(any(Instant.class))).thenReturn(java.util.Arrays.asList(
                day(today, 2L), day(today.minusDays(1), 1L)));
        when(sessionRepo.countByState("ACTIVE")).thenReturn(2L);
        when(sessionRepo.countByState("PARKED")).thenReturn(1L);
        when(sessionRepo.countByStateAndEndedAtAfter(eq("CLOSED"), any(Instant.class))).thenReturn(1L);

        when(batchRepo.countDailySince(any(Instant.class))).thenReturn(java.util.Arrays.asList(
                day(today, 3L), day(today.minusDays(5), 2L)));
        when(batchRepo.countByStatus(BatchTaskEntity.Status.RUNNING)).thenReturn(1L);
        when(batchRepo.countByCreatedAtAfter(any(Instant.class))).thenReturn(3L); // 24h 窗口
        when(batchRepo.countByStatusAndCreatedAtAfter(eq(BatchTaskEntity.Status.FINISHED), any(Instant.class)))
                .thenReturn(2L);
        when(batchRepo.countByStatusAndCreatedAtAfter(eq(BatchTaskEntity.Status.PARTIAL), any(Instant.class)))
                .thenReturn(1L);
        when(batchRepo.countByStatusAndCreatedAtAfter(eq(BatchTaskEntity.Status.REJECTED), any(Instant.class)))
                .thenReturn(1L);

        when(commandRepo.countByOwnerId(1L)).thenReturn(4L);
        when(commandRepo.countBySharedTrue()).thenReturn(2L);

        when(sessionRepo.findAllByOrderByStartedAtDesc(PageRequest.of(0, 5)))
                .thenReturn(new PageImpl<>(List.of(session(1L, "ACTIVE", now, null))));
        // v0.6.6：最近任务改走 DB 侧 substring 投影（commandText 截 61 字符，服务端再裁 60+…）
        when(batchRepo.findRecentTasks(PageRequest.of(0, 5))).thenReturn(List.of(
                new RecentTaskRow(1L, "c".repeat(61), BatchTaskEntity.Status.FINISHED, "admin", now, 1, 1)));

        StatsService.Overview o = service.overview(ADMIN);

        // 主机：UP/DOWN/未检聚合，空白 groupName 归入「未分组」
        assertEquals(4, o.hosts().total());
        assertEquals(2, o.hosts().up());
        assertEquals(1, o.hosts().down());
        assertEquals(1, o.hosts().unchecked());
        var prod = o.hosts().groups().stream().filter(g -> g.name().equals("生产")).findFirst().orElseThrow();
        assertEquals(2, prod.total());
        assertEquals(1, prod.up());
        assertEquals(1, prod.down());
        var ungrouped = o.hosts().groups().stream().filter(g -> g.name().equals("未分组")).findFirst().orElseThrow();
        assertEquals(2, ungrouped.total());

        // 会话：瞬时值与 24h 计数都来自计数查询
        assertEquals(2, o.sessions().active());
        assertEquals(1, o.sessions().parked());
        assertEquals(1, o.sessions().closed24h());

        // 批量：7 天窗口聚合，成功率=FINISHED/(FINISHED+PARTIAL+REJECTED)
        //（last7d 此处未单独 stub countByCreatedAtAfter(7d)——mock 同参数命中 3L，仅校验其余字段）
        assertEquals(2, o.batch().finished7d());
        assertEquals(1, o.batch().partial7d());
        assertEquals(1, o.batch().rejected7d());
        assertEquals(50, o.batch().successRate7d());
        assertEquals(1, o.batch().running());

        // 趋势：7 个点（含今日），DB 聚合桶按 LocalDate 原样落位
        assertEquals(7, o.trend().size());
        assertEquals(today.toString(), o.trend().get(6).date());
        assertEquals(2, o.trend().get(6).sessions());
        assertEquals(3, o.trend().get(6).tasks());
        assertEquals(1, o.trend().get(5).sessions(), "昨日桶");
        assertEquals(2, o.trend().get(1).tasks(), "5 天前任务桶");
        assertEquals(3, o.trend().stream().mapToLong(StatsService.TrendPoint::sessions).sum());
        assertEquals(5, o.trend().stream().mapToLong(StatsService.TrendPoint::tasks).sum());

        // 命令与最近列表：Top5 + 命令截断 60 字符
        assertEquals(4, o.commands().mine());
        assertEquals(2, o.commands().shared());
        assertEquals(1, o.recent().sessions().size());
        assertEquals(1, o.recent().tasks().size());
        assertEquals(61, o.recent().tasks().get(0).command().length());
        assertTrue(o.recent().tasks().get(0).command().endsWith("…"));
        verify(sessionRepo).findAllByOrderByStartedAtDesc(PageRequest.of(0, 5));
    }

    @Test
    void userScopeLimitedToOwnData() {
        when(hostService.hostGroupHealth(BOB)).thenReturn(List.of(new GroupHealthRow("测试", "UP", 1)));
        when(sessionRepo.countByStateAndUserId("ACTIVE", 2L)).thenReturn(1L);
        when(sessionRepo.countByStateAndUserId("PARKED", 2L)).thenReturn(0L);
        when(sessionRepo.countByStateAndEndedAtAfterAndUserId(eq("CLOSED"), any(Instant.class), eq(2L)))
                .thenReturn(0L);
        when(sessionRepo.countDailyByUserIdSince(eq(2L), any(Instant.class))).thenReturn(List.<Object[]>of());
        when(batchRepo.countDailyByUserIdSince(eq(2L), any(Instant.class))).thenReturn(List.<Object[]>of());
        when(batchRepo.countByStatusAndUserId(BatchTaskEntity.Status.RUNNING, 2L)).thenReturn(0L);
        when(batchRepo.countByUserIdAndCreatedAtAfter(eq(2L), any(Instant.class))).thenReturn(0L);
        when(batchRepo.countByStatusAndUserIdAndCreatedAtAfter(any(), eq(2L), any(Instant.class))).thenReturn(0L);
        when(commandRepo.countByOwnerId(2L)).thenReturn(3L);
        when(commandRepo.countBySharedTrue()).thenReturn(2L);
        when(sessionRepo.findByUserIdOrderByStartedAtDesc(eq(2L), any(PageRequest.class)))
                .thenReturn(new PageImpl<>(List.of()));
        when(batchRepo.findRecentTasksByUserId(eq(2L), any(PageRequest.class))).thenReturn(List.of());

        StatsService.Overview o = service.overview(BOB);

        assertEquals(1, o.hosts().total());
        assertEquals(1, o.sessions().active());
        assertEquals(0, o.sessions().closed24h());
        assertEquals(0, o.batch().last7d());
        assertNull(o.batch().successRate7d(), "空窗口成功率为 null（前端显示 -）");
        assertEquals(3, o.commands().mine());

        // 走的全是 UserId 变体，绝不触碰全量查询
        verify(sessionRepo, never()).countDailySince(any(Instant.class));
        verify(batchRepo, never()).countDailySince(any(Instant.class));
        verify(sessionRepo, never()).countByState(anyString());
        verify(batchRepo, never()).countByStatus(any(BatchTaskEntity.Status.class));
        verify(sessionRepo, never()).findAllByOrderByStartedAtDesc(any(PageRequest.class));
        verify(batchRepo, never()).findRecentTasks(any(PageRequest.class));
        verify(hostService, never()).hostGroupHealth(ADMIN);
    }

    /** DB 聚合只给了窗口外/缺日数据时，趋势仍输出满 7 个点（缺日补 0） */
    @Test
    void trendPadsMissingDaysWithZero() {
        when(hostService.hostGroupHealth(ADMIN)).thenReturn(List.of());
        when(sessionRepo.countDailySince(any(Instant.class))).thenReturn(List.<Object[]>of(day(LocalDate.now(ZONE), 1L)));
        when(batchRepo.countDailySince(any(Instant.class))).thenReturn(List.<Object[]>of());
        when(sessionRepo.countByState("ACTIVE")).thenReturn(0L);
        when(sessionRepo.countByState("PARKED")).thenReturn(0L);
        when(sessionRepo.countByStateAndEndedAtAfter(eq("CLOSED"), any(Instant.class))).thenReturn(0L);
        when(batchRepo.countByStatus(BatchTaskEntity.Status.RUNNING)).thenReturn(0L);
        when(batchRepo.countByCreatedAtAfter(any(Instant.class))).thenReturn(0L);
        when(batchRepo.countByStatusAndCreatedAtAfter(any(), any(Instant.class))).thenReturn(0L);
        when(commandRepo.countByOwnerId(1L)).thenReturn(0L);
        when(commandRepo.countBySharedTrue()).thenReturn(0L);
        when(sessionRepo.findAllByOrderByStartedAtDesc(PageRequest.of(0, 5)))
                .thenReturn(new PageImpl<>(List.of()));
        when(batchRepo.findRecentTasks(PageRequest.of(0, 5))).thenReturn(List.of());

        StatsService.Overview o = service.overview(ADMIN);

        assertEquals(7, o.trend().size());
        assertEquals(1, o.trend().get(6).sessions());
        assertEquals(0, o.trend().get(0).sessions(), "最早一天缺数据补 0");
        assertEquals(0, o.trend().stream().mapToLong(StatsService.TrendPoint::tasks).sum());
        assertNull(o.batch().successRate7d());
    }

    // ---------- 构造 ----------

    private static TerminalSessionEntity session(long userId, String state, Instant started, Instant ended) {
        TerminalSessionEntity s = new TerminalSessionEntity();
        s.setUserId(userId);
        s.setUsername("u" + userId);
        s.setHostId(1L);
        s.setHostName("web-1");
        s.setState(state);
        s.setStartedAt(started);
        s.setEndedAt(ended);
        return s;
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
}
