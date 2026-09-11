package org.webshell.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.webshell.domain.BatchResultPreview;
import org.webshell.domain.BatchTaskResultEntity;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface BatchTaskResultRepo extends JpaRepository<BatchTaskResultEntity, Long> {
    List<BatchTaskResultEntity> findByTaskIdOrderByIdAsc(Long taskId);
    List<BatchTaskResultEntity> findByTaskIdAndHostIdIn(Long taskId, List<Long> hostIds);

    /**
     * v0.6.1 详情轮询投影：stdout/stderr 由 DB 侧 SUBSTRING/LENGTH 裁剪，
     * 不再把单主机上限 1MB 的 LOB 全文加载进内存（空输出列投影为 null）。
     */
    @Query("select new org.webshell.domain.BatchResultPreview(r.id, r.hostId, r.hostName, r.hostEndpoint, "
            + "r.status, r.exitCode, r.durationMs, r.errorMsg, "
            + "substring(r.stdout, 1, :previewChars), length(r.stdout), "
            + "substring(r.stderr, 1, :previewChars), length(r.stderr)) "
            + "from BatchTaskResultEntity r where r.taskId = :taskId order by r.id asc")
    List<BatchResultPreview> findPreviewsByTaskId(@Param("taskId") Long taskId,
                                                  @Param("previewChars") int previewChars);

    /** v0.6.1 重跑只需主机 id，不再经实体加载 LOB */
    @Query("select distinct r.hostId from BatchTaskResultEntity r where r.taskId = :taskId")
    List<Long> findHostIdsByTaskId(@Param("taskId") Long taskId);

    /** v0.6.1 任务收尾只需状态计数，不再经实体加载 LOB */
    @Query("select r.status from BatchTaskResultEntity r where r.taskId = :taskId")
    List<BatchTaskResultEntity.Status> findStatusesByTaskId(@Param("taskId") Long taskId);
    /** 单结果全文（v0.3.3 按需加载）：task_id 约束防止跨任务读取 */
    Optional<BatchTaskResultEntity> findByTaskIdAndId(Long taskId, Long id);
    /** v0.5.1：按任务 id 集单语句批删（清理路径不再逐任务读出结果行再删） */
    @Modifying
    @Query("delete from BatchTaskResultEntity r where r.taskId in :taskIds")
    int deleteByTaskIdIn(@Param("taskIds") Collection<Long> taskIds);

    /** v0.5.3：服务重启遗留任务的结果行批修正——PENDING/RUNNING 改为 FAILED，不再以假"执行中"展示 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update BatchTaskResultEntity r set r.status = org.webshell.domain.BatchTaskResultEntity$Status.FAILED, "
            + "r.errorMsg = :errorMsg where r.taskId in :taskIds "
            + "and r.status in (org.webshell.domain.BatchTaskResultEntity$Status.PENDING, org.webshell.domain.BatchTaskResultEntity$Status.RUNNING)")
    int failPendingByTaskIds(@Param("taskIds") Collection<Long> taskIds, @Param("errorMsg") String errorMsg);
}
