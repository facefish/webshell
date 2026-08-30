package org.webshell.ssh;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.webshell.config.AppProperties;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 目标地址防护（S5）：终端、批量执行、连通性测试共用。
 * blacklist 模式（默认）：拒绝环回、链路本地、CGNAT 100.64/10（含云元数据 100.100.100.200 等）、
 * 唯一本地 IPv6、应用自身地址及配置的额外黑名单；
 * whitelist 模式：仅允许配置的 CIDR。
 */
@Component
public class AddressGuard {

    private static final Logger log = LoggerFactory.getLogger(AddressGuard.class);

    private final AppProperties props;
    private final List<IpCidr> whitelist = new ArrayList<>();
    private final List<IpCidr> blacklistExtra = new ArrayList<>();
    private final Set<InetAddress> selfAddresses = new HashSet<>();

    public AddressGuard(AppProperties props) {
        this.props = props;
        for (String c : props.getTargetGuard().getWhitelist()) whitelist.add(IpCidr.parse(c));
        for (String c : props.getTargetGuard().getBlacklistExtra()) blacklistExtra.add(IpCidr.parse(c));
        collectSelfAddresses();
    }

    private void collectSelfAddresses() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) selfAddresses.add(addrs.nextElement());
            }
        } catch (SocketException e) {
            log.warn("枚举本机网卡失败，跳过自身地址防护: {}", e.getMessage());
        }
    }

    /** 校验目标 hostname（域名或 IP），非法即抛 TargetNotAllowed */
    public List<InetAddress> assertAllowed(String hostname) {
        List<InetAddress> resolved;
        try {
            resolved = List.of(InetAddress.getAllByName(hostname));
        } catch (java.net.UnknownHostException e) {
            throw new SshErrorCode.SshException(SshErrorCode.TARGET_NOT_ALLOWED,
                    "目标主机名无法解析: " + hostname, null);
        }
        boolean whitelistMode = "whitelist".equalsIgnoreCase(props.getTargetGuard().getMode());
        for (InetAddress addr : resolved) {
            if (whitelistMode) {
                boolean allowed = whitelist.stream().anyMatch(c -> c.matches(addr));
                if (!allowed) {
                    throw new SshErrorCode.SshException(SshErrorCode.TARGET_NOT_ALLOWED,
                            "目标 " + hostname + " (" + addr.getHostAddress() + ") 不在白名单内", null);
                }
                continue;
            }
            String reason = describeBlocked(addr);
            if (reason != null) {
                throw new SshErrorCode.SshException(SshErrorCode.TARGET_NOT_ALLOWED,
                        "目标 " + hostname + " (" + addr.getHostAddress() + ") 被安全策略拒绝: " + reason, null);
            }
        }
        return resolved;
    }

    /** 返回拒绝原因；允许则返回 null */
    private String describeBlocked(InetAddress addr) {
        if (!props.getTargetGuard().isAllowLoopback() && (addr.isLoopbackAddress() || addr.isAnyLocalAddress())) {
            return "环回地址（联调可临时开启 webshell.target-guard.allow-loopback）";
        }
        if (addr.isLinkLocalAddress()) {
            return "链路本地地址（含云元数据 169.254.169.254）";
        }
        byte[] b = addr.getAddress();
        if (addr instanceof Inet6Address) {
            // fc00::/7 唯一本地地址
            if ((b[0] & 0xFE) == 0xFC) return "IPv6 唯一本地地址";
        } else if (b.length == 4) {
            // 100.64.0.0/10 CGNAT，含阿里云元数据 100.100.100.200
            if ((b[0] & 0xFF) == 100 && (b[1] & 0xFF) >= 64 && (b[1] & 0xFF) <= 127) {
                return "CGNAT/云元数据网段 100.64.0.0/10";
            }
        }
        // 联调模式（allow-loopback）下环回地址同时豁免"自身地址"检查
        if (selfAddresses.contains(addr)
                && !(props.getTargetGuard().isAllowLoopback() && addr.isLoopbackAddress())) {
            return "应用自身地址";
        }
        for (IpCidr cidr : blacklistExtra) {
            if (cidr.matches(addr)) return "黑名单 " + cidr;
        }
        return null;
    }
}
