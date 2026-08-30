package org.webshell.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "terminal_sessions")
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
}
