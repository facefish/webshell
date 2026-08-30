package org.webshell.repo;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.webshell.domain.AuditLogEntity;

import java.time.Instant;
import java.util.List;

public interface AuditLogRepo extends JpaRepository<AuditLogEntity, Long> {
    Page<AuditLogEntity> findAllByOrderByCreatedAtDesc(Pageable p);
    List<AuditLogEntity> findByCreatedAtBefore(Instant t);
}
