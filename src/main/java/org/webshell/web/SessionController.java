package org.webshell.web;

import org.springframework.core.io.FileSystemResource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.repo.AuditLogRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;
import org.webshell.terminal.TerminalManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 审计（F4）：交互会话列表、录制回放流、操作日志。v0.3 新增暂留会话管理（F9）与导出（F12）。 */
@RestController
@RequestMapping("/api")
public class SessionController {

    private static final int EXPORT_MAX_ROWS = 50_000;

    private final TerminalSessionRepo sessionRepo;
    private final AuditLogRepo auditLogRepo;
    private final AuditService auditService;
    private final TerminalManager terminalManager;

    public SessionController(TerminalSessionRepo sessionRepo, AuditLogRepo auditLogRepo,
                             AuditService auditService, TerminalManager terminalManager) {
        this.sessionRepo = sessionRepo;
        this.auditLogRepo = auditLogRepo;
        this.auditService = auditService;
        this.terminalManager = terminalManager;
    }

    @GetMapping("/sessions")
    public Map<String, Object> sessions(@RequestParam(required = false) String user,
                                        @RequestParam(required = false) String host,
                                        @RequestParam(required = false) String state,
                                        @RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "20") int size,
                                        Authentication auth) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "startedAt"));
        Specification<TerminalSessionEntity> spec = (root, q, cb) -> {
            List<jakarta.persistence.criteria.Predicate> ps = new ArrayList<>();
            if (user != null && !user.isBlank()) ps.add(cb.like(root.get("username"), "%" + user + "%"));
            if (host != null && !host.isBlank()) ps.add(cb.like(root.get("hostName"), "%" + host + "%"));
            if (state != null && !state.isBlank()) ps.add(cb.equal(root.get("state"), state));
            return cb.and(ps.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
        Page<TerminalSessionEntity> result = sessionRepo.findAll(spec, pageable);
        List<Map<String, Object>> items = result.getContent().stream().map(this::toItem).toList();
        Map<String, Object> out = new HashMap<>();
        out.put("items", items);
        out.put("page", result.getNumber());
        out.put("totalPages", result.getTotalPages());
        out.put("totalElements", result.getTotalElements());
        return out;
    }

    /** 当前用户的暂留会话（F9.3 恢复入口数据源） */
    @GetMapping("/sessions/parked")
    public Map<String, Object> parked(Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        List<Map<String, Object>> items = sessionRepo
                .findByUserIdAndStateOrderByIdDesc(me.getId(), "PARKED").stream()
                .map(this::toItem).toList();
        return Map.of("items", items);
    }

    /** 终止一个暂留中的会话（属主或 ADMIN，F9） */
    @PostMapping("/sessions/{id}/close")
    public Map<String, Object> closeParked(@PathVariable Long id, Authentication auth) {
        boolean ok = terminalManager.closeParked(id, (AppUserDetails) auth.getPrincipal());
        if (!ok) throw new IllegalArgumentException("该会话不在暂留中");
        return Map.of("ok", true);
    }

    /** asciinema v2 cast 流（F4.3，前端播放器拉取） */
    @GetMapping("/sessions/{id}/recording")
    public ResponseEntity<FileSystemResource> recording(@PathVariable Long id) {
        Path path = recordingPathOf(id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + id + ".cast\"")
                .body(new FileSystemResource(path));
    }

    /** 录制文件下载（F12.2：仅 ADMIN，写审计） */
    @GetMapping("/sessions/{id}/recording/download")
    public ResponseEntity<?> downloadRecording(@PathVariable Long id, Authentication auth) throws IOException {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        if (!me.isAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("code", "FORBIDDEN", "message", "仅管理员可下载录制"));
        }
        TerminalSessionEntity s = sessionRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在: " + id));
        Path path = recordingPathOf(id);
        auditService.log(me, "RECORDING_DOWNLOADED",
                "下载会话 #" + id + " 录制（" + s.getUsername() + " · " + s.getHostName() + "）");
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"webshell-session-" + id + ".cast\"")
                .body(new FileSystemResource(path));
    }

    private Path recordingPathOf(Long id) {
        TerminalSessionEntity s = sessionRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在: " + id));
        if (s.getRecordingPath() == null) throw new IllegalArgumentException("该会话无录制");
        Path path = Path.of(s.getRecordingPath());
        if (!Files.exists(path)) throw new IllegalArgumentException("录制文件不存在");
        return path;
    }

    /**
     * 审计导出 CSV（F12.1：仅 ADMIN，流式上限 5 万行，导出行为写审计 S18）。
     * type=sessions（默认）导出终端会话；type=logs 导出操作日志。
     */
    @GetMapping("/audit/export")
    public ResponseEntity<?> exportAudit(@RequestParam(required = false) String user,
                                         @RequestParam(required = false) String host,
                                         @RequestParam(required = false) String from,
                                         @RequestParam(required = false) String to,
                                         @RequestParam(defaultValue = "sessions") String type,
                                         Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        if (!me.isAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("code", "FORBIDDEN", "message", "仅管理员可导出审计数据"));
        }
        Instant fromAt = parseInstant(from), toAt = parseInstant(to);
        boolean logs = "logs".equals(type);
        StringBuilder csv = new StringBuilder("\uFEFF"); // UTF-8 BOM，便于 Excel 识别
        int rows;
        String filterDesc = "type=" + type
                + (user == null || user.isBlank() ? "" : " user~" + user)
                + (host == null || host.isBlank() ? "" : " host~" + host)
                + (fromAt == null ? "" : " from=" + fromAt)
                + (toAt == null ? "" : " to=" + toAt);

        if (logs) {
            csv.append("id,时间,用户,事件,详情\n");
            var list = auditLogRepo.findAllByOrderByCreatedAtDesc(
                    PageRequest.of(0, EXPORT_MAX_ROWS)).getContent();
            rows = 0;
            for (var l : list) {
                if (!matchUser(l.getUsername(), user)) continue;
                if (fromAt != null && l.getCreatedAt().isBefore(fromAt)) continue;
                if (toAt != null && l.getCreatedAt().isAfter(toAt)) continue;
                csv.append(l.getId()).append(',')
                        .append(csvEsc(l.getCreatedAt() == null ? "" : l.getCreatedAt().toString())).append(',')
                        .append(csvEsc(l.getUsername() == null ? "" : l.getUsername())).append(',')
                        .append(csvEsc(l.getAction())).append(',')
                        .append(csvEsc(l.getDetail())).append('\n');
                rows++;
            }
        } else {
            csv.append("id,用户,主机,来源IP,开始,结束,结束原因,状态\n");
            Specification<TerminalSessionEntity> spec = (root, q, cb) -> {
                List<jakarta.persistence.criteria.Predicate> ps = new ArrayList<>();
                if (user != null && !user.isBlank()) ps.add(cb.like(root.get("username"), "%" + user + "%"));
                if (host != null && !host.isBlank()) ps.add(cb.like(root.get("hostName"), "%" + host + "%"));
                if (fromAt != null) ps.add(cb.greaterThanOrEqualTo(root.get("startedAt"), fromAt));
                if (toAt != null) ps.add(cb.lessThanOrEqualTo(root.get("startedAt"), toAt));
                return cb.and(ps.toArray(new jakarta.persistence.criteria.Predicate[0]));
            };
            var list = sessionRepo.findAll(spec,
                    PageRequest.of(0, EXPORT_MAX_ROWS, Sort.by(Sort.Direction.DESC, "startedAt"))).getContent();
            rows = list.size();
            for (var s : list) {
                csv.append(s.getId()).append(',')
                        .append(csvEsc(s.getUsername())).append(',')
                        .append(csvEsc(s.getHostName())).append(',')
                        .append(csvEsc(s.getClientIp() == null ? "" : s.getClientIp())).append(',')
                        .append(csvEsc(s.getStartedAt() == null ? "" : s.getStartedAt().toString())).append(',')
                        .append(csvEsc(s.getEndedAt() == null ? "" : s.getEndedAt().toString())).append(',')
                        .append(csvEsc(s.getEndReason() == null ? "" : s.getEndReason())).append(',')
                        .append(csvEsc(s.getState() == null ? "ACTIVE" : s.getState())).append('\n');
            }
        }

        auditService.log(me, logs ? "AUDIT_LOGS_EXPORTED" : "AUDIT_SESSIONS_EXPORTED",
                filterDesc + " rows=" + rows);
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(java.time.LocalDateTime.now());
        String filename = (logs ? "webshell-audit-logs-" : "webshell-sessions-") + stamp + ".csv";
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .body(csv.toString().getBytes(StandardCharsets.UTF_8));
    }

    private boolean matchUser(String username, String filter) {
        return filter == null || filter.isBlank()
                || (username != null && username.toLowerCase().contains(filter.toLowerCase()));
    }

    /** CSV 转义 + 防公式注入（S18：以 =+-@ 开头的单元格前加单引号） */
    private static String csvEsc(String v) {
        if (v == null) return "";
        String s = v;
        if (!s.isEmpty() && (s.charAt(0) == '=' || s.charAt(0) == '+' || s.charAt(0) == '-' || s.charAt(0) == '@')) {
            s = "'" + s;
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            s = "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private Instant parseInstant(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return Instant.parse(v);
        } catch (Exception e) {
            try {
                return java.time.LocalDateTime.parse(v, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                        .atZone(java.time.ZoneId.systemDefault()).toInstant();
            } catch (Exception e2) {
                return null;
            }
        }
    }

    private Map<String, Object> toItem(TerminalSessionEntity s) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", s.getId());
        m.put("username", s.getUsername());
        m.put("hostId", s.getHostId());
        m.put("hostName", s.getHostName());
        m.put("clientIp", s.getClientIp() == null ? "" : s.getClientIp());
        m.put("startedAt", s.getStartedAt().toString());
        m.put("endedAt", s.getEndedAt() == null ? "" : s.getEndedAt().toString());
        m.put("endReason", s.getEndReason() == null ? "" : s.getEndReason());
        m.put("state", s.getState() == null ? "ACTIVE" : s.getState());
        m.put("parkedUntil", s.getParkedUntil() == null ? "" : s.getParkedUntil().toString());
        m.put("recording", s.getRecordingPath() != null && Files.exists(Path.of(s.getRecordingPath())));
        return m;
    }

    @GetMapping("/audit-logs")
    public Map<String, Object> auditLogs(@RequestParam(defaultValue = "0") int page,
                                         @RequestParam(defaultValue = "20") int size) {
        var result = auditLogRepo.findAllByOrderByCreatedAtDesc(
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100)));
        List<Map<String, Object>> items = result.getContent().stream().map(l -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", l.getId());
            m.put("username", l.getUsername());
            m.put("action", l.getAction());
            m.put("detail", l.getDetail());
            m.put("createdAt", l.getCreatedAt().toString());
            return m;
        }).toList();
        Map<String, Object> out = new HashMap<>();
        out.put("items", items);
        out.put("page", result.getNumber());
        out.put("totalPages", result.getTotalPages());
        out.put("totalElements", result.getTotalElements());
        return out;
    }
}
