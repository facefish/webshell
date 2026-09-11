package org.webshell.domain;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "batch_task_results", indexes = {
        @Index(name = "idx_btr_task", columnList = "task_id")
})
public class BatchTaskResultEntity {

    /** v0.8（F12）：CANCELLED = 任务取消时未开始（排队中被短路）或执行中被中止（关闭 exec 通道） */
    public enum Status { PENDING, RUNNING, SUCCESS, FAILED, TIMEOUT, CANCELLED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "host_id", nullable = false)
    private Long hostId;

    /** 主机可能被删除，展示用快照 */
    @Column(name = "host_name", nullable = false, length = 128)
    private String hostName;

    @Column(name = "host_endpoint", nullable = false, length = 255)
    private String hostEndpoint;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status = Status.PENDING;

    @Column(name = "exit_code")
    private Integer exitCode;

    @Column(name = "duration_ms")
    private Long durationMs;

    @Column(name = "error_msg", length = 512)
    private String errorMsg;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "stdout")
    private String stdout = "";

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "stderr")
    private String stderr = "";

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTaskId() { return taskId; }
    public void setTaskId(Long v) { this.taskId = v; }
    public Long getHostId() { return hostId; }
    public void setHostId(Long v) { this.hostId = v; }
    public String getHostName() { return hostName; }
    public void setHostName(String v) { this.hostName = v; }
    public String getHostEndpoint() { return hostEndpoint; }
    public void setHostEndpoint(String v) { this.hostEndpoint = v; }
    public Status getStatus() { return status; }
    public void setStatus(Status v) { this.status = v; }
    public Integer getExitCode() { return exitCode; }
    public void setExitCode(Integer v) { this.exitCode = v; }
    public Long getDurationMs() { return durationMs; }
    public void setDurationMs(Long v) { this.durationMs = v; }
    public String getErrorMsg() { return errorMsg; }
    public void setErrorMsg(String v) { this.errorMsg = v; }
    public String getStdout() { return stdout; }
    public void setStdout(String v) { this.stdout = v; }
    public String getStderr() { return stderr; }
    public void setStderr(String v) { this.stderr = v; }
}
