package org.webshell.domain;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "hosts", indexes = {
        // v0.6.3：CSV 导入判重键（地址+端口+用户名）逐行查询，此前全表无索引
        @Index(name = "idx_hosts_endpoint", columnList = "hostname, port, ssh_username"),
        // v0.6.3：listVisible 非 ADMIN 走 findByOwnerIdOrIdIn（SQL 层属主过滤）
        @Index(name = "idx_hosts_owner", columnList = "owner_id")
})
public class HostEntity {

    public enum AuthType { PASSWORD, KEY }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(nullable = false, length = 255)
    private String hostname;

    @Column(nullable = false)
    private int port = 22;

    @Column(name = "ssh_username", nullable = false, length = 64)
    private String sshUsername;

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_type", nullable = false, length = 16)
    private AuthType authType = AuthType.PASSWORD;

    /** AES-256-GCM 密文（密码或私钥 PEM+passphrase 封装，见 CredentialRecord），Base64 存储 */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "secret_cipher", nullable = false)
    private String secretCipher;

    @Column(name = "secret_nonce", nullable = false, length = 64)
    private String secretNonce;

    /** TOFU 记录的公钥指纹（SHA256:xxx），首次连接成功后写入 */
    @Column(name = "host_key_fingerprint", length = 128)
    private String hostKeyFingerprint;

    @Column(name = "allow_recording", nullable = false)
    private boolean allowRecording = true;

    @Column(name = "owner_id", nullable = false)
    private Long ownerId;

    @Column(name = "group_name", length = 64)
    private String groupName = "";

    @Column(length = 512)
    private String remark = "";

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    /** 最近一次连通性巡检时间（F10.3）；NULL = 从未巡检 */
    @Column(name = "last_check_at")
    private Instant lastCheckAt;

    /** 巡检结果：UP | DOWN（F10.3） */
    @Column(name = "last_check_status", length = 8)
    private String lastCheckStatus;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getHostname() { return hostname; }
    public void setHostname(String hostname) { this.hostname = hostname; }
    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }
    public String getSshUsername() { return sshUsername; }
    public void setSshUsername(String v) { this.sshUsername = v; }
    public AuthType getAuthType() { return authType; }
    public void setAuthType(AuthType authType) { this.authType = authType; }
    public String getSecretCipher() { return secretCipher; }
    public void setSecretCipher(String v) { this.secretCipher = v; }
    public String getSecretNonce() { return secretNonce; }
    public void setSecretNonce(String v) { this.secretNonce = v; }
    public String getHostKeyFingerprint() { return hostKeyFingerprint; }
    public void setHostKeyFingerprint(String v) { this.hostKeyFingerprint = v; }
    public boolean isAllowRecording() { return allowRecording; }
    public void setAllowRecording(boolean v) { this.allowRecording = v; }
    public Long getOwnerId() { return ownerId; }
    public void setOwnerId(Long v) { this.ownerId = v; }
    public String getGroupName() { return groupName; }
    public void setGroupName(String v) { this.groupName = v; }
    public String getRemark() { return remark; }
    public void setRemark(String v) { this.remark = v; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant v) { this.createdAt = v; }
    public Instant getLastCheckAt() { return lastCheckAt; }
    public void setLastCheckAt(Instant v) { this.lastCheckAt = v; }
    public String getLastCheckStatus() { return lastCheckStatus; }
    public void setLastCheckStatus(String v) { this.lastCheckStatus = v; }
}
