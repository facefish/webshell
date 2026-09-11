package org.webshell.terminal;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.List;
import java.util.Map;

/** WS 握手鉴权（S2）：未登录直接 401 拒绝；解析 hostId/cols/rows 并放入 attributes。 */
@Component
public class AuthHandshakeInterceptor implements HandshakeInterceptor {

    private final org.webshell.config.AppProperties props;

    /** v0.6.10：clientIp 解析改为可信代理感知（ClientIps 统一实现），需注入配置 */
    public AuthHandshakeInterceptor(org.webshell.config.AppProperties props) {
        this.props = props;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        if (request instanceof ServletServerHttpRequest servletRequest) {
            HttpServletRequest req = servletRequest.getServletRequest();
            var httpSession = req.getSession(false);
            SecurityContext ctx = httpSession == null ? null
                    : (SecurityContext) httpSession.getAttribute("SPRING_SECURITY_CONTEXT");
            Authentication auth = ctx == null ? null : ctx.getAuthentication();
            Object principal = auth == null ? null : auth.getPrincipal();
            if (principal instanceof org.webshell.security.AppUserDetails user) {
                attributes.put("user", user);
                attributes.put("clientIp", org.webshell.security.ClientIps.resolve(
                        req, props.getSecurity().getTrustedProxies()));
                // 解析查询参数（cols/rows 与 resize 帧同样钳制，防止握手参数申请巨型 PTY，v0.5.3）
                Map<String, List<String>> params = UriParams.parse(request.getURI());
                attributes.put("hostId", firstLong(params, "hostId"));
                attributes.put("cols", clamp(firstInt(params, "cols", 100), 10, 1000));
                attributes.put("rows", clamp(firstInt(params, "rows", 30), 4, 500));
                attributes.put("resumeSessionId", firstLong(params, "resumeSessionId")); // F9 恢复暂留会话
                return true;
            }
        }
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return false;
    }

    private Long firstLong(Map<String, List<String>> params, String key) {
        try {
            List<String> v = params.get(key);
            return (v == null || v.isEmpty()) ? null : Long.parseLong(v.get(0));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private int firstInt(Map<String, List<String>> params, String key, int dflt) {
        try {
            List<String> v = params.get(key);
            return (v == null || v.isEmpty()) ? dflt : Integer.parseInt(v.get(0));
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }

    /** 极简 URI 查询串解析 */
    static final class UriParams {
        static Map<String, List<String>> parse(java.net.URI uri) {
            Map<String, List<String>> out = new java.util.HashMap<>();
            String q = uri.getRawQuery();
            if (q == null) return out;
            for (String pair : q.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq);
                String v = pair.substring(eq + 1);
                out.computeIfAbsent(k, x -> new java.util.ArrayList<>()).add(v);
            }
            return out;
        }
    }
}
