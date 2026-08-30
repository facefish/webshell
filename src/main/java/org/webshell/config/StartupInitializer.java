package org.webshell.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.webshell.crypto.CredentialCipher;
import org.webshell.domain.BatchTaskEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.BatchTaskRepo;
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
    private final CredentialCipher cipher;

    public StartupInitializer(AppProperties props, UserRepo userRepo, PasswordEncoder encoder,
                              BatchTaskRepo batchTaskRepo, CredentialCipher cipher) {
        this.props = props;
        this.userRepo = userRepo;
        this.encoder = encoder;
        this.batchTaskRepo = batchTaskRepo;
        this.cipher = cipher;
    }

    @Override
    public void run(String... args) throws Exception {
        Files.createDirectories(Path.of(props.getDataDir(), "recordings"));

        if (userRepo.count() == 0) {
            UserEntity admin = new UserEntity();
            admin.setUsername(props.getDefaultAdmin().getUsername());
            admin.setPasswordHash(encoder.encode(props.getDefaultAdmin().getPassword()));
            admin.setRole(UserEntity.Role.ADMIN);
            userRepo.save(admin);
            log.warn("已创建默认管理员 {}（初始密码见 README，请立即修改）", admin.getUsername());
        }

        List<BatchTaskEntity> stale = batchTaskRepo.findByStatusAndCreatedAtBefore(
                BatchTaskEntity.Status.RUNNING, Instant.now().minusSeconds(3600));
        for (BatchTaskEntity t : stale) {
            t.setStatus(BatchTaskEntity.Status.PARTIAL);
            t.setFinishedAt(Instant.now());
            batchTaskRepo.save(t);
            log.warn("修正服务重启遗留的 RUNNING 任务 #{} → PARTIAL", t.getId());
        }
        log.info("WebShell 启动完成（凭据加密与主密钥就绪）");
    }
}
