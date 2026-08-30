package org.webshell.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.webshell.domain.AuditLogEntity;
import org.webshell.repo.AuditLogRepo;
import org.webshell.security.AppUserDetails;

import java.time.Instant;

/** 审计日志（F4.5/F5.5/S7）：共享命令变更、录制关闭主机、批量任务创建等事件。 */
@Service
public class AuditService {

    private final AuditLogRepo repo;

    public AuditService(AuditLogRepo repo) {
        this.repo = repo;
    }

    public void log(AppUserDetails user, String action, String detail) {
        AuditLogEntity e = new AuditLogEntity();
        e.setUserId(user == null ? null : user.getId());
        e.setUsername(user == null ? "-" : user.getUsername());
        e.setAction(action);
        e.setDetail(detail == null ? "" : (detail.length() > 1900 ? detail.substring(0, 1900) + "..." : detail));
        repo.save(e);
    }

    @Transactional
    public int cleanup(Instant before) {
        var stale = repo.findByCreatedAtBefore(before);
        if (stale.isEmpty()) return 0;
        repo.deleteAllByIdInBatch(stale.stream().map(AuditLogEntity::getId).toList());
        return stale.size();
    }
}
