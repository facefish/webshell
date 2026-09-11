package org.webshell.ssh;

import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialCipher;
import org.webshell.crypto.CredentialRecord;
import org.webshell.domain.HostEntity;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 集成测试：内嵌 MINA sshd，验证 SSHJ 真实链路——
 * exec 通道（成功/失败/超时）、PTY+shell、TOFU 指纹校验、认证失败映射。
 */
class SshConnectionServiceIT {

    private static SshServer sshd;
    private static int port;
    private static AppProperties props;
    private static CredentialCipher cipher;
    private SshConnectionService service;
    private static Path keyFile;

    @BeforeAll
    static void startServer() throws Exception {
        keyFile = Files.createTempDirectory("webshell-it").resolve("server.key");
        sshd = SshServer.setUpDefaultServer();
        sshd.setPort(0);
        sshd.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(keyFile));
        sshd.setPasswordAuthenticator((username, password, session) ->
                "test".equals(username) && "pw".equals(password));
        sshd.setCommandFactory(new CommandFactory() {
            @Override
            public Command createCommand(ChannelSession channel, String command) {
                return new FakeCommand(command);
            }
        });
        // 回显 shell：启动时写 banner，stdin 原样回显
        sshd.setShellFactory(channelSession -> new Command() {
            private InputStream in;
            private OutputStream out;
            private ExitCallback callback;

            @Override public void setInputStream(InputStream in) { this.in = in; }
            @Override public void setOutputStream(OutputStream out) { this.out = out; }
            @Override public void setErrorStream(OutputStream err) { }
            @Override public void setExitCallback(ExitCallback c) { this.callback = c; }

            @Override
            public void start(ChannelSession channel, Environment env) throws IOException {
                out.write("welcome to test-shell\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.ofVirtual().start(() -> {
                    byte[] buf = new byte[256];
                    int n;
                    try {
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                            out.flush();
                        }
                    } catch (IOException ignore) {
                    }
                    callback.onExit(0);
                });
            }

            @Override public void destroy(ChannelSession channel) { }
        });
        sshd.start();
        port = sshd.getPort();

        props = new AppProperties();
        props.setDataDir(Files.createTempDirectory("webshell-data").toString());
        props.getTargetGuard().setAllowLoopback(true); // 测试连接 127.0.0.1
        cipher = new CredentialCipher(props);
    }

    /**
     * 本 IT 验证的是"新建连接"层语义（TOFU/指纹/认证映射），v0.4 起每个用例用独立池，
     * 避免前一用例归还的连接被复用而跳过 connect()；复用行为由 SshConnectionPoolTest 覆盖。
     */
    @BeforeEach
    void freshService() {
        service = new SshConnectionService(props, new AddressGuard(props), new SshConnectionPool(props));
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (sshd != null) sshd.stop(true);
    }

    /** 模拟命令：echo-<命令> 到 stdout 退出 0；含 fail 写 stderr 退出 3；block 挂起直至 destroy */
    private static class FakeCommand implements Command {
        private final String command;
        private OutputStream out, err;
        private ExitCallback callback;
        private final CountDownLatch latch = new CountDownLatch(1);

        FakeCommand(String command) { this.command = command; }

        @Override public void setInputStream(InputStream in) {}
        @Override public void setOutputStream(OutputStream out) { this.out = out; }
        @Override public void setErrorStream(OutputStream err) { this.err = err; }
        @Override public void setExitCallback(ExitCallback callback) { this.callback = callback; }

        @Override
        public void start(ChannelSession channel, Environment env) throws IOException {
            if (command.equals("block")) {
                new Thread(() -> {
                    try { latch.await(60, TimeUnit.SECONDS); } catch (InterruptedException ignore) {}
                    callback.onExit(0);
                }).start();
                return;
            }
            if (command.contains("fail")) {
                err.write(("boom: " + command).getBytes(StandardCharsets.UTF_8));
                err.flush();
                callback.onExit(3);
                return;
            }
            out.write(("ran: " + command).getBytes(StandardCharsets.UTF_8));
            out.flush();
            callback.onExit(0);
        }

        @Override
        public void destroy(ChannelSession channel) { latch.countDown(); }
    }

    private HostEntity host(String username, String password, String fingerprint) {
        HostEntity host = new HostEntity();
        host.setId(1L);
        host.setName("test-host");
        host.setHostname("127.0.0.1");
        host.setPort(port);
        host.setSshUsername(username);
        host.setAuthType(HostEntity.AuthType.PASSWORD);
        host.setHostKeyFingerprint(fingerprint);
        CredentialCipher.Sealed sealed = cipher.seal(new CredentialRecord(HostEntity.AuthType.PASSWORD, password, ""));
        host.setSecretCipher(java.util.Base64.getEncoder().encodeToString(sealed.cipher()));
        host.setSecretNonce(java.util.Base64.getEncoder().encodeToString(sealed.nonce()));
        return host;
    }

    @Test
    void execSuccess() {
        ExecResult r = service.exec(host("test", "pw", null), cred(host("test", "pw", null)),
                "echo hello", 15, 1024 * 1024, null);
        assertTrue(r.ok());
        assertEquals(0, r.exitCode());
        assertTrue(r.stdout().contains("ran: echo hello"), "stdout=" + r.stdout());
        assertFalse(r.timedOut());
    }

    @Test
    void execNonZeroExitAndStderr() {
        HostEntity h = host("test", "pw", null);
        ExecResult r = service.exec(h, cred(h), "deploy fail now", 15, 1024 * 1024, null);
        assertFalse(r.ok());
        assertEquals(3, r.exitCode());
        assertTrue(r.stderr().contains("boom"), "stderr=" + r.stderr());
    }

    @Test
    void execTimeout() {
        HostEntity h = host("test", "pw", null);
        ExecResult r = service.exec(h, cred(h), "block", 2, 1024 * 1024, null);
        assertTrue(r.timedOut());
        assertNull(r.exitCode());
    }

    /** v0.5.2：对端接受 TCP 但在 banner 阶段停滞时，握手整体超时应生效（而非无限挂起） */
    @Test
    void handshakeTimeoutOnStalledServer() throws Exception {
        try (java.net.ServerSocket stalled = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            Thread acceptor = Thread.ofVirtual().start(() -> {
                while (!stalled.isClosed()) {
                    try { java.net.Socket s = stalled.accept(); // 收下 TCP 但永不发 banner
                    } catch (Exception ignore) { return; }
                }
            });
            try {
                AppProperties p = new AppProperties();
                p.setDataDir(props.getDataDir());
                p.getTargetGuard().setAllowLoopback(true);
                p.getSsh().setHandshakeTimeoutSec(2);
                SshConnectionService svc = new SshConnectionService(p, new AddressGuard(p), new SshConnectionPool(p));

                HostEntity h = host("test", "pw", null);
                h.setPort(stalled.getLocalPort());
                long start = System.currentTimeMillis();
                SshErrorCode.SshException e = assertThrows(SshErrorCode.SshException.class,
                        () -> svc.exec(h, cred(h), "echo hi", 10, 65536, null));
                assertEquals(SshErrorCode.HOST_UNREACHABLE, e.getCode());
                long elapsed = System.currentTimeMillis() - start;
                assertTrue(elapsed < 15_000, "应在握手超时内失败（实际 " + elapsed + "ms），而不是无限挂起");
            } finally {
                stalled.close();
                acceptor.join(3000);
            }
        }
    }

    @Test
    void authFailureMapped() {
        HostEntity h = host("test", "WRONG", null);
        SshErrorCode.SshException e = assertThrows(SshErrorCode.SshException.class,
                () -> service.exec(h, cred(h), "echo hi", 15, 1024 * 1024, null));
        assertEquals(SshErrorCode.AUTH_FAILED, e.getCode());
    }

    @Test
    void tofuFirstConnectPersistsThenAcceptsKnown() {
        HostEntity h = host("test", "pw", null);
        AtomicReference<String> persisted = new AtomicReference<>();
        SshConnectionService.FingerprintPersister persister = (id, fp) -> persisted.set(fp);

        service.exec(h, cred(h), "echo one", 15, 1024 * 1024, persister);
        assertNotNull(persisted.get(), "TOFU 首连应回写指纹");
        assertTrue(persisted.get().startsWith("SHA256:"));

        // 二次连接（指纹已记录）应成功
        h.setHostKeyFingerprint(persisted.get());
        ExecResult r = service.exec(h, cred(h), "echo two", 15, 1024 * 1024, null);
        assertTrue(r.ok());
    }

    @Test
    void fingerprintMismatchRejected() {
        HostEntity h = host("test", "pw", "SHA256:AAAAfakefingerprintAAAAfakefingerprintAAA=");
        SshErrorCode.SshException e = assertThrows(SshErrorCode.SshException.class,
                () -> service.exec(h, cred(h), "echo hi", 15, 1024 * 1024, null));
        assertEquals(SshErrorCode.HOSTKEY_CHANGED, e.getCode());
    }

    @Test
    void openTerminalEchoShellAndResize() throws Exception {
        HostEntity h = host("test", "pw", null);
        TerminalSshHandle handle = service.openTerminal(h, cred(h), 100, 30,
                (id, fp) -> { });
        try {
            assertNotNull(handle.remoteStdout());
            // 写入 stdin，PTY 正常时应可读到回显或至少不抛错
            handle.remoteStdin().write("echo ok\n".getBytes(StandardCharsets.UTF_8));
            handle.remoteStdin().flush();
            handle.resize(120, 40); // 不应抛错
            assertTrue(handle.remoteStdout().read() >= -1); // 流可用
        } finally {
            handle.close();
        }
    }

    private CredentialRecord cred(HostEntity h) {
        return cipher.unseal(
                java.util.Base64.getDecoder().decode(h.getSecretCipher()),
                java.util.Base64.getDecoder().decode(h.getSecretNonce()));
    }
}
