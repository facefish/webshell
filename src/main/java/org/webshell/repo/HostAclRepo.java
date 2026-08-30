package org.webshell.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.webshell.domain.HostAclEntity;

import java.util.List;

public interface HostAclRepo extends JpaRepository<HostAclEntity, Long> {
    List<HostAclEntity> findByHostId(Long hostId);
    List<HostAclEntity> findByUserId(Long userId);
    void deleteByHostId(Long hostId);
}
