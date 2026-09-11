package org.webshell.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.webshell.config.AppProperties;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;
import org.webshell.service.AuditService;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.6.8 账号时效复核：登录时固化进 Session 的 role/enabled 快照，
 * 在停用/降权/改密后必须即时失效（否则旧会话最长 12h 仍持原权限）。
 */
class AccountCheckFilterTest {

    private final UserRepo userRepo = mock(UserRepo.class);
    private final AuditService audit = mock(AuditService.class);
    private final AppProperties props = new AppProperties();

    private AccountCheckService accountCheck;
    private AccountCheckFilter filter;

    private UserEntity entity;

    @BeforeEach
    void setUp() {
        accountCheck = new AccountCheckService(userRepo, props);
        filter = new AccountCheckFilter(accountCheck, audit, props);
        entity = new UserEntity();
        entity.setId(7L);
        entity.setUsername("alice");
        entity.setPasswordHash("x");
        entity.setRole(UserEntity.Role.USER);
        entity.setEnabled(true);
        entity.setPwdChangedAt(Instant.parse("2026-01-01T00:00:00Z"));
        when(userRepo.findById(7L)).thenReturn(Optional.of(entity));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new AppUserDetails(entity), null,
                        new AppUserDetails(entity).getAuthorities()));
    }

    private record Result(MockHttpServletResponse res, boolean chained) {}

    private Result run(MockHttpSession session) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setSession(session);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        return new Result(res, chain.getRequest() != null);
    }

    private static MockHttpSession sessionWithEpoch(long epoch) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute(AccountCheckFilter.EPOCH_ATTR, epoch);
        return s;
    }

    @Test
    void matchingAccountPasses() throws Exception {
        authenticate();
        Result r = run(sessionWithEpoch(entity.getPwdChangedAt().getEpochSecond()));
        assertTrue(r.chained(), "账号状态一致应放行");
        assertEquals(200, r.res().getStatus());
        verify(audit, never()).log(any(), any(), any());
    }

    @Test
    void legacySessionWithoutEpochStillPasses() throws Exception {
        // 升级前的存量会话没有纪元属性：跳过该项，避免升级即全员下线
        authenticate();
        Result r = run(new MockHttpSession());
        assertTrue(r.chained());
    }

    @Test
    void disabledAccountEvicted() throws Exception {
        authenticate();
        entity.setEnabled(false);
        Result r = run(sessionWithEpoch(entity.getPwdChangedAt().getEpochSecond()));
        assertFalse(r.chained(), "停用账号应被拦截");
        assertEquals(401, r.res().getStatus());
        assertTrue(r.res().getContentAsString().contains("ACCOUNT_INVALIDATED"));
        assertTrue(r.res().getContentAsString().contains("停用"));
        verify(audit).log(any(), eq("ACCOUNT_SESSION_EVICT"), contains("停用"));
    }

    @Test
    void demotedAdminEvicted() throws Exception {
        // 会话建立时是 ADMIN，管理员随后降权为 USER——会话快照仍是 ADMIN
        entity.setRole(UserEntity.Role.ADMIN);
        authenticate();
        entity.setRole(UserEntity.Role.USER);
        Result r = run(sessionWithEpoch(entity.getPwdChangedAt().getEpochSecond()));
        assertFalse(r.chained(), "降权后的旧会话应被踢出");
        assertEquals(401, r.res().getStatus());
        verify(audit).log(any(), eq("ACCOUNT_SESSION_EVICT"), contains("角色已变更"));
    }

    @Test
    void passwordEpochMismatchEvicted() throws Exception {
        authenticate();
        // 改密后纪元前移，旧会话记录的还是登录时的旧纪元
        Result r = run(sessionWithEpoch(entity.getPwdChangedAt().getEpochSecond() - 3600));
        assertFalse(r.chained(), "改密后其他会话应被踢出");
        assertEquals(401, r.res().getStatus());
        verify(audit).log(any(), eq("ACCOUNT_SESSION_EVICT"), contains("凭证已变更"));
    }

    @Test
    void deletedUserTreatedAsDisabled() throws Exception {
        when(userRepo.findById(7L)).thenReturn(Optional.empty());
        authenticate();
        Result r = run(sessionWithEpoch(0));
        assertFalse(r.chained());
        assertEquals(401, r.res().getStatus());
    }

    @Test
    void evictMakesNextCheckHitDbImmediately() throws Exception {
        authenticate();
        MockHttpSession s = sessionWithEpoch(entity.getPwdChangedAt().getEpochSecond());
        run(s); // 填充缓存
        // 管理员停用（写库）+ 主动逐出：即使 TTL 未到，下一请求立即看到新状态
        entity.setEnabled(false);
        accountCheck.evict(7L);
        Result r = run(new MockHttpSession());
        assertFalse(r.chained());
        assertEquals(401, r.res().getStatus());
    }

    @Test
    void cacheServesWithinTtlWithoutDbHit() throws Exception {
        authenticate();
        run(sessionWithEpoch(entity.getPwdChangedAt().getEpochSecond()));
        run(sessionWithEpoch(entity.getPwdChangedAt().getEpochSecond()));
        verify(userRepo, org.mockito.Mockito.times(1)).findById(7L);
    }

    @Test
    void zeroTtlDisablesCheck() throws Exception {
        props.getSecurity().setAccountCheckSec(0);
        authenticate();
        entity.setEnabled(false);
        Result r = run(sessionWithEpoch(0));
        assertTrue(r.chained(), "account-check-sec=0 时复核关闭");
        verify(userRepo, never()).findById(any());
    }

    @Test
    void anonymousRequestPasses() throws Exception {
        SecurityContextHolder.clearContext();
        Result r = run(new MockHttpSession());
        assertTrue(r.chained(), "未认证请求不经过账号复核（由授权链处理）");
    }
}
