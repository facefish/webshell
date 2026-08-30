package org.webshell.repo;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.webshell.domain.HostEntity;

public interface HostRepo extends JpaRepository<HostEntity, Long>, JpaSpecificationExecutor<HostEntity> {
    Page<HostEntity> findByNameContainingIgnoreCase(String q, Pageable p);
}
