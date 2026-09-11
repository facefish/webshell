package org.webshell.domain;

import java.time.Instant;

/**
 * v0.6.8 用户列表投影：用户管理页只展示 6 个安全字段，
 * passwordHash / TOTP 密文 / 恢复码哈希不再随 findAll 进堆。
 */
public interface UserListRow {
    Long getId();
    String getUsername();
    UserEntity.Role getRole();
    boolean isEnabled();
    boolean isTotpEnabled();
    Instant getCreatedAt();
}
