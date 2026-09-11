package org.webshell.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.webshell.config.AppProperties;
import org.webshell.web.GlobalExceptionHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * v0.7.1 JSON 请求体大小上限：声明 Content-Length 超限直接 413（不进过滤器链）；
 * chunked（无 Content-Length）超限在读流时抛 BodyTooLargeException，经 MVC 包成
 * HttpMessageNotReadableException 后由 GlobalExceptionHandler 映射 413；
 * multipart/非 JSON/关闭(0) 一律放行。
 */
class JsonBodyLimitFilterTest {

    private AppProperties props;
    private JsonBodyLimitFilter filter;

    @BeforeEach
    void setUp() {
        props = new AppProperties();
        filter = new JsonBodyLimitFilter(props);
    }

    @RestController
    static class EchoController {
        @PostMapping("/api/echo")
        public String echo(@RequestBody String body) {
            return "len:" + body.length();
        }
    }

    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(new EchoController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(filter)
                .build();
    }

    /** 直驱过滤器：请求是否到达下游（链尾打标）。响应经 holder 外带供断言 413 */
    private boolean reached(MockHttpServletRequest request,
                            org.springframework.mock.web.MockHttpServletResponse[] holder) throws Exception {
        AtomicBoolean reached = new AtomicBoolean();
        org.springframework.mock.web.MockHttpServletResponse response =
                new org.springframework.mock.web.MockHttpServletResponse();
        holder[0] = response;
        filter.doFilter(request, response, (rq, rs) -> reached.set(true));
        return reached.get();
    }

    /** 模拟 chunked：声明无 Content-Length（-1），但字节流仍有内容 */
    private static final class ChunkedRequest extends MockHttpServletRequest {
        ChunkedRequest() { super(); }

        @Override
        public long getContentLengthLong() { return -1; }

        @Override
        public int getContentLength() { return -1; }
    }

    @Test
    void declaredOverLimitRejectedWith413WithoutReading() throws Exception {
        props.getSecurity().setMaxJsonBodyBytes(100);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/echo");
        req.setContentType(MediaType.APPLICATION_JSON_VALUE);
        req.setContent("x".repeat(200).getBytes(StandardCharsets.UTF_8)); // setContent 同步声明 200 字节

        org.springframework.mock.web.MockHttpServletResponse[] holder =
                new org.springframework.mock.web.MockHttpServletResponse[1];
        assertFalse(reached(req, holder), "声明超限的请求不得进入下游");
        assertEquals(413, holder[0].getStatus());
        assertTrue(holder[0].getContentAsString().contains("BODY_TOO_LARGE"));
    }

    @Test
    void declaredWithinLimitPasses() throws Exception {
        props.getSecurity().setMaxJsonBodyBytes(1024);
        mockMvc().perform(post("/api/echo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"a\":1}"))
                .andExpect(status().isOk());
    }

    @Test
    void chunkedOverLimitThrowsBodyTooLargeOnRead() throws Exception {
        props.getSecurity().setMaxJsonBodyBytes(100);
        ChunkedRequest req = new ChunkedRequest();
        req.setMethod("POST");
        req.setRequestURI("/api/echo");
        req.setContentType(MediaType.APPLICATION_JSON_VALUE);
        req.setContent("x".repeat(300).getBytes(StandardCharsets.UTF_8));

        AtomicBoolean readAll = new AtomicBoolean();
        IOException thrown = assertThrows(IOException.class, () ->
                filter.doFilter(req, new org.springframework.mock.web.MockHttpServletResponse(), (rq, rs) -> {
                    try {
                        rq.getInputStream().readAllBytes(); // 模拟 MVC 反序列化全量读取
                        readAll.set(true);
                    } catch (IOException e) {
                        throw e; // 下游读流超限需向过滤器外传播（真实路径由 MVC 包装）
                    }
                }));
        assertInstanceOf(JsonBodyLimitFilter.BodyTooLargeException.class, thrown);
        assertFalse(readAll.get());
    }

    /** 全链路（MockMvc + ControllerAdvice）：chunked 超限最终以 413 BODY_TOO_LARGE 响应 */
    @Test
    void chunkedOverLimitMapsTo413ThroughMvc() throws Exception {
        props.getSecurity().setMaxJsonBodyBytes(100);
        ChunkedRequest req = new ChunkedRequest();
        req.setMethod("POST");
        req.setRequestURI("/api/echo");
        req.setContentType(MediaType.APPLICATION_JSON_VALUE);
        req.setContent("x".repeat(300).getBytes(StandardCharsets.UTF_8));

        mockMvc().perform(servletContext -> req)
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("BODY_TOO_LARGE"));
    }

    @Test
    void multipartExemptRegardlessOfSize() throws Exception {
        props.getSecurity().setMaxJsonBodyBytes(100);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/hosts/1/sftp/upload");
        req.setContentType(MediaType.MULTIPART_FORM_DATA_VALUE);
        req.setContent(new byte[200]); // multipart 已由容器层 max-request-size 约束

        assertTrue(reached(req, new org.springframework.mock.web.MockHttpServletResponse[1]));
    }

    @Test
    void nonJsonBodyExempt() throws Exception {
        props.getSecurity().setMaxJsonBodyBytes(100);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/echo");
        req.setContentType(MediaType.TEXT_PLAIN_VALUE);
        req.setContent(new byte[200]);

        assertTrue(reached(req, new org.springframework.mock.web.MockHttpServletResponse[1]));
    }

    @Test
    void disabledWhenLimitZero() throws Exception {
        props.getSecurity().setMaxJsonBodyBytes(0);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/echo");
        req.setContentType(MediaType.APPLICATION_JSON_VALUE);
        req.setContent(new byte[200]);

        assertTrue(reached(req, new org.springframework.mock.web.MockHttpServletResponse[1]));
    }

    @Test
    void jsonPlusSuffixCappedLikeJson() throws Exception {
        assertTrue(JsonBodyLimitFilter.isJson("application/merge-patch+json"));
        assertTrue(JsonBodyLimitFilter.isJson("application/json;charset=UTF-8"));
        assertFalse(JsonBodyLimitFilter.isJson("multipart/form-data"));
        assertFalse(JsonBodyLimitFilter.isJson("text/plain"));
        assertFalse(JsonBodyLimitFilter.isJson(null));
    }

    /** GlobalExceptionHandler 直测：cause 链含 BodyTooLargeException → 413；普通解析失败 → 400 */
    @Test
    void handlerMapsBodyTooLargeCauseTo413() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        var tooLarge = new org.springframework.http.converter.HttpMessageNotReadableException(
                "I/O error", new JsonBodyLimitFilter.BodyTooLargeException(100));
        assertEquals(413, handler.unreadable(tooLarge).getStatusCode().value());

        var malformed = new org.springframework.http.converter.HttpMessageNotReadableException(
                "JSON parse error", (java.io.IOException) null);
        assertEquals(400, handler.unreadable(malformed).getStatusCode().value());
    }
}
