package org.webshell.service;

import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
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

    /**
     * 审计日志导出过滤（F12.1）：用户名包含（忽略大小写）+ 创建时间范围，
     * 条件下推到 SQL——此前"先取最新 5 万行再内存过滤"会静默丢失更早的匹配行。
     */
    public static Specification<AuditLogEntity> auditLogSpec(String user, Instant from, Instant to) {
        return auditLogSpec(user, from, to, null);
    }

    /**
     * v0.5.1：userId 非空时按属主精确过滤——非 ADMIN 的操作日志列表只返回本人数据
     * （最小权限，S 系列"审计内容限制访问权限"）。userId = null（ADMIN）不限。
     */
    /**
     * v0.6.3：LIKE 输入转义——用户在过滤框输入 % / _ / \ 时此前被当作通配符
     * （如输入 %% 会匹配所有行，过滤语义错误）。配合 ESCAPE '\\' 使用。
     */
    public static String escapeLike(String input) {
        if (input == null) return null;
        return input.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** 包含匹配（忽略大小写，输入已转义通配符） */
    static String likeContains(String input) {
        return "%" + escapeLike(input.toLowerCase()) + "%";
    }

    public static Specification<AuditLogEntity> auditLogSpec(String user, Instant from, Instant to, Long userId) {
        return (root, q, cb) -> {
            var ps = new java.util.ArrayList<jakarta.persistence.criteria.Predicate>();
            if (userId != null) ps.add(cb.equal(root.get("userId"), userId));
            if (user != null && !user.isBlank()) {
                ps.add(cb.like(cb.lower(root.get("username")), likeContains(user), '\\'));
            }
            if (from != null) ps.add(cb.greaterThanOrEqualTo(root.get("createdAt"), from));
            if (to != null) ps.add(cb.lessThanOrEqualTo(root.get("createdAt"), to));
            return cb.and(ps.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
    }

    public void log(AppUserDetails user, String action, String detail) {
        AuditLogEntity e = new AuditLogEntity();
        e.setUserId(user == null ? null : user.getId());
        e.setUsername(user == null ? "-" : user.getUsername());
        e.setAction(action);
        e.setDetail(detail == null ? "" : (detail.length() > 1900 ? detail.substring(0, 1900) + "..." : detail));
        repo.save(e);
    }

    /** v0.6.9：分批删除的单批行数（审计行无关联文件，批可略大于会话清理的 500） */
    private static final int CLEANUP_BATCH = 1000;

    /**
     * 超期日志按 id 分批删除（v0.6.9，对齐 RetentionService.purgeSessions 模式）。
     * 原先单条无界 DELETE：audit-log-days 默认 0（永久保留），运营一年后首次开启
     * 保留策略即单事务删数百万行（H2 锁与 undo 压力）。按 id 排序分页保证已删行
     * 不会在下一批重现。每批独立提交（无方法级事务），中断可从断点续删。
     */
    public int cleanup(Instant before) {
        int total = 0;
        while (true) {
            java.util.List<Long> ids = repo.findIdsBefore(before,
                    org.springframework.data.domain.PageRequest.of(0, CLEANUP_BATCH,
                            org.springframework.data.domain.Sort.by("id")));
            if (ids.isEmpty()) break;
            repo.deleteAllByIdInBatch(ids);
            total += ids.size();
        }
        return total;
    }
}
