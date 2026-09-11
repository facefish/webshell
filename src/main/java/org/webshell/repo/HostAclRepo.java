package org.webshell.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.webshell.domain.HostAclEntity;

import java.util.Collection;
import java.util.List;

public interface HostAclRepo extends JpaRepository<HostAclEntity, Long> {
    List<HostAclEntity> findByHostId(Long hostId);
    List<HostAclEntity> findByUserId(Long userId);
    /** v0.5.1：主机列表一次取回全部 ACL（修复逐台 findByHostId 的 N+1） */
    List<HostAclEntity> findByHostIdIn(Collection<Long> hostIds);
    /** v0.6.3：单台主机的授权判定用 exists 探测，不再整表加载该用户的 ACL
     *  （getVisibleHost 在批量创建等路径被逐台调用，此前是 N 次全量查询） */
    boolean existsByUserIdAndHostId(Long userId, Long hostId);
    void deleteByHostId(Long hostId);
}
