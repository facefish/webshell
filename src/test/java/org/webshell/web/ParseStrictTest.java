package org.webshell.web;

import org.junit.jupiter.api.Test;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v0.6.11 role/authType 严格解析：
 * 原先拼错的 role 静默降级为 USER、非 "KEY" 的 authType 一律归 PASSWORD
 * （KEY 主机传错值会静默改认证类型），现一律 400。
 */
class ParseStrictTest {

    @Test
    void parseRoleAcceptsKnownValues() {
        assertEquals(UserEntity.Role.ADMIN, UserController.parseRole("ADMIN"));
        assertEquals(UserEntity.Role.ADMIN, UserController.parseRole("admin"));
        assertEquals(UserEntity.Role.USER, UserController.parseRole("USER"));
        assertEquals(UserEntity.Role.USER, UserController.parseRole(" user "));
        assertEquals(UserEntity.Role.USER, UserController.parseRole(null)); // 创建时缺省普通用户
        assertEquals(UserEntity.Role.USER, UserController.parseRole(""));
    }

    @Test
    void parseRoleRejectsUnknownValue() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> UserController.parseRole("ADM1N"));
        assertTrue(e.getMessage().contains("ADMIN 或 USER"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> UserController.parseRole("superadmin"));
    }

    @Test
    void parseAuthAcceptsKnownValues() {
        assertEquals(HostEntity.AuthType.KEY, HostController.parseAuth("KEY"));
        assertEquals(HostEntity.AuthType.KEY, HostController.parseAuth("key"));
        assertEquals(HostEntity.AuthType.PASSWORD, HostController.parseAuth("PASSWORD"));
        assertEquals(HostEntity.AuthType.PASSWORD, HostController.parseAuth(null)); // 缺省密码认证
        assertEquals(HostEntity.AuthType.PASSWORD, HostController.parseAuth(" "));
    }

    @Test
    void parseAuthRejectsUnknownValue() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> HostController.parseAuth("k3y"));
        assertTrue(e.getMessage().contains("PASSWORD 或 KEY"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> HostController.parseAuth("pubkey"));
    }
}
