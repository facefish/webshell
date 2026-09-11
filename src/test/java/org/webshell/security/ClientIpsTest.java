package org.webshell.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * v0.6.10 客户端 IP 解析（可信代理感知）：
 * X-Forwarded-For 最左段客户端可任意伪造——仅当 TCP 对端（remoteAddr）命中可信代理时
 * 才采信 XFF，且取"从右往左第一个不可信条目"；否则一律 remoteAddr。
 */
class ClientIpsTest {

    private MockHttpServletRequest req(String remote, String xff) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(remote);
        if (xff != null) r.addHeader("X-Forwarded-For", xff);
        return r;
    }

    @Test
    void noTrustedProxiesIgnoresXffEntirely() {
        // 直连部署的安全默认：客户端自带 XFF 一律不采信
        assertEquals("203.0.113.9", ClientIps.resolve(req("203.0.113.9", "1.1.1.1, 2.2.2.2"), List.of()));
        assertEquals("203.0.113.9", ClientIps.resolve(req("203.0.113.9", "1.1.1.1, 2.2.2.2"), null));
    }

    @Test
    void trustedProxyReturnsRightmostUntrustedHop() {
        // nginx 追加语义：XFF = "客户端, 代理1, ..."，最右不可信 = 真实客户端
        assertEquals("198.51.100.7",
                ClientIps.resolve(req("10.0.0.5", "8.8.8.8, 198.51.100.7, 10.0.0.5"), List.of("10.0.0.5")));
        // 客户端伪造最左段：仍取链外第一跳，伪造不生效
        assertEquals("198.51.100.7",
                ClientIps.resolve(req("10.0.0.5", "spoofed.example, 198.51.100.7"), List.of("10.0.0.5")));
    }

    @Test
    void untrustedDirectConnectionIgnoresForgedXff() {
        // 对端不是可信代理却带 XFF：伪造头
        assertEquals("192.0.2.1", ClientIps.resolve(req("192.0.2.1", "1.2.3.4"), List.of("10.0.0.5")));
    }

    @Test
    void cidrTrustedChain() {
        // 多级可信链：从右跳过全部可信代理后取链外第一跳
        assertEquals("198.51.100.7",
                ClientIps.resolve(req("10.1.2.3", "198.51.100.7, 172.16.9.9, 10.1.2.3"),
                        List.of("10.0.0.0/8", "172.16.0.0/12")));
        // 全链可信（如健康检查）：回落直连地址
        assertEquals("10.1.2.3",
                ClientIps.resolve(req("10.1.2.3", "10.2.3.4, 10.1.2.3"), List.of("10.0.0.0/8")));
    }

    @Test
    void junkAndUnknownTokensSkipped() {
        // unknown / 空白 / 非 IP 形态的 token 不采信，继续向客户端方向走
        assertEquals("198.51.100.7",
                ClientIps.resolve(req("10.0.0.5", "unknown, 198.51.100.7, 10.0.0.5"), List.of("10.0.0.5")));
        assertEquals("198.51.100.7",
                ClientIps.resolve(req("10.0.0.5", "evil.example.com, 198.51.100.7, 10.0.0.5"), List.of("10.0.0.5")));
        // 全是垃圾：回落直连地址（不把可控字符串当 IP 键/审计值）
        assertEquals("10.0.0.5",
                ClientIps.resolve(req("10.0.0.5", "junk, unknown"), List.of("10.0.0.5")));
    }

    @Test
    void ipv6ExactMatchOnly() {
        assertEquals("2001:db8::1",
                ClientIps.resolve(req("10.0.0.5", "2001:db8::1, 10.0.0.5"), List.of("10.0.0.5")));
    }

    /** v0.7：IP:port 形态（恰一个冒号）不是 IPv6，不再被当 IP 采信参与可信链推导 */
    @Test
    void ipv4WithPortIsNotAnIpToken() {
        // 畸形代理链：1.2.3.4:5678 应被跳过（同垃圾 token），继续取链外第一跳
        assertEquals("198.51.100.7",
                ClientIps.resolve(req("10.0.0.5", "1.2.3.4:5678, 198.51.100.7, 10.0.0.5"),
                        List.of("10.0.0.5")));
        // 单元级断言：真 IPv6（≥2 冒号）仍采信，单冒号形态否
        org.junit.jupiter.api.Assertions.assertTrue(ClientIps.looksLikeIp("2001:db8::1"));
        org.junit.jupiter.api.Assertions.assertTrue(ClientIps.looksLikeIp("::1"));
        org.junit.jupiter.api.Assertions.assertFalse(ClientIps.looksLikeIp("1.2.3.4:8080"));
        org.junit.jupiter.api.Assertions.assertFalse(ClientIps.looksLikeIp("10.0.0.5:"));
    }
}
