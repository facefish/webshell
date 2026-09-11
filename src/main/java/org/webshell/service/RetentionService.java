package org.webshell.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.webshell.config.AppProperties;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.repo.TerminalSessionRepo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 数据保留清理：超期的已结束终端会话（连同录制文件）与审计操作日志（O2 优化）。
 * 批量任务已有 90 天清理（F6.6），此前 terminal_sessions 行与 data/recordings/*.cast
 * 无限增长。只处理 CLOSED 状态且 ended_at 早于阈值的会话——ACTIVE/PARKED 永不触碰；
 * 录制文件删除失败时保留该行待下次重试，避免出现无审计记录可查的孤儿录制文件。
 */
@Service
public class RetentionService {

    private static final Logger log = LoggerFactory.getLogger(RetentionService.class);
    /** 单批删除行数，避免大事务 */
    private static final int BATCH_SIZE = 500;

    private final AppProperties props;
    private final TerminalSessionRepo sessionRepo;
    private final AuditService auditService;

    public RetentionService(AppProperties props, TerminalSessionRepo sessionRepo, AuditService auditService) {
        this.props = props;
        this.sessionRepo = sessionRepo;
        this.auditService = auditService;
    }

    /** 每日 04:15（与批量任务清理 03:30 错开）；仅调度触发，启动时不执行 */
    @Scheduled(cron = "0 15 4 * * *")
    public void scheduled() {
        purge();
    }

    public void purge() {
        int sessions = purgeSessions();
        int logs = purgeAuditLogs();
        if (sessions > 0 || logs > 0) {
            auditService.log(null, "RETENTION_PURGED",
                    "保留清理：终端会话 " + sessions + " 条（含录制文件），审计日志 " + logs + " 条");
        }
    }

    private int purgeSessions() {
        int days = props.getRetention().getSessionDays();
        if (days <= 0) return 0;
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        // v0.6.8：投影 + 分批循环——原先 findByStateAndEndedAtBefore 无分页全量加载整实体，
        // 积压（或清理曾失败）后一次载入几十万行。每批取 500 条（按 id 排序保证分页稳定，
        // 已删行不会再出现）；文件删除失败的行保留待重试，下一轮仍排在结果头部，
        // 当某批全部删不动（ids 为空）时退出，防止失败行造成死循环。
        int purged = 0;
        while (true) {
            List<org.webshell.domain.SessionPurgeRow> batch = sessionRepo.findPurgeRows("CLOSED", cutoff,
                    org.springframework.data.domain.PageRequest.of(0, BATCH_SIZE,
                            org.springframework.data.domain.Sort.by("id")));
            if (batch.isEmpty()) break;
            List<Long> ids = new ArrayList<>(batch.size());
            for (org.webshell.domain.SessionPurgeRow row : batch) {
                if (deleteRecordingQuietly(row.id(), row.recordingPath())) ids.add(row.id());
            }
            if (ids.isEmpty()) break;
            sessionRepo.deleteAllByIdInBatch(ids);
            purged += ids.size();
        }
        if (purged > 0) log.info("保留清理：删除超期会话 {} 条（保留 {} 天）", purged, days);
        return purged;
    }

    private boolean deleteRecordingQuietly(Long id, String recordingPath) {
        if (recordingPath == null || recordingPath.isBlank()) return true;
        try {
            Files.deleteIfExists(Path.of(recordingPath));
            return true;
        } catch (IOException ex) {
            log.warn("录制文件删除失败，会话 #{} 保留待下次清理: {}", id, ex.getMessage());
            return false;
        }
    }

    private int purgeAuditLogs() {
        int days = props.getRetention().getAuditLogDays();
        if (days <= 0) return 0;
        int n = auditService.cleanup(Instant.now().minus(Duration.ofDays(days)));
        if (n > 0) log.info("保留清理：删除超期审计日志 {} 条（保留 {} 天）", n, days);
        return n;
    }
}
