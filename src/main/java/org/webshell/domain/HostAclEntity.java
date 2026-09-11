package org.webshell.domain;

import jakarta.persistence.*;

@Entity
@Table(name = "host_acl",
        uniqueConstraints = @UniqueConstraint(columnNames = {"host_id", "user_id"}),
        // v0.6.3：唯一约束生成的索引以 host_id 前导，按用户反查 ACL（exists/findByUserId）用不上
        indexes = @Index(name = "idx_acl_user", columnList = "user_id"))
public class HostAclEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "host_id", nullable = false)
    private Long hostId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getHostId() { return hostId; }
    public void setHostId(Long hostId) { this.hostId = hostId; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
}
