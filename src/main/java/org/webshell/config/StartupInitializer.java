package org.webshell.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.TerminalSessionEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.BatchTaskRepo;
import org.webshell.repo.BatchTaskResultRepo;
import org.webshell.repo.TerminalSessionRepo;
import org.webshell.repo.UserRepo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** 开箱即用初始化：数据目录、默认管理员（F1）、遗留 RUNNING 任务修正。 */
@Component
public class StartupInitializer implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupInitializer.class);

    private final AppProperties props;
    private final UserRepo userRepo;
    private final PasswordEncoder encoder;
    private final BatchTaskRepo batchTaskRepo;
    private final BatchTaskResultRepo batchTaskResultRepo;
    private final TerminalSessionRepo sessionRepo;
    private final CredentialCipher cipher;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    public StartupInitializer(AppProperties props, UserRepo userRepo, PasswordEncoder encoder,
                              BatchTaskRepo batchTaskRepo, BatchTaskResultRepo batchTaskResultRepo,
                              TerminalSessionRepo sessionRepo, CredentialCipher cipher,
                              org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.props = props;
        this.userRepo = userRepo;
        this.encoder = encoder;
        this.batchTaskRepo = batchTaskRepo;
        this.batchTaskResultRepo = batchTaskResultRepo;
        this.sessionRepo = sessionRepo;
        this.cipher = cipher;
        this.jdbc = jdbc;
    }

    @Override
    public void run(String... args) throws Exception {
        Files.createDirectories(Path.of(props.getDataDir(), "recordings"));
        widenBatchStatusEnums();

        if (userRepo.count() == 0) {
            UserEntity admin = new UserEntity();
            admin.setUsername(props.getDefaultAdmin().getUsername());
            admin.setPasswordHash(encoder.encode(props.getDefaultAdmin().getPassword()));
            admin.setRole(UserEntity.Role.ADMIN);
            admin.setPwdChangedAt(Instant.now());
            userRepo.save(admin);
            log.warn("已创建默认管理员 {}（初始密码见 README，请立即修改）", admin.getUsername());
        }

        // v0.6.8：id 投影 + 批量 UPDATE——原先整实体加载（连带 commandText/variablesJson LOB）
        // 只为 set 两个字段，遗留任务多时启动白白载入大量 LOB
        List<Long> staleIds = batchTaskRepo.findIdsByStatusAndCreatedAtBefore(
                BatchTaskEntity.Status.RUNNING, Instant.now().minusSeconds(3600));
        if (!staleIds.isEmpty()) {
            batchTaskRepo.markByIds(staleIds, BatchTaskEntity.Status.PARTIAL, Instant.now());
            // v0.6.2：结果行一并批修正为 FAILED——与 BatchService.cleanup 同构，
            // 消除"任务已 PARTIAL 而结果行一直显示执行中"直到次日 03:30 的状态矛盾
            batchTaskResultRepo.failPendingByTaskIds(staleIds, "服务重启中断");
            log.warn("修正服务重启遗留的 RUNNING 任务 {} 条 → PARTIAL", staleIds.size());
        }

        // v0.5.1：非优雅停止遗留的 ACTIVE/PARKED 会话同样修正——否则审计页永远显示
        // "进行中"，且保留清理只认 CLOSED，这些行连同录制文件永不回收
        List<TerminalSessionEntity> orphanSessions = sessionRepo.findByStateIn(List.of("ACTIVE", "PARKED"));
        if (!orphanSessions.isEmpty()) {
            Instant now = Instant.now();
            for (TerminalSessionEntity s : orphanSessions) {
                s.setState("CLOSED");
                s.setEndedAt(now);
                s.setEndReason("SERVER_RESTART");
                s.setParkedUntil(null);
            }
            sessionRepo.saveAll(orphanSessions);
            log.warn("修正服务重启遗留的终端会话 {} 条 → CLOSED（SERVER_RESTART）", orphanSessions.size());
        }
        log.info("WebShell 启动完成（凭据加密与主密钥就绪）");
    }

    /**
     * v0.8（F12）：H2 把 @Enumerated(STRING) 建为原生 ENUM 列，ddl-auto:update 只加列
     * 不扩展既有列的取值表——存量库上新增枚举值（任务/结果状态的 CANCELLED）若不显式
     * 扩容，写入与等值比较均报 "Value not permitted"（冒烟实测）。PG 的 status 列是
     * varchar（该 ALTER 语法非法），失败按 debug 跳过；新库列已含全部取值，重复执行无副作用。
     * 包级供测试驱动。后续任何枚举取值新增都必须在此补对应 ALTER。
     */
    void widenBatchStatusEnums() {
        String[] ddls = {
                "ALTER TABLE batch_tasks ALTER COLUMN status ENUM('RUNNING','FINISHED','PARTIAL','REJECTED','CANCELLED')",
                "ALTER TABLE batch_task_results ALTER COLUMN status ENUM('PENDING','RUNNING','SUCCESS','FAILED','TIMEOUT','CANCELLED')"
        };
        for (String ddl : ddls) {
            try {
                jdbc.execute(ddl);
            } catch (Exception e) {
                log.debug("状态枚举列扩容跳过（非 H2 枚举列或已是目标取值）: {}", e.getMessage());
            }
        }
    }
}
