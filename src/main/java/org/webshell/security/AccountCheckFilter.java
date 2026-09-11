package org.webshell.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.webshell.config.AppProperties;
import org.webshell.service.AuditService;

import java.io.IOException;

/**
 * 账号时效复核（v0.6.8）：认证上下文来自登录时固化进 Session 的快照，
 * 管理员停用/降权/重置密码后旧会话原本仍有效到 session 超时（12h）。
 * 本过滤器在授权前核对 DB 快照（AccountCheckService，TTL 缓存 + 变更主动逐出）：
 * 停用/角色变更/凭证纪元不一致 → 失效会话并返回 401，前端回登录页。
 * 只覆盖 HTTP 请求；已建立的终端 WS 连接由变更路径直接调
 * TerminalManager.terminateUserSessions 强制下线（v0.6.9），不依赖本过滤器。
 */
@Component
public class AccountCheckFilter extends OncePerRequestFilter {

    /** 登录时写入会话的凭证纪元（AuthController.establishSession） */
    public static final String EPOCH_ATTR = "AUTH_EPOCH";

    private final AccountCheckService accountCheck;
    private final AuditService audit;
    private final AppProperties props;

    public AccountCheckFilter(AccountCheckService accountCheck, AuditService audit, AppProperties props) {
        this.accountCheck = accountCheck;
        this.audit = audit;
        this.props = props;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (props.getSecurity().getAccountCheckSec() > 0) {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && authentication.getPrincipal() instanceof AppUserDetails user) {
                String reason = evictionReason(request, user);
                if (reason != null) {
                    SecurityContextHolder.clearContext();
                    jakarta.servlet.http.HttpSession session = request.getSession(false);
                    if (session != null) session.invalidate();
                    audit.log(user, "ACCOUNT_SESSION_EVICT", reason);
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write(
                            "{\"code\":\"ACCOUNT_INVALIDATED\",\"message\":\"" + reason + "\"}");
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }

    /** 返回 null = 通过；非空 = 应踢出会话的原因（写审计与响应） */
    private String evictionReason(HttpServletRequest request, AppUserDetails user) {
        AccountCheckService.Snapshot snap = accountCheck.snapshot(user.getId());
        if (!snap.enabled()) return "账号已被停用";
        if (snap.role() != user.getRole()) return "账号角色已变更，请重新登录";
        // 旧版本升级前的存量会话没有纪元属性：跳过该项，避免升级即全员下线
        jakarta.servlet.http.HttpSession session = request.getSession(false);
        Object epoch = session == null ? null : session.getAttribute(EPOCH_ATTR);
        if (epoch instanceof Long loginEpoch && loginEpoch != snap.pwdEpoch()) {
            return "登录凭证已变更，请重新登录";
        }
        return null;
    }
}
