package org.webshell.repo;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.webshell.domain.HostEntity;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface HostRepo extends JpaRepository<HostEntity, Long>, JpaSpecificationExecutor<HostEntity> {
    Page<HostEntity> findByNameContainingIgnoreCase(String q, Pageable p);

    /** v0.6.6：清单导出投影（仅 7 个导出列）——导出 CSV 不含凭据（S18），不必整表加载
     *  secret_cipher LOB（与 v0.6.3 修复 listVisible 时指出的问题同类）。 */
    @org.springframework.data.jpa.repository.Query(
            "select new org.webshell.domain.HostExportRow(h.name, h.hostname, h.port, h.sshUsername, "
                    + "h.authType, h.groupName, h.remark) from HostEntity h order by h.id")
    java.util.List<org.webshell.domain.HostExportRow> findAllForExport();

    /** v0.6.6：分组健康聚合（分组×巡检状态一行）——仪表盘 hostStats 只需要这两列，
     *  此前经 listVisible 加载完整实体（含凭据 LOB）再内存计数，且仪表盘 60s 自动刷新。 */
    @org.springframework.data.jpa.repository.Query(
            "select new org.webshell.domain.GroupHealthRow(h.groupName, h.lastCheckStatus, count(h)) "
                    + "from HostEntity h group by h.groupName, h.lastCheckStatus")
    java.util.List<org.webshell.domain.GroupHealthRow> groupHealthAll();

    /** v0.6.6：非 ADMIN（仅自有主机，无 ACL 授权）的分组健康聚合 */
    @org.springframework.data.jpa.repository.Query(
            "select new org.webshell.domain.GroupHealthRow(h.groupName, h.lastCheckStatus, count(h)) "
                    + "from HostEntity h where h.ownerId = :ownerId group by h.groupName, h.lastCheckStatus")
    java.util.List<org.webshell.domain.GroupHealthRow> groupHealthByOwnerId(
            @org.springframework.data.repository.query.Param("ownerId") Long ownerId);

    /** v0.6.6：非 ADMIN（自有或被 ACL 授权）的分组健康聚合 */
    @org.springframework.data.jpa.repository.Query(
            "select new org.webshell.domain.GroupHealthRow(h.groupName, h.lastCheckStatus, count(h)) "
                    + "from HostEntity h where h.ownerId = :ownerId or h.id in :ids "
                    + "group by h.groupName, h.lastCheckStatus")
    java.util.List<org.webshell.domain.GroupHealthRow> groupHealthByOwnerIdOrIdIn(
            @org.springframework.data.repository.query.Param("ownerId") Long ownerId,
            @org.springframework.data.repository.query.Param("ids") Collection<Long> ids);

    /** 导入 upsert 的重复判定键（F10.2，主机名/用户名忽略大小写）。
     *  v0.6.1：List 而非 Optional——库内允许同键主机（无唯一约束），多条命中时
     *  由导入逻辑报行级错误，而非抛 IncorrectResultSizeDataAccessException 变 500 */
    List<HostEntity> findAllByHostnameAndPortAndSshUsernameAllIgnoreCase(String hostname, int port, String sshUsername);

    /** v0.6.3：非 ADMIN 可见主机（自有或被 ACL 授权）SQL 层过滤——
     *  此前 findAll() 全表读入再内存过滤，连带加载所有不可见主机的凭据密文 LOB */
    List<HostEntity> findByOwnerIdOrIdIn(Long ownerId, Collection<Long> ids);

    List<HostEntity> findByOwnerId(Long ownerId);

    /** 投影列片段（v0.6.7）：hasCredential 由 SQL 计算为布尔，密文长度/内容不出库 */
    String LIST_ROW_SELECT =
            "select new org.webshell.domain.HostListRow(h.id, h.name, h.hostname, h.port, h.sshUsername, "
                    + "h.authType, h.allowRecording, h.groupName, h.remark, h.hostKeyFingerprint, "
                    + "case when length(h.secretCipher) > 0 then true else false end, "
                    + "h.lastCheckStatus, h.lastCheckAt, h.ownerId) from HostEntity h";

    /** v0.6.7：主机列表投影（ADMIN 全量）——列表响应只需要 14 列，
     *  不再经 listVisible 加载 secret_cipher/secret_nonce LOB */
    @org.springframework.data.jpa.repository.Query(LIST_ROW_SELECT + " order by h.id")
    java.util.List<org.webshell.domain.HostListRow> listRowsAll();

    /** v0.6.7：主机列表投影（非 ADMIN，仅自有主机） */
    @org.springframework.data.jpa.repository.Query(LIST_ROW_SELECT
            + " where h.ownerId = :ownerId order by h.id")
    java.util.List<org.webshell.domain.HostListRow> listRowsByOwnerId(
            @org.springframework.data.repository.query.Param("ownerId") Long ownerId);

    /** v0.6.7：主机列表投影（非 ADMIN，自有或被 ACL 授权；空授权集由调用方走单条件查询） */
    @org.springframework.data.jpa.repository.Query(LIST_ROW_SELECT
            + " where h.ownerId = :ownerId or h.id in :ids order by h.id")
    java.util.List<org.webshell.domain.HostListRow> listRowsByOwnerIdOrIdIn(
            @org.springframework.data.repository.query.Param("ownerId") Long ownerId,
            @org.springframework.data.repository.query.Param("ids") Collection<Long> ids);

    /** v0.6.6：巡检结果单语句回填（只写 last_check 两列）——替代 findById+save 全列回写 */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query(
            "update HostEntity h set h.lastCheckAt = :at, h.lastCheckStatus = :status where h.id = :id")
    int updateCheckStatus(@org.springframework.data.repository.query.Param("id") Long id,
                          @org.springframework.data.repository.query.Param("at") java.time.Instant at,
                          @org.springframework.data.repository.query.Param("status") String status);
}
