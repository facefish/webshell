package org.webshell.ssh;

import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.Session;
import net.schmizz.sshj.connection.channel.direct.SessionChannel;

import java.io.InputStream;
import java.io.OutputStream;

/** 交互终端的 SSH 句柄：PTY + shell 通道，由 TerminalSession 持有并在 WS 断开时关闭。 */
public final class TerminalSshHandle implements AutoCloseable {

    private final SSHClient client;
    private final SessionChannel channel;
    private final Session.Shell shell;
    private final String fingerprint;

    public TerminalSshHandle(SSHClient client, SessionChannel channel, Session.Shell shell, String fingerprint) {
        this.client = client;
        this.channel = channel;
        this.shell = shell;
        this.fingerprint = fingerprint;
    }

    public String getFingerprint() { return fingerprint; }

    public InputStream remoteStdout() { return shell.getInputStream(); }

    public InputStream remoteStderr() { return shell.getErrorStream(); }

    public OutputStream remoteStdin() { return shell.getOutputStream(); }

    /** PTY 窗口调整（F3.3） */
    public void resize(int cols, int rows) {
        try {
            channel.changeWindowDimensions(Math.max(cols, 10), Math.max(rows, 4), 0, 0);
        } catch (Exception e) {
            // resize 失败不影响会话，忽略
        }
    }

    public boolean isClosed() {
        return client == null || shell == null || !shell.isOpen();
    }

    @Override
    public void close() {
        try { if (shell != null) shell.close(); } catch (Exception ignore) {}
        try { if (channel != null) channel.close(); } catch (Exception ignore) {}
        try { if (client != null) client.disconnect(); } catch (Exception ignore) {}
    }
}
