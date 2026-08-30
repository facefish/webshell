package org.webshell.web;

import org.springframework.core.io.FileSystemResource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.repo.AuditLogRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.security.AppUserDetails;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 审计（F4）：交互会话列表、录制回放流、操作日志。 */
@RestController
@RequestMapping("/api")
public class SessionController {

    private final TerminalSessionRepo sessionRepo;
    private final AuditLogRepo auditLogRepo;

    public SessionController(TerminalSessionRepo sessionRepo, AuditLogRepo auditLogRepo) {
        this.sessionRepo = sessionRepo;
        this.auditLogRepo = auditLogRepo;
    }

    @GetMapping("/sessions")
    public Map<String, Object> sessions(@RequestParam(required = false) String user,
                                        @RequestParam(required = false) String host,
                                        @RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "20") int size,
                                        Authentication auth) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "startedAt"));
        Specification<TerminalSessionEntity> spec = (root, q, cb) -> {
            List<jakarta.persistence.criteria.Predicate> ps = new ArrayList<>();
            if (user != null && !user.isBlank()) ps.add(cb.like(root.get("username"), "%" + user + "%"));
            if (host != null && !host.isBlank()) ps.add(cb.like(root.get("hostName"), "%" + host + "%"));
            return cb.and(ps.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
        Page<TerminalSessionEntity> result = sessionRepo.findAll(spec, pageable);
        List<Map<String, Object>> items = result.getContent().stream().map(s -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", s.getId());
            m.put("username", s.getUsername());
            m.put("hostName", s.getHostName());
            m.put("clientIp", s.getClientIp() == null ? "" : s.getClientIp());
            m.put("startedAt", s.getStartedAt().toString());
            m.put("endedAt", s.getEndedAt() == null ? "" : s.getEndedAt().toString());
            m.put("endReason", s.getEndReason() == null ? "" : s.getEndReason());
            m.put("recording", s.getRecordingPath() != null && Files.exists(Path.of(s.getRecordingPath())));
            return m;
        }).toList();
        Map<String, Object> out = new HashMap<>();
        out.put("items", items);
        out.put("page", result.getNumber());
        out.put("totalPages", result.getTotalPages());
        out.put("totalElements", result.getTotalElements());
        return out;
    }

    /** asciinema v2 cast 流（F4.3，前端播放器拉取） */
    @GetMapping("/sessions/{id}/recording")
    public ResponseEntity<FileSystemResource> recording(@PathVariable Long id) {
        TerminalSessionEntity s = sessionRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在: " + id));
        if (s.getRecordingPath() == null) throw new IllegalArgumentException("该会话无录制");
        Path path = Path.of(s.getRecordingPath());
        if (!Files.exists(path)) throw new IllegalArgumentException("录制文件不存在");
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + id + ".cast\"")
                .body(new FileSystemResource(path));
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
