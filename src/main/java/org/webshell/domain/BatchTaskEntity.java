package org.webshell.domain;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "batch_tasks", indexes = {
        @Index(name = "idx_bt_user_created", columnList = "user_id, created_at"),
        @Index(name = "idx_bt_status_created", columnList = "status, created_at"),
        // v0.6.8：仪表盘最近任务 Top5（order by created_at desc）与 7 天趋势（created_at > now-7d）
        // 走裸 created_at，无 userId/status 前缀可用，此前全表扫描
        @Index(name = "idx_bt_created", columnList = "created_at")
})
public class BatchTaskEntity {

    /** v0.8（F12）：CANCELLED = 属主/ADMIN 取消——存在任一被取消的结果行即整任务判取消 */
    public enum Status { RUNNING, FINISHED, PARTIAL, REJECTED, CANCELLED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "command_text", nullable = false)
    private String commandText;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "variables_json", nullable = false)
    private String variablesJson = "{}";

    @Column(name = "timeout_sec", nullable = false)
    private int timeoutSec = 60;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status = Status.RUNNING;

    @Column(name = "total_hosts", nullable = false)
    private int totalHosts = 0;

    @Column(name = "success_count", nullable = false)
    private int successCount = 0;

    @Column(name = "failed_count", nullable = false)
    private int failedCount = 0;

    @Column(name = "timeout_count", nullable = false)
    private int timeoutCount = 0;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "username", nullable = false, length = 64)
    private String username;

    @Column(name = "client_ip", length = 64)
    private String clientIp;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "finished_at")
    private Instant finishedAt;

    /** v0.8（F12）：取消请求标志。运行期真值在 BatchService 内存集合，落库供详情展示与调试 */
    @Column(name = "cancel_requested", nullable = false,
            columnDefinition = "boolean default false")
    private boolean cancelRequested = false;

    /** v0.8（F12）：被取消的结果行数（收尾时聚合，不计入 failedCount） */
    @Column(name = "cancelled_count", nullable = false, columnDefinition = "integer default 0")
    private int cancelledCount = 0;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getCommandText() { return commandText; }
    public void setCommandText(String v) { this.commandText = v; }
    public String getVariablesJson() { return variablesJson; }
    public void setVariablesJson(String v) { this.variablesJson = v; }
    public int getTimeoutSec() { return timeoutSec; }
    public void setTimeoutSec(int v) { this.timeoutSec = v; }
    public Status getStatus() { return status; }
    public void setStatus(Status v) { this.status = v; }
    public int getTotalHosts() { return totalHosts; }
    public void setTotalHosts(int v) { this.totalHosts = v; }
    public int getSuccessCount() { return successCount; }
    public void setSuccessCount(int v) { this.successCount = v; }
    public int getFailedCount() { return failedCount; }
    public void setFailedCount(int v) { this.failedCount = v; }
    public int getTimeoutCount() { return timeoutCount; }
    public void setTimeoutCount(int v) { this.timeoutCount = v; }
    public Long getUserId() { return userId; }
    public void setUserId(Long v) { this.userId = v; }
    public String getUsername() { return username; }
    public void setUsername(String v) { this.username = v; }
    public String getClientIp() { return clientIp; }
    public void setClientIp(String v) { this.clientIp = v; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant v) { this.createdAt = v; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant v) { this.finishedAt = v; }
    public boolean isCancelRequested() { return cancelRequested; }
    public void setCancelRequested(boolean v) { this.cancelRequested = v; }
    public int getCancelledCount() { return cancelledCount; }
    public void setCancelledCount(int v) { this.cancelledCount = v; }
}
