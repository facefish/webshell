package org.webshell.repo;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.webshell.domain.SessionPurgeRow;
import org.webshell.domain.TerminalSessionEntity;

import java.time.Instant;
import java.util.List;

public interface TerminalSessionRepo
        extends JpaRepository<TerminalSessionEntity, Long>, JpaSpecificationExecutor<TerminalSessionEntity> {
    Page<TerminalSessionEntity> findAllByOrderByStartedAtDesc(Pageable p);
    List<TerminalSessionEntity> findByUserIdAndStateOrderByIdDesc(Long userId, String state);
    /** 保留清理：已结束且结束时间早于阈值的会话（ACTIVE/PARKED 不受影响）。
     *  v0.6.8：改投影 + Pageable 分批——原先无分页全量加载整实体，长期运行积压后一次载入大量行。 */
    @Query("select new org.webshell.domain.SessionPurgeRow(s.id, s.recordingPath) "
            + "from TerminalSessionEntity s where s.state = :state and s.endedAt < :endedBefore")
    List<SessionPurgeRow> findPurgeRows(@Param("state") String state,
                                        @Param("endedBefore") Instant endedBefore, Pageable pageable);
    /** v0.5.1：启动修正——CommandLineRunner 执行时进程内尚无 WS 连接，库里 ACTIVE/PARKED 行必为崩溃遗留 */
    List<TerminalSessionEntity> findByStateIn(List<String> states);

    // ---------- v0.6 概览（只读聚合） ----------

    long countByState(String state);

    long countByStateAndUserId(String state, Long userId);

    /** v0.6.9：24h 内结束的 CLOSED 会话计数（原先从 7 天逐行列表顺带过滤，语义上更准——
     *  早于 7 天窗口开始、近 24h 内结束的会话现在也计入） */
    long countByStateAndEndedAtAfter(String state, Instant endedAfter);

    long countByStateAndEndedAtAfterAndUserId(String state, Instant endedAfter, Long userId);

    /**
     * v0.6.9：近 N 天会话按天计数（GROUP BY 下推，一天 ≤7 行）。原先逐行投影回 Java 分桶，
     * 5 万行会话即每次仪表盘 60s 刷新物化 5 万行。cast(Instant as LocalDate) 的日界由
     * JDBC 会话时区（= JVM 默认）决定，与原先 LocalDate.ofInstant(…, systemDefault) 一致。
     */
    @Query("select cast(s.startedAt as LocalDate), count(s) from TerminalSessionEntity s "
            + "where s.startedAt > :t group by cast(s.startedAt as LocalDate)")
    List<Object[]> countDailySince(@Param("t") Instant t);

    @Query("select cast(s.startedAt as LocalDate), count(s) from TerminalSessionEntity s "
            + "where s.userId = :userId and s.startedAt > :t group by cast(s.startedAt as LocalDate)")
    List<Object[]> countDailyByUserIdSince(@Param("userId") Long userId, @Param("t") Instant t);

    Page<TerminalSessionEntity> findByUserIdOrderByStartedAtDesc(Long userId, Pageable p);
}
