package org.webshell.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "terminal_sessions", indexes = {
        @Index(name = "idx_ts_started_at", columnList = "started_at"),
        @Index(name = "idx_ts_state", columnList = "state"),
        @Index(name = "idx_ts_user_state", columnList = "user_id, state"),
        // v0.6.3：会话列表最高频查询是 user_id = ? + ORDER BY started_at DESC 分页，
        // (user_id,state) 前导列匹配不上该排序
        @Index(name = "idx_ts_user_started", columnList = "user_id, started_at")
})
public class TerminalSessionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "username", nullable = false, length = 64)
    private String username;

    @Column(name = "host_id", nullable = false)
    private Long hostId;

    @Column(name = "host_name", nullable = false, length = 128)
    private String hostName;

    @Column(name = "client_ip", length = 64)
    private String clientIp;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt = Instant.now();

    @Column(name = "ended_at")
    private Instant endedAt;

    @Column(name = "end_reason", length = 64)
    private String endReason;

    @Column(name = "recording_path", length = 512)
    private String recordingPath;

    // ---------- F9 会话暂留 ----------

    /** ACTIVE | PARKED | CLOSED（带 default：存量表加 NOT NULL 列需要默认值） */
    @Column(nullable = false, length = 16, columnDefinition = "varchar(16) default 'ACTIVE' not null")
    private String state = "ACTIVE";

    @Column(name = "parked_until")
    private Instant parkedUntil;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getUserId() { return userId; }
    public void setUserId(Long v) { this.userId = v; }
    public String getUsername() { return username; }
    public void setUsername(String v) { this.username = v; }
    public Long getHostId() { return hostId; }
    public void setHostId(Long v) { this.hostId = v; }
    public String getHostName() { return hostName; }
    public void setHostName(String v) { this.hostName = v; }
    public String getClientIp() { return clientIp; }
    public void setClientIp(String v) { this.clientIp = v; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant v) { this.startedAt = v; }
    public Instant getEndedAt() { return endedAt; }
    public void setEndedAt(Instant v) { this.endedAt = v; }
    public String getEndReason() { return endReason; }
    public void setEndReason(String v) { this.endReason = v; }
    public String getRecordingPath() { return recordingPath; }
    public void setRecordingPath(String v) { this.recordingPath = v; }
    public String getState() { return state; }
    public void setState(String v) { this.state = v; }
    public Instant getParkedUntil() { return parkedUntil; }
    public void setParkedUntil(Instant v) { this.parkedUntil = v; }
}
