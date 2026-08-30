package org.webshell.repo;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.webshell.domain.BatchTaskEntity;

import java.time.Instant;
import java.util.List;

public interface BatchTaskRepo
        extends JpaRepository<BatchTaskEntity, Long>, JpaSpecificationExecutor<BatchTaskEntity> {
    Page<BatchTaskEntity> findAllByOrderByCreatedAtDesc(Pageable p);
    List<BatchTaskEntity> findByStatusAndCreatedAtBefore(BatchTaskEntity.Status status, Instant t);
}
