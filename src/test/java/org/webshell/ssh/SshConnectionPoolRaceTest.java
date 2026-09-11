package org.webshell.ssh;

import net.schmizz.sshj.SSHClient;
import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * v0.6.1 连接池 invalidate/release 竞态回归：原先 invalidate 的队列 remove 在锁外执行，
 * 与 release 的 computeIfAbsent 交错后 totalIdle 计数被抵消漂移（max-total-idle 上限失效）。
 * 用 mock SSHClient 做纯池逻辑验证（无需真实网络）。
 */
class SshConnectionPoolRaceTest {

    private static AppProperties props() {
        AppProperties props = new AppProperties();
        props.getSshPool().setEnabled(true);
        props.getSshPool().setMaxIdlePerHost(50);
        props.getSshPool().setMaxTotalIdle(64);
        props.getSshPool().setMaxIdleSec(120);
        return props;
    }

    /** 不建真实连接的 mock：isConnected=true、disconnect 无操作 */
    private static SSHClient fakeClient() {
        SSHClient c = mock(SSHClient.class);
        when(c.isConnected()).thenReturn(true);
        try {
            doNothing().when(c).disconnect();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return c;
    }

    @Test
    void releaseAfterInvalidateKeepsNewConnectionAndCountConsistent() {
        SshConnectionPool pool = new SshConnectionPool(props());
        SSHClient stale = fakeClient();
        SSHClient fresh = fakeClient();

        pool.release(1L, stale, true);
        assertEquals(1, pool.idleTotal());
        pool.invalidate(1L); // 主机凭据变更：旧连接必须整体失效
        assertEquals(0, pool.idleTotal());

        // 变更后的新连接允许回流（借出的必须是新连接，不是已失效的旧连接）
        pool.release(1L, fresh, true);
        assertEquals(1, pool.idleTotal());
        SSHClient borrowed = pool.borrow(1L);
        assertSame(fresh, borrowed, "失效后归还得新连接应可复用");
        assertNotSame(stale, borrowed);
        assertEquals(0, pool.idleTotal());
    }

    /**
     * 并发一致性：多线程交替 release（各自新 client）与 invalidate，
     * 结束后借空池中所有连接，idleTotal 必须归零——修复前 totalIdle 漂移为负，
     * 排空后计数非零（且 max-total-idle 上限判断恒真）。
     */
    @Test
    void concurrentReleaseAndInvalidateKeepsTotalIdleConsistent() throws Exception {
        SshConnectionPool pool = new SshConnectionPool(props());
        int rounds = 200;
        int releasers = 4;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService exec = Executors.newFixedThreadPool(releasers + 1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < releasers; i++) {
                final long hostId = 1L + (i % 2);
                futures.add(exec.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (int r = 0; r < rounds; r++) {
                        pool.release(hostId, fakeClient(), true);
                    }
                }));
            }
            futures.add(exec.submit(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                for (int r = 0; r < rounds; r++) {
                    pool.invalidate(1L);
                    pool.invalidate(2L);
                }
            }));
            start.countDown();
            for (Future<?> f : futures) f.get(30, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }

        // 排空两台主机的池：实际借出的条数必须与计数一致，且计数归零
        int total = pool.idleTotal();
        int drained = 0;
        while (pool.borrow(1L) != null) drained++;
        while (pool.borrow(2L) != null) drained++;
        assertEquals(total, drained, "idleTotal 必须与实际池内条目一致（修复前漂移为负）");
        assertEquals(0, pool.idleTotal());
    }
}
