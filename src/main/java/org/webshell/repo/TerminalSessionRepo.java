package org.webshell.repo;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.webshell.domain.TerminalSessionEntity;

public interface TerminalSessionRepo
        extends JpaRepository<TerminalSessionEntity, Long>, JpaSpecificationExecutor<TerminalSessionEntity> {
    Page<TerminalSessionEntity> findAllByOrderByStartedAtDesc(Pageable p);
}
