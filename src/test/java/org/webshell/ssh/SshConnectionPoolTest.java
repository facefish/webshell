package org.webshell.ssh;

import org.apache.sshd.server.SshServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.webshell.MiniSshd;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialCipher;
import org.webshell.crypto.CredentialRecord;
import org.webshell.domain.HostEntity;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 连接复用池（v0.4）：MiniSshd 按"成功认证次数"计真实新建连接数，
 * 验证 exec / SFTP 的复用、开关、失效、过期清扫与容量上限（详见 docs/优化方案-v0.4-SSH连接池.md）。
 */
class SshConnectionPoolTest {

    private static SshServer sshd;
    private static final AtomicInteger connections = new AtomicInteger();
    private static HostEntity host1;
    private static HostEntity host2;
    private static CredentialRecord cred;

    private record Stack(SshConnectionPool pool, SshConnectionService svc) {}

    @BeforeAll
    static void startServer() throws Exception {
        sshd = MiniSshd.create(0, Files.createTempDirectory("webshell-pool-home"), connections);
        sshd.start();

        AppProperties props = baseProps();
        CredentialCipher cipher = new CredentialCipher(props);
        CredentialCipher.Sealed sealed = cipher.seal(
                new CredentialRecord(HostEntity.AuthType.PASSWORD, "pw", ""));

        host1 = host(1L, sshd.getPort(), sealed);
        host2 = host(2L, sshd.getPort(), sealed);
        cred = new CredentialRecord(HostEntity.AuthType.PASSWORD, "pw", "");
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (sshd != null) sshd.stop(true);
    }

    // ---------- 复用 ----------

    @Test
    void execReusesPooledConnection() {
        Stack s = newStack(baseProps());
        int before = connections.get();
        ExecResult r1 = s.svc().exec(host1, cred, "echo a", 10, 65536, null);
        ExecResult r2 = s.svc().exec(host1, cred, "echo b", 10, 65536, null);
        assertTrue(r1.ok());
        assertTrue(r2.ok());
        assertEquals("ran: echo b", r2.stdout());
        assertEquals(before + 1, connections.get(), "两次 exec 应只新建 1 条连接");
        assertEquals(1, s.pool().idleTotal());
    }

    @Test
    void sftpChannelCloseReturnsConnectionToPool() throws Exception {
        Stack s = newStack(baseProps());
        int before = connections.get();
        try (SftpChannel ch = s.svc().openSftp(host1, cred, null)) {
            assertNotNull(ch.sftp().canonicalize("."));
        }
        try (SftpChannel ch = s.svc().openSftp(host1, cred, null)) {
            assertNotNull(ch.sftp().canonicalize("."));
        }
        assertEquals(before + 1, connections.get(), "两次 open-close 应只新建 1 条连接");
    }

    // ---------- 开关与失效 ----------

    @Test
    void disabledPoolConnectsEachTime() {
        AppProperties props = baseProps();
        props.getSshPool().setEnabled(false);
        Stack s = newStack(props);
        int before = connections.get();
        s.svc().exec(host1, cred, "echo x", 10, 65536, null);
        s.svc().exec(host1, cred, "echo y", 10, 65536, null);
        assertEquals(before + 2, connections.get(), "池关闭时应回到每次新建连接");
        assertEquals(0, s.pool().idleTotal());
    }

    @Test
    void zeroIdleSecDisablesReuse() {
        AppProperties props = baseProps();
        props.getSshPool().setMaxIdleSec(0);
        Stack s = newStack(props);
        int before = connections.get();
        s.svc().exec(host1, cred, "echo x", 10, 65536, null);
        s.svc().exec(host1, cred, "echo y", 10, 65536, null);
        assertEquals(before + 2, connections.get(), "max-idle-sec=0 等价关闭复用");
    }

    @Test
    void invalidateForcesFreshConnection() {
        Stack s = newStack(baseProps());
        int before = connections.get();
        s.svc().exec(host1, cred, "echo 1", 10, 65536, null);
        assertEquals(1, s.pool().idleTotal());
        s.svc().invalidateHost(1L);
        assertEquals(0, s.pool().idleTotal());
        s.svc().exec(host1, cred, "echo 2", 10, 65536, null);
        assertEquals(before + 2, connections.get(), "失效后应重新建连");
    }

    @Test
    void sweepDropsExpiredIdleEntries() throws Exception {
        AppProperties props = baseProps();
        props.getSshPool().setMaxIdleSec(1);
        Stack s = newStack(props);
        int before = connections.get();
        s.svc().exec(host1, cred, "echo once", 10, 65536, null);
        assertEquals(1, s.pool().idleTotal());

        Thread.sleep(1200); // 超过 max-idle-sec=1s
        s.pool().sweep();
        assertEquals(0, s.pool().idleTotal(), "清扫应断开超时空闲连接");

        s.svc().exec(host1, cred, "echo again", 10, 65536, null);
        assertEquals(before + 2, connections.get(), "过期后借用应重新建连");
    }

    // ---------- 容量上限 ----------

    @Test
    void perHostIdleCapRespectedUnderConcurrency() throws Exception {
        AppProperties props = baseProps();
        props.getSshPool().setMaxIdlePerHost(2);
        Stack s = newStack(props);
        int before = connections.get();

        int threads = 4;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ExecResult>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit((Callable<ExecResult>) () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return s.svc().exec(host1, cred, "echo c", 10, 65536, null);
                }));
            }
            for (Future<ExecResult> f : futures) {
                assertTrue(f.get(30, TimeUnit.SECONDS).ok(), "并发 exec 不应有死锁或失败");
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(connections.get() - before >= 1 && connections.get() - before <= threads,
                "并发借用可能各自新建，但不应超过线程数");
        assertTrue(s.pool().idleTotal() <= 2, "归还后空闲数不得超过 max-idle-per-host=2");
    }

    @Test
    void totalIdleCapAppliesAcrossHosts() {
        AppProperties props = baseProps();
        props.getSshPool().setMaxIdlePerHost(5);
        props.getSshPool().setMaxTotalIdle(1);
        Stack s = newStack(props);
        int before = connections.get();
        s.svc().exec(host1, cred, "echo h1", 10, 65536, null);
        s.svc().exec(host2, cred, "echo h2", 10, 65536, null);
        assertEquals(before + 2, connections.get(), "两台主机各建一条");
        assertEquals(1, s.pool().idleTotal(), "全局空闲不得超过 max-total-idle=1");
    }

    // ---------- 环境 ----------

    private static AppProperties baseProps() {
        AppProperties props = new AppProperties();
        try {
            props.setDataDir(Files.createTempDirectory("webshell-data").toString());
        } catch (Exception ignore) {
            // dataDir 仅用于凭据主密钥落盘路径
        }
        props.getTargetGuard().setAllowLoopback(true);
        return props;
    }

    private static Stack newStack(AppProperties props) {
        SshConnectionPool pool = new SshConnectionPool(props);
        return new Stack(pool, new SshConnectionService(props, new AddressGuard(props), pool));
    }

    private static HostEntity host(long id, int port, CredentialCipher.Sealed sealed) {
        HostEntity h = new HostEntity();
        h.setId(id);
        h.setName("pool-host-" + id);
        h.setHostname("127.0.0.1");
        h.setPort(port);
        h.setSshUsername("test");
        h.setAuthType(HostEntity.AuthType.PASSWORD);
        h.setSecretCipher(java.util.Base64.getEncoder().encodeToString(sealed.cipher()));
        h.setSecretNonce(java.util.Base64.getEncoder().encodeToString(sealed.nonce()));
        return h;
    }
}
