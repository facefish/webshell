package org.webshell.repo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.transaction.support.TransactionTemplate;
import org.webshell.domain.UserEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * v0.7：advanceTotpStep 条件更新（TOTP 重放防护）的 H2 真实执行验证——
 * 仅严格更大的步进可推进（1 行），同步进（重放）/更小步进（旧码）0 行。
 * 单条 UPDATE 的原子性由条件谓词保证（并发双消费必有一路 0 行），无需锁。
 */
@DataJpaTest
class UserTotpStepTest {

    @Autowired
    private UserRepo repo;

    @Autowired
    private TransactionTemplate tx;

    private UserEntity user() {
        UserEntity u = new UserEntity();
        u.setUsername("alice-" + System.nanoTime());
        u.setPasswordHash("x");
        return repo.save(u);
    }

    @Test
    void monotonicAdvanceRejectsReplayAndOlderSteps() {
        UserEntity u = user();

        tx.executeWithoutResult(t -> assertEquals(1, repo.advanceTotpStep(u.getId(), 1000),
                "首次（last_totp_step 为 null）任何步进都推进"));

        tx.executeWithoutResult(t -> assertEquals(0, repo.advanceTotpStep(u.getId(), 1000),
                "同步进 = 同码重放，必须 0 行"));
        tx.executeWithoutResult(t -> assertEquals(0, repo.advanceTotpStep(u.getId(), 999),
                "更小步进 = 旧码，必须 0 行"));

        tx.executeWithoutResult(t -> assertEquals(1, repo.advanceTotpStep(u.getId(), 1001),
                "严格更大的步进正常推进"));

        assertEquals(1001L, repo.findById(u.getId()).orElseThrow().getLastTotpStep());
    }
}
