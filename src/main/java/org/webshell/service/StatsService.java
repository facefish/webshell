package org.webshell.service;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.CommandRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 运营概览（v0.6）：对既有数据的只读聚合——不写库、不记审计（与 GET 列表接口一致）。
 * 权限范围与明细页完全一致：主机 = listVisible（ADMIN 全部 / USER 本人 + ACL 可见）；
 * 会话与批量任务 = ADMIN 全量、USER 仅本人（对齐 v0.5.1 审计属主过滤不变量）。
 */
@Service
public class StatsService {

    private static final int TREND_DAYS = 7;
    private static final int RECENT_LIMIT = 5;
    private static final int COMMAND_PREVIEW = 60;

    private final HostService hostService;
    private final TerminalSessionRepo sessionRepo;
    private final BatchTaskRepo batchRepo;
    private final CommandRepo commandRepo;

    public StatsService(HostService hostService, TerminalSessionRepo sessionRepo,
                        BatchTaskRepo batchRepo, CommandRepo commandRepo) {
        this.hostService = hostService;
        this.sessionRepo = sessionRepo;
        this.batchRepo = batchRepo;
        this.commandRepo = commandRepo;
    }

    // ---------- 响应结构（Jackson 直接序列化 record） ----------

    public record GroupStat(String name, int total, int up, int down) {}

    public record HostStats(int total, int up, int down, int unchecked, List<GroupStat> groups) {}

    public record SessionStats(long active, long parked, long closed24h) {}

    public record BatchStats(long running, long last24h, long last7d,
                             long finished7d, long partial7d, long rejected7d,
                             Integer successRate7d) {}

    public record CommandStats(long mine, long shared) {}

    public record TrendPoint(String date, long sessions, long tasks) {}

    public record RecentSession(Long id, String username, String hostName, String state,
                                Instant startedAt, Instant endedAt) {}

    public record RecentTask(Long id, String command, String status, String username,
                             Instant createdAt, int successCount, int totalHosts) {}

    public record Recent(List<RecentSession> sessions, List<RecentTask> tasks) {}

    public record Overview(HostStats hosts, SessionStats sessions, BatchStats batch,
                           CommandStats commands, List<TrendPoint> trend, Recent recent) {}

    public Overview overview(AppUserDetails user) {
        boolean admin = user.isAdmin();
        Long userId = user.getId();
        Instant now = Instant.now();
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        Instant since7d = today.minusDays(TREND_DAYS - 1).atStartOfDay(zone).toInstant();
        Instant since24h = now.minus(Duration.ofHours(24));

        HostStats hosts = hostStats(user);

        // v0.6.9：趋势按天 GROUP BY 下推（一天 ≤7 行），窗口统计独立计数查询——
        // 原先 7 天窗口逐行取回后 Java 分桶，仪表盘 60s 自动刷新时物化全部窗口行
        Map<LocalDate, Long> sessionBuckets = dailyMap(admin
                ? sessionRepo.countDailySince(since7d)
                : sessionRepo.countDailyByUserIdSince(userId, since7d));
        SessionStats sessions = sessionStats(admin, userId, since24h);

        Map<LocalDate, Long> taskBuckets = dailyMap(admin
                ? batchRepo.countDailySince(since7d)
                : batchRepo.countDailyByUserIdSince(userId, since7d));
        BatchStats batch = batchStats(admin, userId, since24h, since7d);

        CommandStats commands = new CommandStats(
                commandRepo.countByOwnerId(userId), commandRepo.countBySharedTrue());

        return new Overview(hosts, sessions, batch, commands,
                trend(today, sessionBuckets, taskBuckets), recent(admin, userId));
    }

    /**
     * 主机健康：巡检状态聚合 + 分组计数（空白 groupName 归入「未分组」）。
     * v0.6.6：改走 hostGroupHealth 聚合投影（分组×状态一行）——原先经 listVisible
     * 加载完整 HostEntity（含凭据 LOB）再内存计数，仪表盘 60s 自动刷新时逐标签页整表拉取。
     */
    private HostStats hostStats(AppUserDetails user) {
        List<org.webshell.domain.GroupHealthRow> rows = hostService.hostGroupHealth(user);
        int up = 0, down = 0, total = 0;
        Map<String, int[]> byGroup = new java.util.TreeMap<>();
        for (var r : rows) {
            boolean isUp = "UP".equals(r.lastCheckStatus());
            boolean isDown = "DOWN".equals(r.lastCheckStatus());
            total += r.total();
            if (isUp) up += r.total();
            else if (isDown) down += r.total();
            String g = r.groupName() == null || r.groupName().isBlank() ? "未分组" : r.groupName();
            int[] c = byGroup.computeIfAbsent(g, k -> new int[3]);
            c[0] += r.total();
            if (isUp) c[1] += r.total();
            else if (isDown) c[2] += r.total();
        }
        List<GroupStat> groups = new ArrayList<>();
        for (Map.Entry<String, int[]> e : byGroup.entrySet()) {
            groups.add(new GroupStat(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]));
        }
        return new HostStats(total, up, down, total - up - down, groups);
    }

    private SessionStats sessionStats(boolean admin, Long userId, Instant since24h) {
        long active = admin ? sessionRepo.countByState("ACTIVE")
                : sessionRepo.countByStateAndUserId("ACTIVE", userId);
        long parked = admin ? sessionRepo.countByState("PARKED")
                : sessionRepo.countByStateAndUserId("PARKED", userId);
        long closed24h = admin ? sessionRepo.countByStateAndEndedAtAfter("CLOSED", since24h)
                : sessionRepo.countByStateAndEndedAtAfterAndUserId("CLOSED", since24h, userId);
        return new SessionStats(active, parked, closed24h);
    }

    private BatchStats batchStats(boolean admin, Long userId, Instant since24h, Instant since7d) {
        // RUNNING 可能早于 7 天窗口（长任务/遗留行），用全量计数兜底
        long running = admin ? batchRepo.countByStatus(BatchTaskEntity.Status.RUNNING)
                : batchRepo.countByStatusAndUserId(BatchTaskEntity.Status.RUNNING, userId);
        long last24h = admin ? batchRepo.countByCreatedAtAfter(since24h)
                : batchRepo.countByUserIdAndCreatedAtAfter(userId, since24h);
        long last7d = admin ? batchRepo.countByCreatedAtAfter(since7d)
                : batchRepo.countByUserIdAndCreatedAtAfter(userId, since7d);
        long finished = countByStatus7d(admin, userId, since7d, BatchTaskEntity.Status.FINISHED);
        long partial = countByStatus7d(admin, userId, since7d, BatchTaskEntity.Status.PARTIAL);
        long rejected = countByStatus7d(admin, userId, since7d, BatchTaskEntity.Status.REJECTED);
        long denom = finished + partial + rejected;
        Integer rate = denom == 0 ? null : (int) Math.round(finished * 100.0 / denom);
        return new BatchStats(running, last24h, last7d, finished, partial, rejected, rate);
    }

    private long countByStatus7d(boolean admin, Long userId, Instant since7d, BatchTaskEntity.Status status) {
        return admin ? batchRepo.countByStatusAndCreatedAtAfter(status, since7d)
                : batchRepo.countByStatusAndUserIdAndCreatedAtAfter(status, userId, since7d);
    }

    /** DB 按天聚合行（[LocalDate, count]）→ 查找表（cast 的日界由 JDBC 会话时区决定，同系统时区） */
    private static Map<LocalDate, Long> dailyMap(List<Object[]> rows) {
        Map<LocalDate, Long> out = new HashMap<>();
        for (Object[] r : rows) out.put((LocalDate) r[0], ((Number) r[1]).longValue());
        return out;
    }

    /** 近 7 天（含今日）双系列趋势，按系统时区分天 */
    private List<TrendPoint> trend(LocalDate today, Map<LocalDate, Long> sessions,
                                   Map<LocalDate, Long> tasks) {
        List<TrendPoint> out = new ArrayList<>(TREND_DAYS);
        for (int i = TREND_DAYS - 1; i >= 0; i--) {
            LocalDate d = today.minusDays(i);
            out.add(new TrendPoint(d.toString(), sessions.getOrDefault(d, 0L), tasks.getOrDefault(d, 0L)));
        }
        return out;
    }

    private Recent recent(boolean admin, Long userId) {
        PageRequest top = PageRequest.of(0, RECENT_LIMIT);
        List<TerminalSessionEntity> sessions = (admin
                ? sessionRepo.findAllByOrderByStartedAtDesc(top)
                : sessionRepo.findByUserIdOrderByStartedAtDesc(userId, top)).getContent();
        // v0.6.6：任务走 DB 侧 substring 投影（commandText 截 61 字符），不再加载 CLOB
        List<org.webshell.domain.RecentTaskRow> tasks = admin
                ? batchRepo.findRecentTasks(top)
                : batchRepo.findRecentTasksByUserId(userId, top);
        return new Recent(
                sessions.stream().map(s -> new RecentSession(s.getId(), s.getUsername(),
                        s.getHostName(), s.getState(), s.getStartedAt(), s.getEndedAt())).toList(),
                tasks.stream().map(t -> new RecentTask(t.id(), preview(t.command()),
                        t.status().name(), t.username(), t.createdAt(),
                        t.successCount(), t.totalHosts())).toList());
    }

    private static String preview(String s) {
        if (s == null) return "";
        s = s.strip();
        return s.length() <= COMMAND_PREVIEW ? s : s.substring(0, COMMAND_PREVIEW) + "…";
    }
}
