package org.webshell.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.webshell.ssh.TerminalSshHandle;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 单个终端会话：WS ↔ SSH 双向泵 + 录制 + 活动/心跳时间戳。 */
public final class TerminalSession {

    private static final Logger log = LoggerFactory.getLogger(TerminalSession.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WebSocketSession ws;
    private final TerminalSshHandle ssh;
    private final CastRecorder recorder; // 可为 null（主机关闭录制）
    private final Long sessionId;        // terminal_sessions.id
    private final String hostLabel;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** 最近一次输入/输出（任意方向）——空闲超时依据（F3.7） */
    private final AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
    /** 最近一次收到客户端任意帧——心跳超时依据（F3.5） */
    private final AtomicLong lastWsFrame = new AtomicLong(System.currentTimeMillis());

    TerminalSession(WebSocketSession ws, TerminalSshHandle ssh, CastRecorder recorder,
                    Long sessionId, String hostLabel) {
        this.ws = ws;
        this.ssh = ssh;
        this.recorder = recorder;
        this.sessionId = sessionId;
        this.hostLabel = hostLabel;
    }

    public Long getSessionId() { return sessionId; }
    public String getHostLabel() { return hostLabel; }
    public long getLastActivity() { return lastActivity.get(); }
    public long getLastWsFrame() { return lastWsFrame.get(); }

    /** 启动远端输出 → WS 的两个泵（stdout/stderr），虚拟线程 */
    void startPumps() {
        Thread t1 = Thread.ofVirtual().name("ssh-stdout-" + sessionId).start(() -> pump(ssh.remoteStdout()));
        Thread t2 = Thread.ofVirtual().name("ssh-stderr-" + sessionId).start(() -> pump(ssh.remoteStderr()));
    }

    private void pump(InputStream in) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while (!closed.get() && (n = in.read(buf)) != -1) {
                byte[] chunk = java.util.Arrays.copyOf(buf, n);
                if (recorder != null) recorder.writeOutput(new String(chunk, StandardCharsets.UTF_8));
                synchronized (ws) {
                    if (ws.isOpen()) ws.sendMessage(new BinaryMessage(chunk));
                }
                lastActivity.set(System.currentTimeMillis());
            }
        } catch (IOException ignore) {
            // 连接关闭，正常退出
        }
        if (!closed.get()) {
            log.debug("[{}] 远端 shell 输出流结束", hostLabel);
        }
    }

    /** 客户端键盘输入 → SSH stdin */
    void writeStdin(byte[] data) throws IOException {
        lastWsFrame.set(System.currentTimeMillis());
        OutputStream out = ssh.remoteStdin();
        out.write(data);
        out.flush();
        lastActivity.set(System.currentTimeMillis());
    }

    void onClientFrame() {
        lastWsFrame.set(System.currentTimeMillis());
    }

    void resize(int cols, int rows) {
        lastWsFrame.set(System.currentTimeMillis());
        ssh.resize(cols, rows);
        if (recorder != null) recorder.writeResize(cols, rows);
    }

    void sendText(Object payload) {
        try {
            synchronized (ws) {
                if (ws.isOpen()) ws.sendMessage(new TextMessage(MAPPER.writeValueAsString(payload)));
            }
        } catch (Exception e) {
            log.warn("发送 WS 控制帧失败: {}", e.getMessage());
        }
    }

    boolean isClosed() { return closed.get() || ssh.isClosed(); }

    /** 幂等关闭：SSH → 录制 → WS。reason 写审计。 */
    void close(String reason) {
        if (!closed.compareAndSet(false, true)) return;
        try { ssh.close(); } catch (Exception ignore) {}
        if (recorder != null) recorder.close();
        try {
            synchronized (ws) {
                if (ws.isOpen()) {
                    sendText(java.util.Map.of("type", "closed", "reason", reason));
                    ws.close(CloseStatus.NORMAL);
                }
            }
        } catch (Exception ignore) {}
    }
}
