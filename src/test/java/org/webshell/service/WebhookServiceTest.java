package org.webshell.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v0.7 F11 Webhook 通知：任务收尾事件送达接收端（JSON 字段/事件头/HMAC 签名），
 * 接收端异常（非 2xx/不可达）不向调用方抛出（fire-and-forget）。
 * 接收端用 JDK 内置 HttpServer 起临时端口，不引入测试依赖。
 */
class WebhookServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private final CountDownLatch got = new CountDownLatch(1);
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<Map<String, String>> headers = new AtomicReference<>();

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private void startServer(int status) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            try (InputStream in = exchange.getRequestBody()) {
                body.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            Map<String, String> h = new java.util.HashMap<>();
            // 头名统一小写：JDK Headers 的键大小写规范化行为不作为断言依赖
            exchange.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(), String.join(",", v)));
            headers.set(h);
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            got.countDown();
        });
        server.start();
    }

    private WebhookService service(String url, String secret) {
        AppProperties props = new AppProperties();
        props.getWebhook().setUrl(url);
        props.getWebhook().setSecret(secret);
        props.getWebhook().setTimeoutMs(3000);
        // 既有用例维持 v0.7.0 单次投递语义（重试路径由 retriesThenSucceeds/noRetryWhenRetriesZero 覆盖）
        props.getWebhook().setRetries(0);
        props.getWebhook().setRetryBackoffMs(50);
        return new WebhookService(props);
    }

    private WebhookService.BatchFinishedEvent event() {
        // v0.8：cancelledCount 位于 timeoutCount 与 createdAt 之间（8/1/1/0 = 10 台自洽）
        return new WebhookService.BatchFinishedEvent(123, "PARTIAL", "alice", 10,
                8, 1, 1, 0, Instant.parse("2026-09-11T01:00:00Z"), Instant.parse("2026-09-11T01:02:33Z"));
    }

    @Test
    void deliversEventJsonWithSignature() throws Exception {
        startServer(200);
        int port = server.getAddress().getPort();

        service("http://127.0.0.1:" + port + "/hook", "s3cret").notifyBatchFinished(event());

        assertTrue(got.await(5, TimeUnit.SECONDS), "接收端应在超时前收到推送");
        JsonNode json = MAPPER.readTree(body.get());
        assertEquals("batch.completed", json.get("event").asText());
        assertEquals(123, json.get("taskId").asLong());
        assertEquals("PARTIAL", json.get("status").asText());
        assertEquals("alice", json.get("username").asText());
        assertEquals(10, json.get("totalHosts").asInt());
        assertEquals(8, json.get("successCount").asInt());
        assertEquals(1, json.get("failedCount").asInt());
        assertEquals(1, json.get("timeoutCount").asInt());
        assertEquals(0, json.get("cancelledCount").asInt()); // v0.8 新增字段始终携带
        assertEquals(153_000, json.get("durationMs").asLong());
        assertEquals("batch.completed", headers.get().get("x-webshell-event"));
        // 签名 = sha256=hex(HMAC-SHA256(secret, body))
        assertEquals("sha256=" + hmac("s3cret", body.get()),
                headers.get().get("x-webshell-signature"));
    }

    @Test
    void noSignatureHeaderWhenSecretBlank() throws Exception {
        startServer(200);
        int port = server.getAddress().getPort();

        service("http://127.0.0.1:" + port + "/hook", "").notifyBatchFinished(event());

        assertTrue(got.await(5, TimeUnit.SECONDS));
        assertNotNull(body.get());
        assertFalse(headers.get().containsKey("x-webshell-signature"));
    }

    /** 非 2xx：不抛异常（fire-and-forget，失败只进应用日志） */
    @Test
    void non2xxDoesNotThrow() throws Exception {
        startServer(500);
        int port = server.getAddress().getPort();
        service("http://127.0.0.1:" + port + "/hook", "").notifyBatchFinished(event());
        assertTrue(got.await(5, TimeUnit.SECONDS));
    }

    /** 不可达地址（保留端口）：连接失败同样静默 */
    @Test
    void unreachableUrlDoesNotThrow() {
        WebhookService svc = service("http://127.0.0.1:1/hook", "");
        svc.notifyBatchFinished(event()); // 不抛即通过；异步线程自行吞异常记日志
    }

    @Test
    void disabledWhenUrlBlank() {
        assertFalse(service("", "x").enabled());
        assertFalse(service(null, "x").enabled());
        // 关闭状态下调用是纯 no-op（不建线程不连网）
        service("", "x").notifyBatchFinished(event());
    }

    /** v0.7.1：前 2 次 500、第 3 次 200 → 有界重试后送达（退避 50ms 保证用例速度） */
    @Test
    void retriesThenSucceeds() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        CountDownLatch thirdHit = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            int n = hits.incrementAndGet();
            try (InputStream in = exchange.getRequestBody()) {
                in.readAllBytes();
            }
            exchange.sendResponseHeaders(n >= 3 ? 200 : 500, -1);
            exchange.close();
            if (n >= 3) thirdHit.countDown();
        });
        server.start();
        int port = server.getAddress().getPort();

        AppProperties props = new AppProperties();
        props.getWebhook().setUrl("http://127.0.0.1:" + port + "/hook");
        props.getWebhook().setTimeoutMs(3000);
        props.getWebhook().setRetries(2);
        props.getWebhook().setRetryBackoffMs(50);
        new WebhookService(props).notifyBatchFinished(event());

        assertTrue(thirdHit.await(5, TimeUnit.SECONDS), "第 3 次尝试应成功送达");
        assertEquals(3, hits.get(), "成功后不再重试");
    }

    /** v0.7.1：retries=0 时恒 500 也只尝试一次（若实现忽略 retries=0，50ms 退避会让 hits 涨到 2+） */
    @Test
    void noRetryWhenRetriesZero() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        CountDownLatch first = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            hits.incrementAndGet();
            try (InputStream in = exchange.getRequestBody()) {
                in.readAllBytes();
            }
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            first.countDown();
        });
        server.start();
        int port = server.getAddress().getPort();

        AppProperties props = new AppProperties();
        props.getWebhook().setUrl("http://127.0.0.1:" + port + "/hook");
        props.getWebhook().setTimeoutMs(3000);
        props.getWebhook().setRetries(0);
        props.getWebhook().setRetryBackoffMs(50);
        new WebhookService(props).notifyBatchFinished(event());

        assertTrue(first.await(5, TimeUnit.SECONDS));
        Thread.sleep(300);
        assertEquals(1, hits.get(), "retries=0 不得重试");
    }

    /** v0.7.1：URL scheme 白名单（仅 http/https，防误配 file:/ftp: 等意外协议） */
    @Test
    void urlSchemeWhitelist() {
        assertTrue(WebhookService.schemeAllowed("http"));
        assertTrue(WebhookService.schemeAllowed("HTTPS"));
        assertFalse(WebhookService.schemeAllowed("ftp"));
        assertFalse(WebhookService.schemeAllowed("file"));
        assertFalse(WebhookService.schemeAllowed(null));
        // 非 http(s) scheme：不抛异常、不连网（无法连上的协议，验证纯静默放弃）
        AppProperties ftp = new AppProperties();
        ftp.getWebhook().setUrl("ftp://127.0.0.1/hook");
        new WebhookService(ftp).notifyBatchFinished(event());
    }

    private static String hmac(String secret, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }
}
