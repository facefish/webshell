package org.webshell.domain;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "audit_logs", indexes = {
        @Index(name = "idx_audit_created_at", columnList = "created_at"),
        // v0.6.3：非 ADMIN 的日志查询固定带 user_id 过滤 + created_at 排序（v0.5.1 最小权限），
        // 且该表默认永久保留（retention.audit-log-days: 0），缺此索引时为全表扫
        @Index(name = "idx_audit_user_created", columnList = "user_id, created_at")
})
public class AuditLogEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id")
    private Long userId;

    @Column(name = "username", length = 64)
    private String username;

    @Column(nullable = false, length = 64)
    private String action;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 2000)
    private String detail = "";

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getUserId() { return userId; }
    public void setUserId(Long v) { this.userId = v; }
    public String getUsername() { return username; }
    public void setUsername(String v) { this.username = v; }
    public String getAction() { return action; }
    public void setAction(String v) { this.action = v; }
    public String getDetail() { return detail; }
    public void setDetail(String v) { this.detail = v; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant v) { this.createdAt = v; }
}
