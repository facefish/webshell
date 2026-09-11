package org.webshell.security;

import jakarta.servlet.http.HttpServletRequest;

import java.util.List;

/**
 * 客户端来源 IP 解析（v0.6.10）：统一登录审计、终端会话、批量任务三处此前的重复实现。
 * X-Forwarded-For（XFF）最左段由客户端可任意伪造——只有当 TCP 对端（remoteAddr）本身是
 * 配置内的可信代理时才允许采信 XFF，且取的是「从右往左第一个不可信条目」（即可信链路
 * 之外的真实客户端）；否则一律 remoteAddr，伪造头直接失效。
 * 匹配语法：精确 IP 或 IPv4 CIDR（如 10.0.0.0/8）；IPv6 仅精确匹配。
 */
public final class ClientIps {

    private ClientIps() {}

    /**
     * 解析真实客户端 IP。trustedProxies 为空 = 不信任任何 XFF（直连部署的安全默认）。
     * 返回值可能为 null（仅出现在 mock/异常容器环境），调用方按「未知来源」处理。
     */
    public static String resolve(HttpServletRequest req, List<String> trustedProxies) {
        String remote = req.getRemoteAddr();
        if (trustedProxies == null || trustedProxies.isEmpty()) return remote;
        if (remote == null || !matchesAny(remote, trustedProxies)) return remote;
        String xff = req.getHeader("X-Forwarded-For");
        if (xff == null || xff.isBlank()) return remote;
        String[] hops = xff.split(",");
        for (int i = hops.length - 1; i >= 0; i--) { // 从最靠近本机的一侧向客户端方向走
            String hop = hops[i].trim();
            if (hop.isEmpty() || "unknown".equalsIgnoreCase(hop) || !looksLikeIp(hop)) continue;
            if (!matchesAny(hop, trustedProxies)) return hop;
        }
        return remote; // 整条链都是可信代理（或 XFF 无可用条目）：退回直连地址
    }

    private static boolean matchesAny(String ip, List<String> proxies) {
        for (String p : proxies) {
            if (p == null || p.isBlank()) continue;
            if (matches(ip, p.trim())) return true;
        }
        return false;
    }

    private static boolean matches(String ip, String pattern) {
        int slash = pattern.indexOf('/');
        if (slash < 0) return ip.equals(pattern);
        // IPv4 CIDR
        long net = parseIpv4(pattern.substring(0, slash));
        if (net < 0) return false;
        long addr = parseIpv4(ip);
        if (addr < 0) return false;
        int bits;
        try {
            bits = Integer.parseInt(pattern.substring(slash + 1));
        } catch (NumberFormatException e) {
            return false;
        }
        if (bits < 0 || bits > 32) return false;
        long mask = bits == 0 ? 0 : (-1L << (32 - bits)) & 0xFFFFFFFFL;
        return (addr & mask) == (net & mask);
    }

    private static long parseIpv4(String s) {
        String[] parts = s.split("\\.");
        if (parts.length != 4) return -1;
        long v = 0;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return -1;
            for (char c : part.toCharArray()) {
                if (c < '0' || c > '9') return -1;
            }
            int octet = Integer.parseInt(part);
            if (octet > 255) return -1;
            v = (v << 8) | octet;
        }
        return v;
    }

    /** 粗验 token 是否为 IP 形态：IPv4 点分四段或 IPv6（含 ::）；其余（域名等）不作为 IP 采信。
     *  v0.7：IPv6 文本至少含两个冒号——畸形代理链里的 IP:port 形态（恰一个冒号）
     *  不再被误判为 IPv6 采信（v0.6.10 起此判定参与可信链推导）。 */
    static boolean looksLikeIp(String s) {
        if (s.contains(":")) {
            return s.indexOf(':') != s.lastIndexOf(':'); // 单冒号 = IP:port，非 IPv6
        }
        return parseIpv4(s) >= 0;
    }
}
