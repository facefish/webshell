package org.webshell.terminal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.webshell.config.AppProperties;
import org.webshell.domain.HostEntity;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;
import org.webshell.service.HostService;
import org.webshell.ssh.SshConnectionService;
import org.webshell.ssh.SshErrorCode;
import org.webshell.ssh.TerminalSshHandle;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 终端生命周期管理：建立/关闭、空闲超时（F3.7）、心跳超时（F3.5）、审计与录制（F4/S7）。
 * v0.3（F9）：WS 异常断开（非显式退出）时暂留 SSH 通道 park-min 分钟，期间可携带
 * resumeSessionId 重新接入（严格校验属主，S16）；显式 exit 帧 / 暂留到期才真正终止。
 */
@Component
public class TerminalManager extends AbstractWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(TerminalManager.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AppProperties props;
    private final HostService hostService;
    private final TerminalSessionRepo sessionRepo;
    private final AuditService auditService;
    private final SshConnectionService ssh;

    /** attached 状态的会话（key = wsSessionId） */
    private final Map<String, TerminalSession> active = new ConcurrentHashMap<>();
    /** 暂留中的会话（key = terminal_sessions.id） */
    private final Map<Long, TerminalSession> parked = new ConcurrentHashMap<>();

    public TerminalManager(AppProperties props, HostService hostService,
                           TerminalSessionRepo sessionRepo, AuditService auditService,
                           SshConnectionService ssh) {
        this.props = props;
        this.hostService = hostService;
        this.sessionRepo = sessionRepo;
        this.auditService = auditService;
        this.ssh = ssh;
    }

    // ---------- WebSocket 回调 ----------

    @Override
    public void afterConnectionEstablished(WebSocketSession ws) throws IOException {
        AppUserDetails user = (AppUserDetails) ws.getAttributes().get("user");
        Long hostId = (Long) ws.getAttributes().get("hostId");
        Long resumeId = (Long) ws.getAttributes().get("resumeSessionId");
        int cols = (int) ws.getAttributes().getOrDefault("cols", 100);
        int rows = (int) ws.getAttributes().getOrDefault("rows", 30);
        String clientIp = (String) ws.getAttributes().get("clientIp");

        if (user == null) {
            sendErrorAndClose(ws, "FORBIDDEN", "未认证");
            return;
        }
        if (resumeId != null) {
            tryResume(ws, user, resumeId, cols, rows);
            return;
        }
        if (hostId == null) {
            sendErrorAndClose(ws, "FORBIDDEN", "缺少参数");
            return;
        }

        HostEntity host;
        try {
            host = hostService.getVisibleHost(hostId, user);
        } catch (Exception e) {
            sendErrorAndClose(ws, "HOST_NOT_FOUND", e.getMessage());
            return;
        }

        // S7：审计元数据在 SSH 连接建立前落库
        TerminalSessionEntity entity = new TerminalSessionEntity();
        entity.setUserId(user.getId());
        entity.setUsername(user.getUsername());
        entity.setHostId(host.getId());
        entity.setHostName(host.getName() + " (" + host.getHostname() + ")");
        entity.setClientIp(clientIp);
        entity = sessionRepo.save(entity);

        TerminalSshHandle handle;
        try {
            handle = ssh.openTerminal(host, hostService.loadCredential(host), cols, rows,
                    (hostId2, fp) -> hostService.persistFingerprint(hostId2, fp));
        } catch (SshErrorCode.SshException e) {
            finishEntity(entity.getId(), "ERROR");
            sendErrorAndClose(ws, e.getCode().name(), e.getMessage());
            return;
        } catch (Exception e) {
            log.error("终端连接失败", e);
            finishEntity(entity.getId(), "ERROR");
            sendErrorAndClose(ws, "HOST_UNREACHABLE", "连接失败: " + e.getMessage());
            return;
        }

        CastRecorder recorder = null;
        if (host.isAllowRecording()) {
            Path castFile = Path.of(props.getDataDir(), "recordings", entity.getId() + ".cast");
            try {
                recorder = new CastRecorder(castFile, cols, rows);
                entity.setRecordingPath(castFile.toString());
                entity = sessionRepo.save(entity);
            } catch (Exception e) {
                // S7：录制开启失败按配置默认"断开会话"
                log.error("录制开启失败，按策略断开会话: {}", e.getMessage());
                finishEntity(entity.getId(), "RECORDING_FAILED");
                handle.close();
                sendErrorAndClose(ws, "ERROR", "录制开启失败，会话已断开（安全策略）");
                return;
            }
        } else {
            auditService.log(user, "RECORDING_DISABLED_HOST", "主机 " + host.getName() + " 已关闭录制，会话无录制");
        }

        TerminalSession session = new TerminalSession(ws, handle, recorder, entity.getId(),
                user.getId(), host.getName() + " (" + host.getHostname() + ")");
        active.put(ws.getId(), session);
        session.sendText(Map.of("type", "connected", "sessionId", entity.getId(),
                "fingerprint", handle.getFingerprint() == null ? "" : handle.getFingerprint(),
                "recording", recorder != null));
        session.startPumps();
        log.info("终端会话 #{} 开始: user={} host={}{}", entity.getId(), user.getUsername(),
                host.getName(), recorder != null ? "（录制中）" : "（未录制）");
    }

    /** F9.3：恢复暂留会话——属主不符/已过期/不存在一律拒绝（S16），不做输出回填 */
    private void tryResume(WebSocketSession ws, AppUserDetails user, Long sessionId, int cols, int rows) {
        TerminalSession session = parked.get(sessionId);
        if (session == null || session.isClosed()) {
            parked.remove(sessionId);
            sendErrorAndClose(ws, "SESSION_NOT_RESUMABLE", "暂留会话不存在或已过期");
            return;
        }
        if (!user.getId().equals(session.getUserId())) {
            auditService.log(user, "SESSION_RESUME_DENIED", "尝试恢复他人的终端会话 #" + sessionId);
            sendErrorAndClose(ws, "SESSION_NOT_RESUMABLE", "无权恢复该会话");
            return;
        }
        if (parked.remove(sessionId) == null) {
            sendErrorAndClose(ws, "SESSION_NOT_RESUMABLE", "会话已被其他连接恢复");
            return;
        }
        session.attach(ws);
        try { session.resize(cols, rows); } catch (Exception ignore) {}
        active.put(ws.getId(), session);
        try {
            sessionRepo.findById(sessionId).ifPresent(e -> {
                e.setState("ACTIVE");
                e.setParkedUntil(null);
                sessionRepo.save(e);
            });
        } catch (Exception e) {
            log.warn("更新暂留会话状态失败: {}", e.getMessage());
        }
        session.sendText(Map.of("type", "attached", "sessionId", sessionId,
                "recording", session.hasRecorder()));
        log.info("终端会话 #{} 已恢复: user={}", sessionId, user.getUsername());
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void handleBinaryMessage(WebSocketSession ws, BinaryMessage message) {
        TerminalSession session = active.get(ws.getId());
        if (session == null) return;
        try {
            byte[] payload;
            var buf = message.getPayload();
            if (buf.hasArray()) {
                payload = buf.array();
                int off = buf.arrayOffset() + buf.position();
                int len = buf.remaining();
                payload = java.util.Arrays.copyOfRange(payload, off, off + len);
            } else {
                payload = new byte[buf.remaining()];
                buf.get(payload);
            }
            session.writeStdin(payload);
        } catch (IOException e) {
            log.warn("写入 SSH stdin 失败: {}", e.getMessage());
            closeSession(ws, "SSH_ERROR");
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession ws, TextMessage message) throws IOException {
        TerminalSession session = active.get(ws.getId());
        if (session == null) return;
        session.onClientFrame();
        JsonNode node;
        try {
            node = MAPPER.readTree(message.getPayload());
        } catch (Exception e) {
            return;
        }
        String type = node.path("type").asText("");
        switch (type) {
            case "resize" -> session.resize(
                    clamp(node.path("cols").asInt(100), 10, 1000),
                    clamp(node.path("rows").asInt(30), 4, 500));
            case "ping" -> session.sendText(Map.of("type", "pong"));
            // F9.4：显式退出（关闭按钮）立即终止，不暂留
            case "exit" -> closeSession(ws, "CLIENT_CLOSED");
            default -> { }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        TerminalSession session = active.remove(ws.getId());
        if (session == null) return;
        int parkMin = props.getTerminal().getParkMin();
        if (parkMin > 0 && !session.isClosed()) {
            park(session, parkMin);
        } else {
            finalizeSession(session, session.isClosed() ? "SSH_CLOSED" : "CLIENT_CLOSED");
        }
    }

    @Override
    public void handleTransportError(WebSocketSession ws, Throwable ex) {
        // 仅记录；随后的 afterConnectionClosed 统一走暂留/终止决策
        log.debug("WS 传输错误: {}", ex.getMessage());
    }

    // ---------- 暂留 / 终止 ----------

    private void park(TerminalSession session, int parkMin) {
        long until = System.currentTimeMillis() + parkMin * 60_000L;
        session.setParkedUntilMs(until);
        session.detach(); // 会向旧连接发送 WS close
        parked.put(session.getSessionId(), session);
        try {
            sessionRepo.findById(session.getSessionId()).ifPresent(e -> {
                e.setState("PARKED");
                e.setParkedUntil(Instant.ofEpochMilli(until));
                sessionRepo.save(e);
            });
        } catch (Exception e) {
            log.warn("记录暂留状态失败: {}", e.getMessage());
        }
        log.info("终端会话 #{} 暂留 {} 分钟，等待恢复", session.getSessionId(), parkMin);
    }

    private void finalizeSession(TerminalSession session, String reason) {
        session.close(reason);
        finishEntity(session.getSessionId(), reason);
        log.info("终端会话 #{} 结束: {}", session.getSessionId(), reason);
    }

    /** 显式断开路径（exit 帧 / 错误时主动清理） */
    private void closeSession(WebSocketSession ws, String reason) {
        TerminalSession session = active.remove(ws.getId());
        if (session == null) return;
        finalizeSession(session, reason);
    }

    /** F9：终止一个暂留中的会话（属主或 ADMIN） */
    public boolean closeParked(long sessionId, AppUserDetails user) {
        TerminalSession session = parked.get(sessionId);
        if (session == null) return false;
        if (!user.getId().equals(session.getUserId()) && !user.isAdmin()) {
            throw new IllegalArgumentException("无权操作该会话");
        }
        parked.remove(sessionId);
        finalizeSession(session, "CLIENT_CLOSED");
        return true;
    }

    private void finishEntity(Long id, String reason) {
        try {
            sessionRepo.findById(id).ifPresent(e -> {
                e.setEndedAt(java.time.Instant.now());
                e.setEndReason(reason);
                e.setState("CLOSED");
                e.setParkedUntil(null);
                sessionRepo.save(e);
            });
        } catch (Exception e) {
            log.warn("更新会话审计记录失败: {}", e.getMessage());
        }
    }

    private void sendErrorAndClose(WebSocketSession ws, String code, String message) {
        try {
            synchronized (ws) {
                if (ws.isOpen()) {
                    ws.sendMessage(new TextMessage(MAPPER.writeValueAsString(
                            Map.of("type", "error", "code", code, "message", message == null ? "" : message))));
                    ws.close(CloseStatus.NORMAL);
                }
            }
        } catch (Exception ignore) {}
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    // ---------- 定时巡检：空闲超时 + 心跳超时（F3.5/F3.7）+ 暂留到期（F9） ----------

    @Scheduled(fixedDelay = 15000)
    public void sweepTimeouts() {
        long now = System.currentTimeMillis();
        long idleMs = props.getTerminal().getIdleTimeoutMin() * 60_000L;
        long heartbeatMs = props.getTerminal().getHeartbeatTimeoutSec() * 1000L;
        active.forEach((wsId, session) -> {
            if (session.isClosed()) {
                closeSessionById(wsId, "SSH_CLOSED");
                return;
            }
            if (now - session.getLastWsFrame() > heartbeatMs) {
                closeSessionById(wsId, "HEARTBEAT_TIMEOUT");
                return;
            }
            if (now - session.getLastActivity() > idleMs) {
                closeSessionById(wsId, "IDLE_TIMEOUT");
            }
        });
        // 暂留中的会话：暂留 TTL 与空闲超时都生效（TTL 是硬上限）；心跳是 WS 概念，暂留期间不适用
        parked.forEach((id, session) -> {
            if (session.isClosed()) {
                removeParked(id, "SSH_CLOSED");
                return;
            }
            if (now > session.getParkedUntilMs()) {
                removeParked(id, "PARK_EXPIRED");
                return;
            }
            if (now - session.getLastActivity() > idleMs) {
                removeParked(id, "IDLE_TIMEOUT");
            }
        });
    }

    private void closeSessionById(String wsId, String reason) {
        TerminalSession session = active.remove(wsId);
        if (session == null) return;
        finalizeSession(session, reason);
    }

    private void removeParked(Long id, String reason) {
        TerminalSession session = parked.remove(id);
        if (session == null) return;
        finalizeSession(session, reason);
    }

    /** 应用关闭时断开全部终端（资源成对释放，见 NFR） */
    @jakarta.annotation.PreDestroy
    public void shutdown() {
        active.forEach((id, s) -> {
            s.close("SERVER_SHUTDOWN");
            finishEntity(s.getSessionId(), "SERVER_SHUTDOWN");
        });
        active.clear();
        parked.forEach((id, s) -> {
            s.close("SERVER_SHUTDOWN");
            finishEntity(s.getSessionId(), "SERVER_SHUTDOWN");
        });
        parked.clear();
    }
}
