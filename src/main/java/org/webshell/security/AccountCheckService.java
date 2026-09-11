package org.webshell.security;

import org.springframework.stereotype.Service;
import org.webshell.config.AppProperties;
import org.webshell.domain.UserEntity;
import org.webshell.repo.UserRepo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 账号时效快照缓存（v0.6.8）：登录时固化进 Session 的 AppUserDetails（role/enabled）
 * 在管理员停用/降权/重置密码后不会自动失效，旧会话最长可存活到 session 超时（12h）。
 * 逐请求复核每请求一次 DB 查询过重，这里用短 TTL 缓存 + 变更路径主动逐出：
 * UserController.update 等变更后立即 evict，下一次请求必然重读 DB——立即生效；
 * TTL 只兜底未被 evict 覆盖的路径（如直接改库）。
 */
@Service
public class AccountCheckService {

    /** enabled/role/凭证纪元的即时快照；role=null 表示用户已不存在（按停用处理） */
    public record Snapshot(boolean enabled, UserEntity.Role role, long pwdEpoch, long checkedAtMs) {}

    private final UserRepo userRepo;
    private final AppProperties props;
    private final Map<Long, Snapshot> cache = new ConcurrentHashMap<>();

    public AccountCheckService(UserRepo userRepo, AppProperties props) {
        this.userRepo = userRepo;
        this.props = props;
    }

    public Snapshot snapshot(Long userId) {
        long now = System.currentTimeMillis();
        Snapshot cached = cache.get(userId);
        if (cached != null && now - cached.checkedAtMs() < ttlMs()) return cached;
        Snapshot fresh = userRepo.findById(userId)
                .map(u -> new Snapshot(u.isEnabled(), u.getRole(), epochOf(u), now))
                .orElse(new Snapshot(false, null, 0, now));
        cache.put(userId, fresh);
        return fresh;
    }

    /** 变更路径（停用/降权/改密/删除）后调用：下一次请求立即按最新 DB 状态复核 */
    public void evict(Long userId) {
        cache.remove(userId);
    }

    private long ttlMs() {
        return props.getSecurity().getAccountCheckSec() * 1000L;
    }

    public static long epochOf(UserEntity u) {
        return u.getPwdChangedAt() == null ? 0 : u.getPwdChangedAt().getEpochSecond();
    }
}
