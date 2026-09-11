package org.webshell.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.webshell.domain.CommandEntity;

import java.util.List;

public interface CommandRepo extends JpaRepository<CommandEntity, Long> {
    List<CommandEntity> findBySharedTrueOrderByNameAsc();
    List<CommandEntity> findByOwnerIdOrderByNameAsc(Long ownerId);
    List<CommandEntity> findByOwnerIdOrderByLastUsedAtDesc(Long ownerId);

    /** v0.6 概览：命令库计数（我的 + 共享） */
    long countByOwnerId(Long ownerId);

    long countBySharedTrue();

    /** v0.6.3：使用计数原子自增——此前的 findById→set→save 读-改-写在并发使用时丢失更新。
     *  时间戳经参数传入：JPQL 的 CURRENT_TIMESTAMP 是 java.sql.Timestamp，无法赋给 Instant 字段 */
    @Modifying
    @Query("update CommandEntity c set c.useCount = c.useCount + 1, c.lastUsedAt = :now where c.id = :id")
    int incrementUse(@Param("id") Long id, @Param("now") java.time.Instant now);
}
