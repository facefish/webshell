package org.webshell.security;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.webshell.domain.UserEntity;

import java.util.Collection;
import java.util.List;

/** 自定义 principal：携带 userId/role，供 WS 握手与各服务使用。 */
public class AppUserDetails implements UserDetails {

    private final Long id;
    private final String username;
    private final String passwordHash;
    private final UserEntity.Role role;
    private final boolean enabled;

    public AppUserDetails(UserEntity u) {
        this.id = u.getId();
        this.username = u.getUsername();
        this.passwordHash = u.getPasswordHash();
        this.role = u.getRole();
        this.enabled = u.isEnabled();
    }

    public Long getId() { return id; }
    public UserEntity.Role getRole() { return role; }
    public boolean isAdmin() { return role == UserEntity.Role.ADMIN; }

    @Override public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_" + role.name()));
    }
    @Override public String getPassword() { return passwordHash; }
    @Override public String getUsername() { return username; }
    @Override public boolean isAccountNonExpired() { return true; }
    @Override public boolean isAccountNonLocked() { return true; }
    @Override public boolean isCredentialsNonExpired() { return true; }
    @Override public boolean isEnabled() { return enabled; }
}
