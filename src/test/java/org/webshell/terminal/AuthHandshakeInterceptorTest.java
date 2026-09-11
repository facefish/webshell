package org.webshell.terminal;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.webshell.domain.UserEntity;
import org.webshell.security.AppUserDetails;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v0.5.3：WS 握手 cols/rows 与 resize 帧同样钳制（10-1000 / 4-500），
 * 防止握手 URL 传超大值向远端申请巨型 PTY。
 */
class AuthHandshakeInterceptorTest {

    private final AuthHandshakeInterceptor interceptor = new AuthHandshakeInterceptor(new org.webshell.config.AppProperties());

    private Map<String, Object> handshake(String queryString) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ws/terminal");
        request.setQueryString(queryString);
        UserEntity u = new UserEntity();
        u.setId(1L);
        u.setUsername("alice");
        u.setRole(org.webshell.domain.UserEntity.Role.USER);
        AppUserDetails principal = new AppUserDetails(u);
        var auth = new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(auth);
        request.getSession(true).setAttribute("SPRING_SECURITY_CONTEXT", ctx);

        Map<String, Object> attributes = new java.util.HashMap<>();
        boolean ok = interceptor.beforeHandshake(new ServletServerHttpRequest(request), null, null, attributes);
        assertTrue(ok, "已登录用户的握手应放行");
        return attributes;
    }

    @Test
    void oversizedColsRowsClamped() {
        Map<String, Object> attrs = handshake("hostId=1&cols=100000&rows=99999");
        assertEquals(1000, attrs.get("cols"));
        assertEquals(500, attrs.get("rows"));
    }

    @Test
    void undersizedAndDefaultsClamped() {
        assertEquals(10, handshake("hostId=1&cols=1&rows=1").get("cols"));
        assertEquals(4, handshake("hostId=1&cols=1&rows=1").get("rows"));
        assertEquals(100, handshake("hostId=1").get("cols"), "缺省 cols=100");
        assertEquals(30, handshake("hostId=1").get("rows"), "缺省 rows=30");
    }
}
