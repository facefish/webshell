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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单个终端会话：WS ↔ SSH 双向泵 + 录制 + 活动/心跳时间戳。
 * v0.3（F9）：WS 可与 SSH 通道解耦——detach 后转入暂留（PARKED），输出持续写入录制文件但不发往
 * 客户端（不做回填，回放文件即完整真相）；attach 将新 WS 重新绑定到本会话。
 */
public final class TerminalSession {

    private static final Logger log = LoggerFactory.getLogger(TerminalSession.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Long sessionId;        // terminal_sessions.id
    private final Long userId;           // 属主：恢复时严格校验（S16）
    private final String hostLabel;
    private final TerminalSshHandle ssh;
    private final CastRecorder recorder; // 可为 null（主机关闭录制）

    private volatile WebSocketSession ws; // 暂留期间为 null
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** 最近一次输入/输出（任意方向）——空闲超时依据（F3.7） */
    private final AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
    /** 最近一次收到客户端任意帧——心跳超时依据（F3.5），仅 attached 时有意义 */
    private final AtomicLong lastWsFrame = new AtomicLong(System.currentTimeMillis());
    /** 暂留截止时间戳（毫秒），0 = 未暂留 */
    private volatile long parkedUntilMs = 0;
    /** 进入暂留的时刻（毫秒），v0.6.2 供每用户暂留上限按最旧踢除 */
    private volatile long parkedAtMs = 0;

    TerminalSession(WebSocketSession ws, TerminalSshHandle ssh, CastRecorder recorder,
                    Long sessionId, Long userId, String hostLabel) {
        this.ws = ws;
        this.ssh = ssh;
        this.recorder = recorder;
        this.sessionId = sessionId;
        this.userId = userId;
        this.hostLabel = hostLabel;
    }

    public Long getSessionId() { return sessionId; }
    public Long getUserId() { return userId; }
    public String getHostLabel() { return hostLabel; }
    public long getLastActivity() { return lastActivity.get(); }
    public long getLastWsFrame() { return lastWsFrame.get(); }
    public long getParkedUntilMs() { return parkedUntilMs; }
    public void setParkedUntilMs(long v) { this.parkedUntilMs = v; }
    public long getParkedAtMs() { return parkedAtMs; }
    public void setParkedAtMs(long v) { this.parkedAtMs = v; }

    public boolean isAttached() {
        WebSocketSession w = ws;
        return w != null && w.isOpen();
    }

    boolean hasRecorder() { return recorder != null; }

    /** 解绑当前 WS（进入暂留），SSH 通道与录制器保持运行 */
    void detach() {
        WebSocketSession w = ws;
        ws = null;
        if (w != null) {
            try { w.close(CloseStatus.NORMAL); } catch (Exception ignore) {}
        }
    }

    /** 重新绑定新 WS 连接（恢复） */
    void attach(WebSocketSession newWs) {
        this.ws = newWs;
        this.lastWsFrame.set(System.currentTimeMillis());
    }

    /** 启动远端输出 → WS 的两个泵（stdout/stderr），虚拟线程 */
    void startPumps() {
        Thread t1 = Thread.ofVirtual().name("ssh-stdout-" + sessionId).start(() -> pump(ssh.remoteStdout()));
        Thread t2 = Thread.ofVirtual().name("ssh-stderr-" + sessionId).start(() -> pump(ssh.remoteStderr()));
    }

    private void pump(InputStream in) {
        // 每流一个解码器：跨块的多字节字符（中文/emoji）不能按块独立转 String
        Utf8StreamDecoder decoder = new Utf8StreamDecoder();
        byte[] buf = new byte[8192];
        try {
            int n;
            while (!closed.get() && (n = in.read(buf)) != -1) {
                byte[] chunk = java.util.Arrays.copyOf(buf, n);
                if (recorder != null) {
                    String text = decoder.decode(chunk);
                    if (!text.isEmpty()) recorder.writeOutput(text);
                }
                WebSocketSession w = ws;
                // v0.6.9：跨线程发送由 TerminalManager 注入的 ConcurrentWebSocketSessionDecorator
                // 排队串行化（超发送时限/缓冲上限自动断开），不再用 synchronized 阻塞两个泵
                if (w != null) {
                    try {
                        if (w.isOpen()) w.sendMessage(new BinaryMessage(chunk));
                    } catch (Exception e) {
                        log.debug("[{}] 输出帧发送失败（WS 可能刚断开）: {}", hostLabel, e.getMessage());
                    }
                }
                lastActivity.set(System.currentTimeMillis());
            }
        } catch (IOException ignore) {
            // 连接关闭，正常退出
        }
        if (recorder != null) {
            String tail = decoder.flush();
            if (!tail.isEmpty()) recorder.writeOutput(tail);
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
        WebSocketSession w = ws;
        if (w == null) return;
        try {
            if (w.isOpen()) w.sendMessage(new TextMessage(MAPPER.writeValueAsString(payload)));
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
        WebSocketSession w = ws;
        if (w != null) {
            try {
                if (w.isOpen()) {
                    w.sendMessage(new TextMessage(MAPPER.writeValueAsString(
                            java.util.Map.of("type", "closed", "reason", reason))));
                    w.close(CloseStatus.NORMAL);
                }
            } catch (Exception ignore) {}
        }
    }
}
