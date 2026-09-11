package org.webshell.ssh;

import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.PTYMode;
import net.schmizz.sshj.connection.channel.direct.Session;
import net.schmizz.sshj.connection.channel.direct.SessionChannel;
import net.schmizz.sshj.transport.TransportException;
import net.schmizz.sshj.transport.verification.HostKeyVerifier;
import net.schmizz.sshj.sftp.SFTPClient;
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
    private final SshConnectionPool pool;

    public SshConnectionService(AppProperties props, AddressGuard addressGuard, SshConnectionPool pool) {
        this.props = props;
        this.addressGuard = addressGuard;
        this.pool = pool;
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
        // 指纹不匹配标志：verify 返回 false 会让 SSHJ 在 connect() 抛 TransportException，
        // 靠该标志把它与网络不可达区分开，否则 HOSTKEY_CHANGED 永远不会触发（v0.5.2）
        boolean[] mismatch = new boolean[1];

        SSHClient client = new SSHClient();
        try {
            client.setConnectTimeout(props.getSsh().getTcpConnectTimeoutMs());
            // 握手整体超时（v0.5.2）：SSHJ 在 onConnect() 时把该值 setSoTimeout 到 socket，
            // 覆盖 banner/kex/认证阶段的读阻塞；认证成功后再恢复为无限阻塞（长连接靠 keepalive）
            client.setTimeout(props.getSsh().getHandshakeTimeoutSec() * 1000);
            client.setRemoteCharset(StandardCharsets.UTF_8);
        } catch (Exception ignore) {
        }

        // TOFU：已有指纹则必须匹配；首次连接先接受，成功后回写（F2.3）
        client.addHostKeyVerifier(new HostKeyVerifier() {
            @Override
            public boolean verify(String hostname, int port, PublicKey key) {
                String fp = FingerprintUtil.sha256(key);
                synchronized (captured) {
                    captured[0] = fp;
                }
                if (expected != null && !expected.equalsIgnoreCase(fp)) {
                    mismatch[0] = true;
                    return false;
                }
                return true;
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
            if (mismatch[0]) {
                throw new SshErrorCode.SshException(SshErrorCode.HOSTKEY_CHANGED, null, e);
            }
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

        // 认证成功：解除握手期的读超时，恢复长连接的无限阻塞读（v0.5.2）
        try {
            if (client.getSocket() != null) client.getSocket().setSoTimeout(0);
        } catch (Exception ignore) {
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

    /** 从池借用；池空（或未启用）时按原路径新建（AddressGuard S5 + TOFU S4 + keepalive 照旧） */
    private SSHClient acquire(HostEntity host, CredentialRecord cred, FingerprintPersister persister) {
        SSHClient pooled = pool.borrow(host.getId());
        if (pooled != null) return pooled;
        return connect(host, cred, persister).client();
    }

    /** 主机信息/凭据变更或删除时失效其池化连接（由 HostService 调用） */
    public void invalidateHost(Long hostId) {
        pool.invalidate(hostId);
    }

    private KeyProvider loadKeyProvider(SSHClient client, CredentialRecord cred) {
        try {
            // v0.5.2：私钥内存加载（格式探测 + Reader 初始化），不再写临时文件
            return SshKeyLoader.load(cred.secret(), cred.passphrase());
        } catch (IOException e) {
            // 私钥内容无法解析 / passphrase 错误
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            throw new SshErrorCode.SshException(SshErrorCode.KEY_INVALID,
                    root.getMessage() == null ? e.getMessage() : root.getMessage(), e);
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

    /** 打开 SFTP 通道（F7）：经连接池借用/新建（v0.4），close 时归还空闲池 */
    public SftpChannel openSftp(HostEntity host, CredentialRecord cred, FingerprintPersister persister) {
        SSHClient client = null;
        try {
            client = acquire(host, cred, persister);
            SFTPClient sftp = client.newSFTPClient();
            final Long hostId = host.getId();
            final SSHClient held = client;
            return new SftpChannel(sftp, healthy -> pool.release(hostId, held, healthy));
        } catch (Exception e) {
            if (client != null) pool.release(host.getId(), client, false);
            throw new SshErrorCode.SshException(SshErrorCode.HOST_UNREACHABLE, "打开 SFTP 通道失败: " + e.getMessage(), e);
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

    /** 非交互执行（批量执行）：exec 通道，收集 stdout/stderr/exit code（F6.2）；v0.4 起连接经池复用 */
    public ExecResult exec(HostEntity host, CredentialRecord cred, String command, int timeoutSec,
                           long outputLimit, FingerprintPersister persister) {
        return exec(host, cred, command, timeoutSec, outputLimit, persister, () -> false);
    }

    /** v0.8（F12）：带取消源的 exec——等待远端命令由整段 join(timeout) 改为 ≤250ms 分片轮询，
     *  取消命中即关闭通道返回 cancelled=true（BatchService 将该结果行判 CANCELLED）。
     *  超时语义不变（deadline 一次性判定，分片只是粒度细化）。 */
    public ExecResult exec(HostEntity host, CredentialRecord cred, String command, int timeoutSec,
                           long outputLimit, FingerprintPersister persister,
                           java.util.function.BooleanSupplier cancelled) {
        long start = System.currentTimeMillis();
        SSHClient client = null;
        boolean healthy = true;
        try {
            client = acquire(host, cred, persister);
            Session session = client.startSession();
            try {
                Session.Command cmd = session.exec(command);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                boolean[] truncated = {false};
                Thread tOut = Thread.ofVirtual().start(() -> pump(cmd.getInputStream(), out, outputLimit, truncated));
                Thread tErr = Thread.ofVirtual().start(() -> pump(cmd.getErrorStream(), err, outputLimit, truncated));

                long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
                boolean finished = false;
                boolean aborted = false;
                // v0.8 修正：SSHJ 的 join(timeout) 超时是抛 ConnectionException("Timeout expired")
                // 而非正常返回（原先"join 返回后通道仍打开 = 超时"的假设不成立——超时永远走
                // catch 被误判成命令结束，timedOut 恒 false；IT 的 execTimeout 长期失败即此因）。
                // 现以 isOpen() 区分：切片到点通道仍开 → 继续轮询取消/截止；通道关闭（含错误关闭）→ 结束。
                while (true) {
                    if (cancelled.getAsBoolean()) {
                        aborted = true;
                        break;
                    }
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break; // 超时路径：通道仍打开
                    try {
                        cmd.join(Math.min(remain, 250), TimeUnit.MILLISECONDS);
                        finished = true; // 正常返回 = 通道已关闭
                    } catch (net.schmizz.sshj.connection.ConnectionException e) {
                        finished = !cmd.isOpen(); // 切片到点抛超时异常时通道仍打开
                    }
                    if (finished) break;
                }
                if (!finished) {
                    try { cmd.close(); } catch (Exception ignore) {} // 超时或取消：中止远端命令
                }
                joinQuietly(tOut);
                joinQuietly(tErr);
                Integer exit = finished ? cmd.getExitStatus() : null;
                long duration = System.currentTimeMillis() - start;
                return new ExecResult(exit,
                        out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8),
                        !finished && !aborted, duration, truncated[0], null, aborted);
            } finally {
                // 池化前提：用毕关闭 session 通道，连接归零后才可复用
                try { session.close(); } catch (Exception ignore) {}
            }
        } catch (SshErrorCode.SshException e) {
            throw e; // acquire() 中 connect 失败，连接已由 connect 自行清理
        } catch (Exception e) {
            healthy = false;
            log.warn("exec 异常: {}", e.toString());
            return new ExecResult(null, "", "", false, System.currentTimeMillis() - start, false, e.toString());
        } finally {
            if (client != null) pool.release(host.getId(), client, healthy);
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
