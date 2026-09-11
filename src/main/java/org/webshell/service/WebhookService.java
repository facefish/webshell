package org.webshell.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.webshell.config.AppProperties;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * 批量任务完成 Webhook 通知（F11，v0.7）：任务收尾事务提交后向接收端 POST 事件 JSON。
 * 投递语义 fire-and-forget——虚拟线程异步发送，失败仅应用日志 warn，
 * 不影响任务状态、不写审计（事件源于已审计的 BATCH_CREATED）。
 *
 * v0.7.1：投递失败（非 2xx/IO 异常）有界重试（webshell.webhook.retries，默认 2 次固定退避，
 * 同一虚拟线程内 sleep 重发，不新增线程/队列）；URL 仅允许 http/https scheme（误配
 * file:/ftp: 等按配置错误记日志放弃，不连网不重试）。全部失败仍不影响任务路径。
 *
 * 事件体刻意不含命令文本（S 系列最小披露红线的外延）：命令可能携带敏感参数，
 * 接收端按 taskId 关联平台内详情。签名头供接收端验真：
 * X-Webshell-Signature: sha256=hex(HMAC-SHA256(secret, body))。
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    /** 批量任务收尾事件（字段即事件体，由 finalizeTask 在收尾事务内取自任务行）。
     *  v0.8：追加 cancelledCount——CANCELLED 任务下 ok+bad+to+cancelled=total，计数自洽。 */
    public record BatchFinishedEvent(long taskId, String status, String username,
                                     int totalHosts, int successCount, int failedCount,
                                     int timeoutCount, int cancelledCount,
                                     Instant createdAt, Instant finishedAt) {
        public long durationMs() {
            return createdAt == null || finishedAt == null ? 0
                    : ChronoUnit.MILLIS.between(createdAt, finishedAt);
        }
    }

    private final AppProperties.Webhook props;
    private final HttpClient http;

    public WebhookService(AppProperties appProps) {
        this.props = appProps.getWebhook();
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(props.getTimeoutMs(), 1)))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public boolean enabled() {
        return props.getUrl() != null && !props.getUrl().isBlank();
    }

    /** 异步推送任务完成事件；关闭（url 空）时直接返回，绝不阻塞调用线程 */
    public void notifyBatchFinished(BatchFinishedEvent event) {
        if (!enabled()) return;
        Thread.ofVirtual().name("webhook-batch-" + event.taskId()).start(() -> deliver(event));
    }

    private void deliver(BatchFinishedEvent event) {
        URI target;
        try {
            target = URI.create(props.getUrl().trim());
        } catch (Exception e) {
            log.warn("Webhook URL 无法解析（任务 #{}）: {}", event.taskId(), e.getMessage());
            return;
        }
        if (!schemeAllowed(target.getScheme())) {
            log.warn("Webhook URL 仅支持 http/https，已按配置错误放弃（任务 #{}，scheme={})",
                    event.taskId(), target.getScheme());
            return;
        }
        String body;
        try {
            // HashMap 允许 null 时间值：经 NON_NULL 序列化直接省略键（Map.of 会 NPE）
            java.util.Map<String, Object> payload = new java.util.HashMap<>();
            payload.put("event", "batch.completed");
            payload.put("taskId", event.taskId());
            payload.put("status", event.status());
            payload.put("username", event.username());
            payload.put("totalHosts", event.totalHosts());
            payload.put("successCount", event.successCount());
            payload.put("failedCount", event.failedCount());
            payload.put("timeoutCount", event.timeoutCount());
            payload.put("cancelledCount", event.cancelledCount());
            payload.put("createdAt", event.createdAt() == null ? null : event.createdAt().toString());
            payload.put("finishedAt", event.finishedAt() == null ? null : event.finishedAt().toString());
            payload.put("durationMs", event.durationMs());
            body = MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("Webhook 事件序列化失败（任务 #{}）: {}", event.taskId(), e.getMessage());
            return;
        }
        int attempts = Math.max(props.getRetries(), 0) + 1;
        for (int attempt = 1; ; attempt++) {
            DeliveryOutcome outcome = send(target, body, event.taskId());
            if (outcome.ok()) {
                log.info("Webhook 推送成功（任务 #{}，HTTP {}，第 {} 次尝试）",
                        event.taskId(), outcome.status(), attempt);
                return;
            }
            if (attempt >= attempts) {
                log.warn("Webhook 推送最终失败（任务 #{}，{}，共 {} 次尝试）",
                        event.taskId(), outcome.reason(), attempt);
                return;
            }
            try {
                Thread.sleep(Math.max(props.getRetryBackoffMs(), 0));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 单次投递；任何失败归一为非 ok 结果（含 reason 摘要），不向调用方抛异常 */
    private DeliveryOutcome send(URI target, String body, long taskId) {
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofMillis(Math.max(props.getTimeoutMs(), 1)))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("X-Webshell-Event", "batch.completed")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (props.getSecret() != null && !props.getSecret().isBlank()) {
                req.header("X-Webshell-Signature", "sha256=" + hmacSha256Hex(props.getSecret(), body));
            }
            HttpResponse<Void> resp = http.send(req.build(), HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return new DeliveryOutcome(true, resp.statusCode(), null);
            }
            return new DeliveryOutcome(false, resp.statusCode(), "HTTP " + resp.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DeliveryOutcome(false, 0, "中断");
        } catch (Exception e) {
            return new DeliveryOutcome(false, 0, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private record DeliveryOutcome(boolean ok, int status, String reason) {}

    /** URL scheme 白名单（v0.7.1）：仅 http/https，防误配与意外协议 handler */
    static boolean schemeAllowed(String scheme) {
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static String hmacSha256Hex(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Webhook 签名计算失败", e);
        }
    }

    @PreDestroy
    public void shutdown() {
        // HttpClient 无强制关闭 API；连接由 JVM 退出回收。留钩子便于未来接入有界连接池。
    }
}
