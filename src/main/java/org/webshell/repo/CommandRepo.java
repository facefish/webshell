package org.webshell.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.webshell.domain.CommandEntity;

import java.util.List;

public interface CommandRepo extends JpaRepository<CommandEntity, Long> {
    List<CommandEntity> findBySharedTrueOrderByNameAsc();
    List<CommandEntity> findByOwnerIdOrderByNameAsc(Long ownerId);
    List<CommandEntity> findByOwnerIdOrderByLastUsedAtDesc(Long ownerId);
}
