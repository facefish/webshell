package org.webshell.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "users")
public class UserEntity {

    public enum Role { ADMIN, USER }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String username;

    @Column(nullable = false)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Role role = Role.USER;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    // ---------- F8 双因子认证（TOTP） ----------
    // 密钥 AES-256-GCM 加密存储（S14）；恢复码仅存 SHA-256 哈希的 JSON 数组

    @Column(name = "totp_secret_cipher")
    private byte[] totpSecretCipher;

    @Column(name = "totp_nonce")
    private byte[] totpNonce;

    // columnDefinition 带 default：ddl-auto=update 对存量行加 NOT NULL 列时需要默认值
    @Column(name = "totp_enabled", nullable = false, columnDefinition = "boolean default false not null")
    private boolean totpEnabled = false;

    // 10 × SHA-256 十六进制（64 字符）的 JSON 数组 ≈ 700 字符，需显式放宽
    @Column(name = "recovery_codes", length = 2048)
    private String recoveryCodes;

    @Column(name = "totp_enrolled_at")
    private Instant totpEnrolledAt;

    /** v0.6.8：凭证纪元——任何改密路径写当前时刻；会话上记录登录时的值，
     *  AccountCheckFilter 对比不一致即踢会话（改密后其他在线会话失效）。 */
    @Column(name = "pwd_changed_at")
    private Instant pwdChangedAt;

    /** v0.7：已消费的最大 TOTP 步进（重放防护）。仅经 UserRepo.advanceTotpStep 原子推进，
     *  同码/旧码二次提交条件更新命中 0 行即拒绝。跨 disable/re-enable 保留——
     *  清空会重新打开"关 2FA 的码再用于开 2FA"的重放窗。 */
    @Column(name = "last_totp_step")
    private Long lastTotpStep;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public Role getRole() { return role; }
    public void setRole(Role role) { this.role = role; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public byte[] getTotpSecretCipher() { return totpSecretCipher; }
    public void setTotpSecretCipher(byte[] v) { this.totpSecretCipher = v; }
    public byte[] getTotpNonce() { return totpNonce; }
    public void setTotpNonce(byte[] v) { this.totpNonce = v; }
    public boolean isTotpEnabled() { return totpEnabled; }
    public void setTotpEnabled(boolean v) { this.totpEnabled = v; }
    public String getRecoveryCodes() { return recoveryCodes; }
    public void setRecoveryCodes(String v) { this.recoveryCodes = v; }
    public Instant getTotpEnrolledAt() { return totpEnrolledAt; }
    public void setTotpEnrolledAt(Instant v) { this.totpEnrolledAt = v; }
    public Instant getPwdChangedAt() { return pwdChangedAt; }
    public void setPwdChangedAt(Instant v) { this.pwdChangedAt = v; }
    public Long getLastTotpStep() { return lastTotpStep; }
    public void setLastTotpStep(Long v) { this.lastTotpStep = v; }
}
