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
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.webshell.config.AppProperties;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.repo.AuditLogRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.service.AuditService;
import org.webshell.terminal.TerminalManager;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 审计（F4）：交互会话列表、录制回放流、操作日志。v0.3 新增暂留会话管理（F9）与导出（F12）。 */
@RestController
@RequestMapping("/api")
public class SessionController {

    /** v0.6.10：导出分批行数（id 降序 keyset 翻页）。每批 findAll 是独立短事务（open-in-view=false），
     *  堆内同时只有一批实体——此前一次性物化最多 5 万行完整实体进堆。包级实例字段便于测试调小。 */
    static final int EXPORT_BATCH_DEFAULT = 1000;
    int exportBatch = EXPORT_BATCH_DEFAULT;

    /** 导出总行数上限；同为包级实例字段便于测试调小 */
    static final int EXPORT_MAX_ROWS_DEFAULT = 50_000;
    int exportMaxRows = EXPORT_MAX_ROWS_DEFAULT;

    private final TerminalSessionRepo sessionRepo;
    private final AuditLogRepo auditLogRepo;
    private final AuditService auditService;
    private final TerminalManager terminalManager;
    private final AppProperties props;

    public SessionController(TerminalSessionRepo sessionRepo, AuditLogRepo auditLogRepo,
                             AuditService auditService, TerminalManager terminalManager,
                             AppProperties props) {
        this.sessionRepo = sessionRepo;
        this.auditLogRepo = auditLogRepo;
        this.auditService = auditService;
        this.terminalManager = terminalManager;
        this.props = props;
    }

    @GetMapping("/sessions")
    public Map<String, Object> sessions(@RequestParam(required = false) String user,
                                        @RequestParam(required = false) String host,
                                        @RequestParam(required = false) String state,
                                        @RequestParam(required = false) String from,
                                        @RequestParam(required = false) String to,
                                        @RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "20") int size,
                                        Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        Instant fromAt = parseInstant(from), toAt = parseInstant(to);
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "startedAt"));
        Page<TerminalSessionEntity> result = sessionRepo.findAll(
                sessionSpec(user, host, state, fromAt, toAt, me.isAdmin() ? null : me.getId()), pageable);
        Set<String> recordings = existingRecordingNames();
        List<Map<String, Object>> items = result.getContent().stream().map(s -> toItem(s, recordings)).toList();
        Map<String, Object> out = new HashMap<>();
        out.put("items", items);
        out.put("page", result.getNumber());
        out.put("totalPages", result.getTotalPages());
        out.put("totalElements", result.getTotalElements());
        return out;
    }

    /**
     * 会话列表过滤。ownerUserId 非空（非 ADMIN）时强制按属主过滤——v0.5.1 修复：
     * 此前任何登录用户都能看到全部用户的会话元数据（最小权限，S 系列）。
     */
    static Specification<TerminalSessionEntity> sessionSpec(String user, String host, String state,
                                                            Instant fromAt, Instant toAt, Long ownerUserId) {
        return (root, q, cb) -> {
            List<jakarta.persistence.criteria.Predicate> ps = new ArrayList<>();
            if (ownerUserId != null) ps.add(cb.equal(root.get("userId"), ownerUserId));
            // v0.6.3：用户输入经 escapeLike 转义，%/_ 不再被当作通配符
            if (user != null && !user.isBlank()) {
                ps.add(cb.like(root.get("username"), "%" + AuditService.escapeLike(user) + "%", '\\'));
            }
            if (host != null && !host.isBlank()) {
                ps.add(cb.like(root.get("hostName"), "%" + AuditService.escapeLike(host) + "%", '\\'));
            }
            if (state != null && !state.isBlank()) ps.add(cb.equal(root.get("state"), state));
            if (fromAt != null) ps.add(cb.greaterThanOrEqualTo(root.get("startedAt"), fromAt));
            if (toAt != null) ps.add(cb.lessThanOrEqualTo(root.get("startedAt"), toAt));
            return cb.and(ps.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
    }

    /** 当前用户的暂留会话（F9.3 恢复入口数据源） */
    @GetMapping("/sessions/parked")
    public Map<String, Object> parked(Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        List<Map<String, Object>> items = sessionRepo
                .findByUserIdAndStateOrderByIdDesc(me.getId(), "PARKED").stream()
                .map(s -> toItem(s, existingRecordingNames())).toList();
        return Map.of("items", items);
    }

    /** 终止一个暂留中的会话（属主或 ADMIN，F9） */
    @PostMapping("/sessions/{id}/close")
    public Map<String, Object> closeParked(@PathVariable Long id, Authentication auth) {
        boolean ok = terminalManager.closeParked(id, (AppUserDetails) auth.getPrincipal());
        if (!ok) throw new IllegalArgumentException("该会话不在暂留中");
        return Map.of("ok", true);
    }

    /** asciinema v2 cast 流（F4.3，前端播放器拉取）；v0.5.1：仅会话属主或 ADMIN */
    @GetMapping("/sessions/{id}/recording")
    public ResponseEntity<FileSystemResource> recording(@PathVariable Long id, Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        TerminalSessionEntity s = sessionRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在: " + id));
        if (!me.isAdmin() && !me.getId().equals(s.getUserId())) {
            // 不放内容、不写审计（避免被扫描者当预言机），只统一报 403
            throw new SecurityException("仅会话属主或管理员可回放录制");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + id + ".cast\"")
                .body(new FileSystemResource(recordingFileOf(s)));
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
        Path path = recordingFileOf(s);
        auditService.log(me, "RECORDING_DOWNLOADED",
                "下载会话 #" + id + " 录制（" + s.getUsername() + " · " + s.getHostName() + "）");
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"webshell-session-" + id + ".cast\"")
                .body(new FileSystemResource(path));
    }

    private Path recordingFileOf(TerminalSessionEntity s) {
        if (s.getRecordingPath() == null) throw new IllegalArgumentException("该会话无录制");
        Path path = Path.of(s.getRecordingPath());
        if (!Files.exists(path)) throw new IllegalArgumentException("录制文件不存在");
        return path;
    }

    /**
     * 审计导出 CSV（F12.1：仅 ADMIN，流式生成上限 5 万行，导出行为写审计 S18）。
     * type=sessions（默认）导出终端会话；type=logs 导出操作日志。
     * 优化：过滤条件下推到 SQL（此前"先取 5 万行再内存过滤"会静默丢失更早的匹配行），
     * 响应体流式写出，不再整份 CSV 拼进内存。
     * v0.6.4：新增 state 过滤参数并复用 sessionSpec——此前前端导出会带上 state 但后端没有
     * 该参数（Spring 静默忽略），界面筛选"进行中"后导出的却是全部状态的会话（所见非所得）。
     * v0.6.10：查询侧同样分批——id 降序 keyset 每批 {@value #EXPORT_BATCH_DEFAULT} 行，
     * 不再一次物化最多 5 万行实体进堆（此前仅 CSV 拼接是流式，DB→堆这段不是）。
     */
    @GetMapping("/audit/export")
    public ResponseEntity<StreamingResponseBody> exportAudit(@RequestParam(required = false) String user,
                                                             @RequestParam(required = false) String host,
                                                             @RequestParam(required = false) String state,
                                                             @RequestParam(required = false) String from,
                                                             @RequestParam(required = false) String to,
                                                             @RequestParam(defaultValue = "sessions") String type,
                                                             Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        if (!me.isAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(out -> out.write("{\"code\":\"FORBIDDEN\",\"message\":\"仅管理员可导出审计数据\"}"
                            .getBytes(StandardCharsets.UTF_8)));
        }
        Instant fromAt = parseInstant(from), toAt = parseInstant(to);
        boolean logs = "logs".equals(type);
        String filterDesc = "type=" + type
                + (user == null || user.isBlank() ? "" : " user~" + user)
                + (host == null || host.isBlank() ? "" : " host~" + host)
                + (state == null || state.isBlank() ? "" : " state=" + state)
                + (fromAt == null ? "" : " from=" + fromAt)
                + (toAt == null ? "" : " to=" + toAt);
        String action = logs ? "AUDIT_LOGS_EXPORTED" : "AUDIT_SESSIONS_EXPORTED";
        // 导出仅 ADMIN：ownerUserId 固定 null；过滤条件与列表页 sessionSpec 完全一致（含 state）
        Specification<TerminalSessionEntity> sessionSpec = logs ? null
                : sessionSpec(user, host, state, fromAt, toAt, null);
        int[] rows = {0};
        StreamingResponseBody body = out -> {
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8))) {
                w.write('\uFEFF'); // UTF-8 BOM，便于 Excel 识别
                // v0.6.10：id 降序 keyset 分批（id < 上一批最小 id）替代"单次取满 5 万行"——
                // open-in-view=false 下每批 findAll 是独立短事务，堆内同时只有一批实体；
                // 导出期间并发插入的行（id 更大）不会被后续批次重复取到。
                // 行序由 createdAt/startedAt 降序改为 id 降序：id 在行创建时自增分配、
                // 时间戳取自同一次插入，实际顺序一致；CSV 每行自带完整时间列。
                if (logs) {
                    w.write("id,时间,用户,事件,详情\n");
                    var base = AuditService.auditLogSpec(user, fromAt, toAt);
                    long cursor = Long.MAX_VALUE;
                    while (rows[0] < exportMaxRows) {
                        final long bound = cursor;
                        var page = auditLogRepo.findAll(
                                base.and((root, q, cb) -> cb.lessThan(root.get("id"), bound)),
                                PageRequest.of(0, (int) Math.min(exportBatch, exportMaxRows - rows[0]),
                                        Sort.by(Sort.Direction.DESC, "id")));
                        if (page.isEmpty()) break;
                        for (var l : page.getContent()) {
                            w.write(l.getId() + ","
                                    + csvEsc(l.getCreatedAt() == null ? "" : l.getCreatedAt().toString()) + ","
                                    + csvEsc(l.getUsername() == null ? "" : l.getUsername()) + ","
                                    + csvEsc(l.getAction()) + ","
                                    + csvEsc(l.getDetail()) + "\n");
                            rows[0]++;
                        }
                        cursor = page.getContent().get(page.getNumberOfElements() - 1).getId();
                    }
                } else {
                    w.write("id,用户,主机,来源IP,开始,结束,结束原因,状态\n");
                    long cursor = Long.MAX_VALUE;
                    while (rows[0] < exportMaxRows) {
                        final long bound = cursor;
                        var page = sessionRepo.findAll(
                                sessionSpec.and((root, q, cb) -> cb.lessThan(root.get("id"), bound)),
                                PageRequest.of(0, (int) Math.min(exportBatch, exportMaxRows - rows[0]),
                                        Sort.by(Sort.Direction.DESC, "id")));
                        if (page.isEmpty()) break;
                        for (var s : page.getContent()) {
                            w.write(s.getId() + ","
                                    + csvEsc(s.getUsername()) + ","
                                    + csvEsc(s.getHostName()) + ","
                                    + csvEsc(s.getClientIp() == null ? "" : s.getClientIp()) + ","
                                    + csvEsc(s.getStartedAt() == null ? "" : s.getStartedAt().toString()) + ","
                                    + csvEsc(s.getEndedAt() == null ? "" : s.getEndedAt().toString()) + ","
                                    + csvEsc(s.getEndReason() == null ? "" : s.getEndReason()) + ","
                                    + csvEsc(s.getState() == null ? "ACTIVE" : s.getState()) + "\n");
                            rows[0]++;
                        }
                        cursor = page.getContent().get(page.getNumberOfElements() - 1).getId();
                    }
                }
                auditService.log(me, action, filterDesc + " rows=" + rows[0]);
            } catch (IOException e) {
                auditService.log(me, action, filterDesc + " rows=" + rows[0] + "（传输中断）");
                throw new UncheckedIOException(e);
            }
        };
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(java.time.LocalDateTime.now());
        String filename = (logs ? "webshell-audit-logs-" : "webshell-sessions-") + stamp + ".csv";
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .body(body);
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

    /**
     * 接受 ISO Instant / "yyyy-MM-dd HH:mm[:ss]" / datetime-local 的 "yyyy-MM-ddTHH:mm[:ss]"，
     * 空白返回 null（= 不过滤）。
     * v0.6.7：非法值抛 IllegalArgumentException（→ 400）——原先静默返回 null，from/to 过滤
     * 条件被丢弃后接口返回的是未过滤全量结果；对审计场景是"所见范围大于请求范围"的正确性问题
     * （正常前端路径自 v0.6.4 起提交 ISO Instant，不受影响）。包级静态供单测。
     */
    static Instant parseInstant(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return Instant.parse(v);
        } catch (Exception e) {
            try {
                String s = v.replace('T', ' ');
                if (s.length() == 16) s += ":00"; // "yyyy-MM-dd HH:mm" 补秒
                return java.time.LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                        .atZone(java.time.ZoneId.systemDefault()).toInstant();
            } catch (Exception e2) {
                throw new IllegalArgumentException("时间参数非法: " + v + "（支持 ISO 8601 或 yyyy-MM-dd HH:mm[:ss]）");
            }
        }
    }

    /**
     * v0.6.2：录制目录单次列举（try-with-resources），把原先每行一次 Files.exists 的
     * N 次文件系统调用降为每请求 1 次目录枚举。目录不存在/IO 异常按"无录制"处理。
     * v0.6.6：目录名再加 3s TTL 缓存——/api/sessions 与 /sessions/parked 每请求枚举
     * 一次 recordings 目录（文件随会话线性增长），降为每 3s 至多重建一次。
     * 语义影响：会话结束/录制落盘后「回放」按钮最多延迟 3s 出现，可接受。
     */
    private final RecordingNamesCache recordingNames = new RecordingNamesCache(3000);

    /** 包级供单测：TTL 目录名缓存（volatile 双检，过期重建） */
    static final class RecordingNamesCache {
        private final long ttlMs;
        private volatile Set<String> cached = Set.of();
        private volatile long cachedAt = 0;

        RecordingNamesCache(long ttlMs) {
            this.ttlMs = ttlMs;
        }

        Set<String> get(java.util.function.Supplier<Set<String>> loader) {
            long now = System.currentTimeMillis();
            if (now - cachedAt < ttlMs) return cached; // 命中（含首次前 cachedAt=0 之外的常态路径）
            synchronized (this) {
                if (System.currentTimeMillis() - cachedAt < ttlMs) return cached;
                cached = loader.get();
                cachedAt = System.currentTimeMillis();
                return cached;
            }
        }
    }

    private Set<String> existingRecordingNames() {
        return recordingNames.get(() -> {
            try (var stream = Files.list(Path.of(props.getDataDir(), "recordings"))) {
                return stream.map(p -> p.getFileName().toString()).collect(java.util.stream.Collectors.toSet());
            } catch (IOException e) {
                return Set.of();
            }
        });
    }

    private Map<String, Object> toItem(TerminalSessionEntity s, Set<String> recordings) {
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
        m.put("recording", s.getRecordingPath() != null
                && recordings.contains(Path.of(s.getRecordingPath()).getFileName().toString()));
        return m;
    }

    /**
     * 操作日志列表（F4.1）。v0.3.2 优化：与导出一致，user/from/to 过滤条件下推到 SQL
     * （复用 auditLogSpec）——此前仅支持整表倒序分页，审计排查只能靠翻页。
     * v0.5.1：非 ADMIN 只返回本人日志（S 系列"审计内容限制访问权限"）。
     */
    @GetMapping("/audit-logs")
    public Map<String, Object> auditLogs(@RequestParam(required = false) String user,
                                         @RequestParam(required = false) String from,
                                         @RequestParam(required = false) String to,
                                         @RequestParam(defaultValue = "0") int page,
                                         @RequestParam(defaultValue = "20") int size,
                                         Authentication auth) {
        AppUserDetails me = (AppUserDetails) auth.getPrincipal();
        var result = auditLogRepo.findAll(
                AuditService.auditLogSpec(user, parseInstant(from), parseInstant(to),
                        me.isAdmin() ? null : me.getId()),
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                        Sort.by(Sort.Direction.DESC, "createdAt")));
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
