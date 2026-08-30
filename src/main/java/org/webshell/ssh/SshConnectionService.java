package org.webshell.ssh;

import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.PTYMode;
import net.schmizz.sshj.connection.channel.direct.Session;
import net.schmizz.sshj.connection.channel.direct.SessionChannel;
import net.schmizz.sshj.transport.TransportException;
import net.schmizz.sshj.transport.verification.HostKeyVerifier;
import net.schmizz.sshj.userauth.UserAuthException;
import net.schmizz.sshj.userauth.keyprovider.KeyProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialRecord;
import org.webshell.domain.HostEntity;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * SSHJ 封装：终端（PTY+shell）、批量执行（exec 通道）、连通性测试共用同一套
 * 地址防护（S5）、TOFU 指纹校验（S4/F2.3）与 keepalive（F3.5）。
 */
@Service
public class SshConnectionService {

    private static final Logger log = LoggerFactory.getLogger(SshConnectionService.class);

    private final AppProperties props;
    private final AddressGuard addressGuard;

    public SshConnectionService(AppProperties props, AddressGuard addressGuard) {
        this.props = props;
        this.addressGuard = addressGuard;
    }

    public interface FingerprintPersister {
        /** 首次连接成功（TOFU）时回写指纹 */
        void persist(Long hostId, String fingerprint);
    }

    private record Connected(SSHClient client, String fingerprint) {}

    private Connected connect(HostEntity host, CredentialRecord cred, FingerprintPersister persister) {
        addressGuard.assertAllowed(host.getHostname());

        String expected = host.getHostKeyFingerprint();
        String[] captured = new String[1];

        SSHClient client = new SSHClient();
        try {
            client.setConnectTimeout(10_000);
            client.setRemoteCharset(StandardCharsets.UTF_8);
        } catch (Exception ignore) {
        }

        // TOFU：已有指纹则必须匹配；首次连接先接受，成功后回写（F2.3）
        client.addHostKeyVerifier(new HostKeyVerifier() {
            @Override
            public boolean verify(String hostname, int port, PublicKey key) {
                synchronized (captured) {
                    captured[0] = FingerprintUtil.sha256(key);
                }
                return expected == null || expected.equalsIgnoreCase(captured[0]);
            }

            @Override
            public List<String> findExistingAlgorithms(String hostname, int port) {
                return List.of();
            }
        });

        try {
            client.connect(host.getHostname(), host.getPort());
        } catch (IOException e) {
            closeQuietly(client);
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            if (root instanceof UserAuthException) {
                throw new SshErrorCode.SshException(SshErrorCode.AUTH_FAILED, null, e);
            }
            String msg = root instanceof ConnectException ce ? ce.getMessage() : null;
            throw new SshErrorCode.SshException(SshErrorCode.HOST_UNREACHABLE, msg, e);
        }

        try {
            client.getConnection().getKeepAlive().setKeepAliveInterval(props.getTerminal().getSshKeepaliveSec());
            switch (cred.type()) {
                case PASSWORD -> client.authPassword(host.getSshUsername(), cred.secret());
                case KEY -> client.authPublickey(host.getSshUsername(), loadKeyProvider(client, cred));
            }
        } catch (UserAuthException e) {
            closeQuietly(client);
            throw new SshErrorCode.SshException(SshErrorCode.AUTH_FAILED, null, e);
        } catch (TransportException e) {
            closeQuietly(client);
            throw new SshErrorCode.SshException(SshErrorCode.HOST_UNREACHABLE, null, e);
        } catch (SshErrorCode.SshException e) {
            closeQuietly(client);
            throw e;
        } catch (Exception e) {
            closeQuietly(client);
            throw new SshErrorCode.SshException(SshErrorCode.HOST_UNREACHABLE, null, e);
        }

        String fp;
        synchronized (captured) {
            fp = captured[0];
        }
        if (expected == null && fp != null && persister != null) {
            persister.persist(host.getId(), fp);
        }
        return new Connected(client, fp);
    }

    private KeyProvider loadKeyProvider(SSHClient client, CredentialRecord cred) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("webshell-key", ".pem");
            Files.writeString(tmp, cred.secret(), StandardCharsets.UTF_8);
            String passphrase = cred.passphrase();
            if (passphrase == null || passphrase.isEmpty()) {
                return client.loadKeys(tmp.toString());
            }
            return client.loadKeys(tmp.toString(), passphrase.toCharArray());
        } catch (IOException e) {
            // 私钥内容无法解析 / passphrase 错误
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            throw new SshErrorCode.SshException(SshErrorCode.KEY_INVALID,
                    root.getMessage() == null ? e.getMessage() : root.getMessage(), e);
        } finally {
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (IOException ignore) {}
        }
    }

    /** 打开交互终端（PTY + shell） */
    public TerminalSshHandle openTerminal(HostEntity host, CredentialRecord cred, int cols, int rows,
                                          FingerprintPersister persister) {
        Connected c = connect(host, cred, persister);
        try {
            Session session = c.client().startSession();
            SessionChannel channel = (SessionChannel) session;
            channel.allocatePTY("xterm-256color", Math.max(cols, 10), Math.max(rows, 4), 0, 0,
                    Map.<PTYMode, Integer>of());
            Session.Shell shell = channel.startShell();
            return new TerminalSshHandle(c.client(), channel, shell, c.fingerprint());
        } catch (Exception e) {
            closeQuietly(c.client());
            throw new SshErrorCode.SshException(SshErrorCode.HOST_UNREACHABLE, "打开 shell 通道失败: " + e.getMessage(), e);
        }
    }

    /** 连通性测试：连接 + 认证后立即断开，返回指纹（POST /api/hosts/{id}/test） */
    public String testConnection(HostEntity host, CredentialRecord cred, FingerprintPersister persister) {
        Connected c = connect(host, cred, persister);
        try {
            Session session = c.client().startSession();
            session.close();
        } catch (Exception ignore) {
        } finally {
            closeQuietly(c.client());
        }
        return c.fingerprint();
    }

    /** 非交互执行（批量执行）：独立连接 + exec 通道，收集 stdout/stderr/exit code（F6.2） */
    public ExecResult exec(HostEntity host, CredentialRecord cred, String command, int timeoutSec,
                           long outputLimit, FingerprintPersister persister) {
        long start = System.currentTimeMillis();
        Connected c = null;
        try {
            c = connect(host, cred, persister);
            Session session = c.client().startSession();
            Session.Command cmd = session.exec(command);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            boolean[] truncated = {false};
            Thread tOut = Thread.ofVirtual().start(() -> pump(cmd.getInputStream(), out, outputLimit, truncated));
            Thread tErr = Thread.ofVirtual().start(() -> pump(cmd.getErrorStream(), err, outputLimit, truncated));

            boolean finished = false;
            try {
                cmd.join(timeoutSec, TimeUnit.SECONDS);
                finished = !cmd.isOpen(); // join 返回后通道仍打开 = 超时
            } catch (net.schmizz.sshj.connection.ConnectionException e) {
                finished = true;
            }
            if (!finished) {
                try { cmd.close(); } catch (Exception ignore) {}
            }
            joinQuietly(tOut);
            joinQuietly(tErr);
            Integer exit = finished ? cmd.getExitStatus() : null;
            long duration = System.currentTimeMillis() - start;
            return new ExecResult(exit,
                    out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8),
                    !finished, duration, truncated[0]);
        } catch (SshErrorCode.SshException e) {
            throw e;
        } catch (Exception e) {
            log.warn("exec 异常: {}", e.toString());
            return new ExecResult(null, "", "", false, System.currentTimeMillis() - start, false);
        } finally {
            if (c != null) closeQuietly(c.client());
        }
    }

    private void pump(InputStream in, ByteArrayOutputStream sink, long limit, boolean[] truncated) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (sink.size() < limit) {
                    int room = (int) Math.min(n, limit - sink.size());
                    sink.write(buf, 0, room);
                    if (room < n) truncated[0] = true;
                } else {
                    truncated[0] = true;
                }
            }
        } catch (IOException ignore) {
            // 通道关闭即结束
        }
    }

    private void joinQuietly(Thread t) {
        try { t.join(5000); } catch (InterruptedException ignore) { Thread.currentThread().interrupt(); }
    }

    private void closeQuietly(SSHClient client) {
        try { client.disconnect(); } catch (Exception ignore) {}
    }
}
