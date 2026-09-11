package org.webshell.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.webshell.domain.AuditLogEntity;

import java.time.Instant;
import java.util.List;

public interface AuditLogRepo extends JpaRepository<AuditLogEntity, Long>, JpaSpecificationExecutor<AuditLogEntity> {
    List<AuditLogEntity> findByCreatedAtBefore(Instant t);

    /** v0.6.9：超期行 id 投影（分页）——审计清理按 id 分批删，替代单条无界 DELETE
     *  （默认永久保留，运营一年后首次开启保留策略时不再单事务删数百万行） */
    @Query("select a.id from AuditLogEntity a where a.createdAt < :t")
    List<Long> findIdsBefore(@Param("t") Instant t, org.springframework.data.domain.Pageable pageable);
}
