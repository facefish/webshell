package org.webshell.ssh;

import jakarta.annotation.PreDestroy;
import net.schmizz.sshj.SSHClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.webshell.config.AppProperties;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * SSH 连接复用池（v0.4）：批量 exec 与 SFTP 操作释放后的空闲连接缓存。
 *
 * 语义是"borrow-release 空闲缓存"而非阻塞池：borrow 池空即返回 null（调用方按原路径新建，
 * 绝不等待），release 超容量即断开——与批量全局信号量（S13）配合无环形等待。
 * 池内连接创建时已过 AddressGuard（S5）与 TOFU（S4）校验，并带 keepalive（F3.5），
 * 语义等价于一条长生命周期的终端连接；主机信息/凭据变更由 HostService 调用 invalidate 整体失效。
 */
@Service
public class SshConnectionPool {

    private static final Logger log = LoggerFactory.getLogger(SshConnectionPool.class);

    private record Idle(SSHClient client, long idleSince) {}

    private final AppProperties props;
    private final Map<Long, Deque<Idle>> idleByHost = new ConcurrentHashMap<>();

    /** 空闲总数（与各队列长度一并由 synchronized(this) 保护；临界区内无网络 IO） */
    private int totalIdle;

    public SshConnectionPool(AppProperties props) {
        this.props = props;
    }

    /** 借用：命中"健康且未过期"的空闲连接则复用；池空/未启用返回 null，由调用方新建 */
    public SSHClient borrow(Long hostId) {
        if (hostId == null || !enabled()) return null;
        Deque<Idle> q = idleByHost.get(hostId);
        if (q == null) return null;
        List<SSHClient> toClose = new ArrayList<>();
        SSHClient hit;
        synchronized (this) {
            Idle e;
            hit = null;
            while ((e = q.poll()) != null) {
                totalIdle--;
                if (usable(e)) { hit = e.client(); break; }
                toClose.add(e.client()); // 断开留在锁外（v0.5.3：临界区内不做网络 IO）
            }
        }
        toClose.forEach(this::disconnectQuietly);
        return hit;
    }

    /** 归还：调用方报告健康、连接仍在、且各上限未满时缓存复用；否则立即断开 */
    public void release(Long hostId, SSHClient client, boolean callerHealthy) {
        if (client == null) return;
        if (hostId == null) {
            disconnectQuietly(client);
            return;
        }
        synchronized (this) {
            if (callerHealthy && enabled() && client.isConnected()
                    && props.getSshPool().getMaxIdleSec() > 0
                    && sizeOf(hostId) < props.getSshPool().getMaxIdlePerHost()
                    && totalIdle < props.getSshPool().getMaxTotalIdle()) {
                idleByHost.computeIfAbsent(hostId, k -> new ConcurrentLinkedDeque<>())
                        .add(new Idle(client, System.currentTimeMillis()));
                totalIdle++;
                return;
            }
        }
        disconnectQuietly(client);
    }

    /**
     * 整体失效某主机的空闲连接（主机信息/凭据变更、主机删除时调用）。
     * v0.6.1：map 移除移入锁内——原先 remove 在锁外执行，与 release 的 computeIfAbsent 存在交错
     * 窗口（invalidate 拿走旧队列后 release 新建队列入池，invalidate 随后的 totalIdle-- 会把新
     * 连接的计数抵消掉，计数漂移为负导致 max-total-idle 上限失效）。断开仍在锁外（临界区内无网络 IO）。
     */
    public void invalidate(Long hostId) {
        if (hostId == null) return;
        List<SSHClient> toClose = new ArrayList<>();
        Deque<Idle> q;
        synchronized (this) {
            q = idleByHost.remove(hostId);
            if (q == null) return;
            Idle e;
            while ((e = q.poll()) != null) {
                totalIdle--;
                toClose.add(e.client()); // 断开留在锁外（v0.5.3：临界区内不做网络 IO）
            }
        }
        toClose.forEach(this::disconnectQuietly);
        if (!toClose.isEmpty()) log.debug("连接池失效主机 #{}：断开 {} 条空闲连接", hostId, toClose.size());
    }

    /** 周期清理超时空闲连接（与借用时的过期校验互为兜底）。队头最旧，过期条目必在头部。 */
    @Scheduled(fixedDelay = 30_000)
    public void sweep() {
        if (!enabled()) return;
        long now = System.currentTimeMillis();
        List<SSHClient> toClose = new ArrayList<>();
        synchronized (this) {
            for (Deque<Idle> q : idleByHost.values()) {
                Idle e;
                while ((e = q.peek()) != null && expired(e, now)) {
                    q.poll();
                    totalIdle--;
                    toClose.add(e.client());
                }
            }
        }
        toClose.forEach(this::disconnectQuietly);
    }

    @PreDestroy
    public void shutdown() {
        List<SSHClient> toClose = new ArrayList<>();
        synchronized (this) {
            idleByHost.values().forEach(q -> q.forEach(i -> toClose.add(i.client())));
            idleByHost.clear();
            totalIdle = 0;
        }
        toClose.forEach(this::disconnectQuietly);
    }

    /** 当前空闲连接总数（测试观测用） */
    int idleTotal() {
        synchronized (this) {
            return totalIdle;
        }
    }

    private boolean enabled() {
        return props.getSshPool().isEnabled();
    }

    private boolean usable(Idle e) {
        return e.client().isConnected() && !expired(e, System.currentTimeMillis());
    }

    private boolean expired(Idle e, long now) {
        return now - e.idleSince() >= props.getSshPool().getMaxIdleSec() * 1000L;
    }

    private int sizeOf(Long hostId) {
        Deque<Idle> q = idleByHost.get(hostId);
        return q == null ? 0 : q.size();
    }

    private void disconnectQuietly(SSHClient client) {
        try {
            client.disconnect();
        } catch (Exception ignore) {
            // 对端已关闭时的断开异常无需处理
        }
    }
}
