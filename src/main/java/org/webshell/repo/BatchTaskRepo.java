package org.webshell.repo;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.webshell.domain.BatchTaskEntity;

import java.time.Instant;
import java.util.List;

public interface BatchTaskRepo
        extends JpaRepository<BatchTaskEntity, Long>, JpaSpecificationExecutor<BatchTaskEntity> {
    Page<BatchTaskEntity> findAllByOrderByCreatedAtDesc(Pageable p);

    /** v0.6.5：过期清理只取 id——原先整实体读入（连带 commandText/variablesJson LOB）
     *  仅为拿 id 列表，长期运行后每次清理白加载大量 LOB */
    @org.springframework.data.jpa.repository.Query(
            "select t.id from BatchTaskEntity t where t.status = :status and t.createdAt < :t")
    List<Long> findIdsByStatusAndCreatedAtBefore(BatchTaskEntity.Status status, Instant t);

    /** v0.6.8：服务重启/清理遗留的 RUNNING 任务批量改判 PARTIAL（id 投影配套的批量 UPDATE，
     *  不再逐实体加载 LOB 后 save）。@Modifying 批量更新绕过持久化上下文，调用方随后
     *  重读行时需注意（本方法只用于启动/定时清理路径，无后续复用）。 */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @org.springframework.data.jpa.repository.Query(
            "update BatchTaskEntity t set t.status = :status, t.finishedAt = :finishedAt where t.id in :ids")
    int markByIds(@org.springframework.data.repository.query.Param("ids") List<Long> ids,
                  @org.springframework.data.repository.query.Param("status") BatchTaskEntity.Status status,
                  @org.springframework.data.repository.query.Param("finishedAt") Instant finishedAt);

    /** v0.8（F12）：取消请求落库（单句 UPDATE；运行期行为真值在 BatchService 内存集合） */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @org.springframework.data.jpa.repository.Query(
            "update BatchTaskEntity t set t.cancelRequested = true where t.id = :id")
    int markCancelRequested(@org.springframework.data.repository.query.Param("id") Long id);

    // ---------- v0.6 概览（只读聚合） ----------

    long countByStatus(BatchTaskEntity.Status status);

    long countByStatusAndUserId(BatchTaskEntity.Status status, Long userId);

    /** v0.6.9：窗口计数（原先从 7 天逐行列表顺带统计） */
    long countByCreatedAtAfter(Instant t);

    long countByUserIdAndCreatedAtAfter(Long userId, Instant t);

    long countByStatusAndCreatedAtAfter(BatchTaskEntity.Status status, Instant t);

    long countByStatusAndUserIdAndCreatedAtAfter(BatchTaskEntity.Status status, Long userId, Instant t);

    /** v0.6.9：近 N 天任务按天计数（GROUP BY 下推，一天 ≤7 行；原先逐行投影回 Java 分桶） */
    @Query("select cast(t.createdAt as LocalDate), count(t) from BatchTaskEntity t "
            + "where t.createdAt > :t group by cast(t.createdAt as LocalDate)")
    List<Object[]> countDailySince(@Param("t") Instant t);

    @Query("select cast(t.createdAt as LocalDate), count(t) from BatchTaskEntity t "
            + "where t.userId = :userId and t.createdAt > :t group by cast(t.createdAt as LocalDate)")
    List<Object[]> countDailyByUserIdSince(@Param("userId") Long userId, @Param("t") Instant t);

    Page<BatchTaskEntity> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable p);

    /** v0.6.6 仪表盘"最近任务"投影：commandText 由 DB 侧 substring 截 61 字符（服务端再裁
     *  60 + 省略号），不再为 Top5 预览加载整段 CLOB（仪表盘 60s 自动刷新的常驻查询） */
    @org.springframework.data.jpa.repository.Query(
            "select new org.webshell.domain.RecentTaskRow(t.id, substring(t.commandText, 1, 61), "
                    + "t.status, t.username, t.createdAt, t.successCount, t.totalHosts) "
                    + "from BatchTaskEntity t order by t.createdAt desc")
    List<org.webshell.domain.RecentTaskRow> findRecentTasks(Pageable p);

    /** v0.6.6：非 ADMIN 的"最近任务"投影（仅本人） */
    @org.springframework.data.jpa.repository.Query(
            "select new org.webshell.domain.RecentTaskRow(t.id, substring(t.commandText, 1, 61), "
                    + "t.status, t.username, t.createdAt, t.successCount, t.totalHosts) "
                    + "from BatchTaskEntity t where t.userId = :userId order by t.createdAt desc")
    List<org.webshell.domain.RecentTaskRow> findRecentTasksByUserId(
            @org.springframework.data.repository.query.Param("userId") Long userId, Pageable p);

    // ---------- v0.6.9 历史列表投影（ADMIN / 本人 × 全部 / 状态过滤，共 4 个显式变体，
    //  避免 :status is null OR 模式在 PostgreSQL 上的枚举空参类型推断问题） ----------

    @org.springframework.data.jpa.repository.Query(
            value = "select new org.webshell.domain.BatchListRow(t.id, substring(t.commandText, 1, 121), "
                    + "t.status, t.username, t.createdAt, t.finishedAt, t.totalHosts, "
                    + "t.successCount, t.failedCount, t.timeoutCount, t.cancelledCount) "
                    + "from BatchTaskEntity t order by t.createdAt desc",
            countQuery = "select count(t) from BatchTaskEntity t")
    Page<org.webshell.domain.BatchListRow> findListRows(Pageable p);

    @org.springframework.data.jpa.repository.Query(
            value = "select new org.webshell.domain.BatchListRow(t.id, substring(t.commandText, 1, 121), "
                    + "t.status, t.username, t.createdAt, t.finishedAt, t.totalHosts, "
                    + "t.successCount, t.failedCount, t.timeoutCount, t.cancelledCount) "
                    + "from BatchTaskEntity t where t.userId = :userId order by t.createdAt desc",
            countQuery = "select count(t) from BatchTaskEntity t where t.userId = :userId")
    Page<org.webshell.domain.BatchListRow> findListRowsByUserId(
            @org.springframework.data.repository.query.Param("userId") Long userId, Pageable p);

    @org.springframework.data.jpa.repository.Query(
            value = "select new org.webshell.domain.BatchListRow(t.id, substring(t.commandText, 1, 121), "
                    + "t.status, t.username, t.createdAt, t.finishedAt, t.totalHosts, "
                    + "t.successCount, t.failedCount, t.timeoutCount, t.cancelledCount) "
                    + "from BatchTaskEntity t where t.status = :status order by t.createdAt desc",
            countQuery = "select count(t) from BatchTaskEntity t where t.status = :status")
    Page<org.webshell.domain.BatchListRow> findListRowsByStatus(
            @org.springframework.data.repository.query.Param("status") BatchTaskEntity.Status status, Pageable p);

    @org.springframework.data.jpa.repository.Query(
            value = "select new org.webshell.domain.BatchListRow(t.id, substring(t.commandText, 1, 121), "
                    + "t.status, t.username, t.createdAt, t.finishedAt, t.totalHosts, "
                    + "t.successCount, t.failedCount, t.timeoutCount, t.cancelledCount) "
                    + "from BatchTaskEntity t where t.userId = :userId and t.status = :status order by t.createdAt desc",
            countQuery = "select count(t) from BatchTaskEntity t where t.userId = :userId and t.status = :status")
    Page<org.webshell.domain.BatchListRow> findListRowsByUserIdAndStatus(
            @org.springframework.data.repository.query.Param("userId") Long userId,
            @org.springframework.data.repository.query.Param("status") BatchTaskEntity.Status status, Pageable p);
}
