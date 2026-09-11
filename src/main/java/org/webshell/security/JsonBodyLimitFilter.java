package org.webshell.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.webshell.config.AppProperties;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;

/**
 * JSON 请求体大小上限（v0.7.1）：所有 @RequestBody JSON 端点原本无服务端上限——
 * Tomcat maxPostSize 只管表单解析、multipart 有容器层上限，唯独 application/json
 * 被全量缓冲进内存后才走到字段级校验（命令 64K/secret 64K 等都在缓冲之后），
 * 匿名可达的 /api/login 可被超大 body 廉价压堆。
 *
 * 仅拦截带 body 的 JSON 请求（multipart 一律豁免，已有 max-request-size）：
 * 声明了 Content-Length 且超限 → 413 直接拒绝（不读 body）；
 * 无 Content-Length（chunked）→ 计数包装流放行下游，累计超限抛 {@link BodyTooLargeException}，
 * Spring MVC 将其包成 HttpMessageNotReadableException，GlobalExceptionHandler 沿 cause 链
 * 识别后同样返回 413。
 *
 * 注册顺序在 Spring Security 链之前（DEFAULT_FILTER_ORDER - 10）：超大请求在消耗
 * 认证/CSRF 资源前被拒。上限 webshell.security.max-json-body-bytes，默认 1MB，0 = 关闭。
 */
@Component
@Order(SecurityProperties.DEFAULT_FILTER_ORDER - 10)
public class JsonBodyLimitFilter extends OncePerRequestFilter {

    /** 读流超限时抛出的标记异常（IOException 子类），由 GlobalExceptionHandler 识别为 413 */
    public static class BodyTooLargeException extends IOException {
        public BodyTooLargeException(long limitBytes) {
            super("请求体超过大小上限 " + limitBytes + " 字节");
        }
    }

    private final AppProperties props;

    public JsonBodyLimitFilter(AppProperties props) {
        this.props = props;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long cap = props.getSecurity().getMaxJsonBodyBytes();
        if (cap <= 0 || !hasBody(request) || !isJson(request.getContentType())) {
            chain.doFilter(request, response);
            return;
        }
        long declared = request.getContentLengthLong();
        if (declared > cap) {
            reject(response, cap);
            return;
        }
        if (declared >= 0) {
            // 容器按声明长度收流，读不到更多字节——声明未超限即安全
            chain.doFilter(request, response);
            return;
        }
        chain.doFilter(new CountingRequest(request, cap), response);
    }

    private static boolean hasBody(HttpServletRequest request) {
        return switch (request.getMethod()) {
            case "POST", "PUT", "PATCH", "DELETE" -> true;
            default -> false;
        };
    }

    /** application/json（含 charset 后缀）与 application/*+json（如 json-patch） */
    static boolean isJson(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("application/json")
                || (lower.startsWith("application/") && lower.contains("+json"));
    }

    private static void reject(HttpServletResponse response, long cap) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"BODY_TOO_LARGE\",\"message\":\"请求体超过大小上限（"
                + (cap / 1024) + "KB）\"}");
    }

    /** chunked 请求的计数包装：流式读取累计超限即抛 BodyTooLargeException（body 不再全量缓冲） */
    private static final class CountingRequest extends HttpServletRequestWrapper {
        private final long cap;
        private CountingInputStream stream;

        CountingRequest(HttpServletRequest request, long cap) {
            super(request);
            this.cap = cap;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (stream == null) stream = new CountingInputStream(super.getInputStream(), cap);
            return stream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? Charset.defaultCharset() : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }

    private static final class CountingInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private final long cap;
        private long total;

        CountingInputStream(ServletInputStream delegate, long cap) {
            this.delegate = delegate;
            this.cap = cap;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            count(b >= 0 ? 1 : 0);
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = delegate.read(b, off, len);
            count(Math.max(n, 0));
            return n;
        }

        private void count(int n) throws IOException {
            total += n;
            if (total > cap) throw new BodyTooLargeException(cap);
        }

        @Override
        public boolean isFinished() { return delegate.isFinished(); }

        @Override
        public boolean isReady() { return delegate.isReady(); }

        @Override
        public void setReadListener(ReadListener readListener) { delegate.setReadListener(readListener); }
    }
}
