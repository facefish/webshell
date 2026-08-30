package org.webshell;

import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;

/** 本地冒烟测试用 sshd：密码 test/pw，exec 输出 ran:<cmd>，shell 为回显 shell。 */
public class MiniSshd {

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        CountDownLatch stop = new CountDownLatch(1);

        SshServer sshd = SshServer.setUpDefaultServer();
        sshd.setPort(port);
        sshd.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(
                Files.createTempDirectory("minissdh").resolve("key")));
        sshd.setPasswordAuthenticator((u, p, s) -> "test".equals(u) && "pw".equals(p));
        sshd.setCommandFactory((ChannelSession channel, String command) -> new Command() {
            private OutputStream out, err;
            private ExitCallback callback;

            @Override public void setInputStream(InputStream in) {}
            @Override public void setOutputStream(OutputStream o) { this.out = o; }
            @Override public void setErrorStream(OutputStream o) { this.err = o; }
            @Override public void setExitCallback(ExitCallback c) { this.callback = c; }

            @Override
            public void start(ChannelSession ch, Environment env) throws IOException {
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

            @Override public void destroy(ChannelSession ch) {}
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
        sshd.start();
        System.out.println("MiniSshd listening on " + port + " (test/pw)");
        stop.await();
    }
}
