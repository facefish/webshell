package org.webshell.ssh;

import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;

import static org.junit.jupiter.api.Assertions.*;

class AddressGuardTest {

    private AddressGuard guard(AppProperties.TargetGuard cfg) {
        AppProperties props = new AppProperties();
        props.setTargetGuard(cfg);
        return new AddressGuard(props);
    }

    @Test
    void blocksLoopbackByDefault() {
        assertThrows(SshErrorCode.SshException.class, () -> guard(new AppProperties.TargetGuard()).assertAllowed("127.0.0.1"));
        assertThrows(SshErrorCode.SshException.class, () -> guard(new AppProperties.TargetGuard()).assertAllowed("localhost"));
    }

    @Test
    void blocksLinkLocalAndMetadata() {
        AddressGuard g = guard(new AppProperties.TargetGuard());
        assertThrows(SshErrorCode.SshException.class, () -> g.assertAllowed("169.254.169.254"));
        assertThrows(SshErrorCode.SshException.class, () -> g.assertAllowed("fe80::1"));
    }

    @Test
    void blocksCgnatAndAliyunMetadata() {
        AddressGuard g = guard(new AppProperties.TargetGuard());
        assertThrows(SshErrorCode.SshException.class, () -> g.assertAllowed("100.100.100.200"));
        assertThrows(SshErrorCode.SshException.class, () -> g.assertAllowed("100.64.1.1"));
    }

    @Test
    void allowsLoopbackWhenEnabled() {
        AppProperties.TargetGuard cfg = new AppProperties.TargetGuard();
        cfg.setAllowLoopback(true);
        assertDoesNotThrow(() -> guard(cfg).assertAllowed("127.0.0.1"));
    }

    @Test
    void allowsNormalAddressInBlacklistMode() {
        // 公网地址 + 私网地址（管理内部服务器是本产品核心场景，S5 只封环回/链路本地/CGNAT/元数据）
        assertDoesNotThrow(() -> guard(new AppProperties.TargetGuard()).assertAllowed("192.168.1.10"));
        assertDoesNotThrow(() -> guard(new AppProperties.TargetGuard()).assertAllowed("10.0.0.5"));
        assertDoesNotThrow(() -> guard(new AppProperties.TargetGuard()).assertAllowed("8.8.8.8"));
    }

    @Test
    void whitelistModeOnlyAllowsListed() {
        AppProperties.TargetGuard cfg = new AppProperties.TargetGuard();
        cfg.setMode("whitelist");
        cfg.setWhitelist(java.util.List.of("192.168.1.0/24"));
        AddressGuard g = guard(cfg);
        assertDoesNotThrow(() -> g.assertAllowed("192.168.1.10"));
        assertThrows(SshErrorCode.SshException.class, () -> g.assertAllowed("192.168.2.10"));
        assertThrows(SshErrorCode.SshException.class, () -> g.assertAllowed("8.8.8.8"));
    }

    @Test
    void extraBlacklist() {
        AppProperties.TargetGuard cfg = new AppProperties.TargetGuard();
        cfg.setBlacklistExtra(java.util.List.of("203.0.113.0/24"));
        AddressGuard g = guard(cfg);
        assertThrows(SshErrorCode.SshException.class, () -> g.assertAllowed("203.0.113.5"));
        assertDoesNotThrow(() -> g.assertAllowed("198.51.100.7"));
    }

    @Test
    void unresolvableHostRejected() {
        assertThrows(SshErrorCode.SshException.class,
                () -> guard(new AppProperties.TargetGuard()).assertAllowed("nonexistent.invalid.webshell"));
    }
}
