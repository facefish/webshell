package org.webshell;

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** 本地冒烟测试用 sshd：密码 test/pw，exec 输出 ran:<cmd>，shell 为回显 shell，SFTP 根=homeDir。 */
public class MiniSshd {

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        CountDownLatch stop = new CountDownLatch(1);
        SshServer sshd = create(port, Files.createTempDirectory("minissdh-home"));
        sshd.start();
        System.out.println("MiniSshd listening on " + port + " (test/pw)");
        stop.await();
    }

    /** 供集成测试复用：homeDir 为 SFTP 与 shell 的用户根目录 */
    public static SshServer create(int port, Path homeDir) throws IOException {
        return create(port, homeDir, null);
    }

    /**
     * 供连接池测试复用：connections 计数成功认证次数（每条 TCP 连接恰好认证一次，
     * keepalive/复用连接不会重复触发），即"实际新建连接数"。
     */
    public static SshServer create(int port, Path homeDir, java.util.concurrent.atomic.AtomicInteger connections)
            throws IOException {
        SshServer sshd = SshServer.setUpDefaultServer();
        sshd.setPort(port);
        sshd.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(
                Files.createTempDirectory("minissdh").resolve("key")));
        sshd.setPasswordAuthenticator((u, p, s) -> {
            boolean ok = "test".equals(u) && "pw".equals(p);
            if (ok && connections != null) connections.incrementAndGet();
            return ok;
        });
        sshd.setCommandFactory((ChannelSession channel, String command) -> new Command() {
            private OutputStream out, err;
            private ExitCallback callback;
            // block 模拟（v0.8 冒烟用）：命令含 "block" 挂起直至通道关闭（destroy），
            // 供批量任务取消/超时的端到端验证
            private final java.util.concurrent.CountDownLatch blockLatch = new java.util.concurrent.CountDownLatch(1);

            @Override public void setInputStream(InputStream in) {}
            @Override public void setOutputStream(OutputStream o) { this.out = o; }
            @Override public void setErrorStream(OutputStream o) { this.err = o; }
            @Override public void setExitCallback(ExitCallback c) { this.callback = c; }

            @Override
            public void start(ChannelSession ch, Environment env) throws IOException {
                if (command.contains("block")) {
                    new Thread(() -> {
                        try { blockLatch.await(60, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignore) {}
                        callback.onExit(0);
                    }).start();
                    return;
                }
                if (command.contains("fail")) {
                    err.write(("boom: " + command).getBytes(StandardCharsets.UTF_8));
                    err.flush();
                    callback.onExit(3);
                } else {
                    out.write(("ran: " + command).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    callback.onExit(0);
                }
            }

            @Override public void destroy(ChannelSession ch) { blockLatch.countDown(); }
        });
        sshd.setShellFactory(channel -> new Command() {
            private InputStream in;
            private OutputStream out;
            private ExitCallback callback;

            @Override public void setInputStream(InputStream i) { this.in = i; }
            @Override public void setOutputStream(OutputStream o) { this.out = o; }
            @Override public void setErrorStream(OutputStream o) {}
            @Override public void setExitCallback(ExitCallback c) { this.callback = c; }

            @Override
            public void start(ChannelSession ch, Environment env) throws IOException {
                out.write("welcome to webshell-test sshd\r\n$ ".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.ofVirtual().start(() -> {
                    byte[] buf = new byte[512];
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

            @Override public void destroy(ChannelSession ch) {}
        });
        // SFTP 子系统：文件系统限定在 homeDir（测试与真实 SFTP 链路隔离）
        sshd.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        sshd.setFileSystemFactory(new VirtualFileSystemFactory(homeDir));
        return sshd;
    }
}
