package org.webshell.ssh;

import org.junit.jupiter.api.Test;
import org.webshell.MiniSshd;
import org.webshell.config.AppProperties;
import org.webshell.domain.HostEntity;

import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v0.8（F12）：exec 等待期取消的真实链路回归——命令含 block 挂起，取消源 500ms 后翻转，
 * 期望通道被关闭、结果 cancelled=true 且不超时。冒烟中曾出现取消后行被判 FAILED（errorMsg 空），
 * 本用例固化取消语义。
 */
class SshExecCancelTest {

    @Test
    void cancelDuringExecAbortsCommand() throws Exception {
        org.apache.sshd.server.SshServer sshd = MiniSshd.create(0, Files.createTempDirectory("home"));
        sshd.start();
        try {
            AppProperties props = new AppProperties();
            props.setDataDir(Files.createTempDirectory("data").toString());
            props.getTargetGuard().setAllowLoopback(true);
            SshConnectionService svc = new SshConnectionService(
                    props, new AddressGuard(props), new SshConnectionPool(props));

            HostEntity h = new HostEntity();
            h.setId(1L);
            h.setName("t");
            h.setHostname("127.0.0.1");
            h.setPort(sshd.getPort());
            h.setSshUsername("test");

            AtomicInteger flip = new AtomicInteger();
            Thread.ofVirtual().start(() -> {
                try { Thread.sleep(500); } catch (InterruptedException ignore) {}
                flip.set(1);
            });

            long t0 = System.currentTimeMillis();
            ExecResult r = svc.exec(h, new org.webshell.crypto.CredentialRecord(
                            HostEntity.AuthType.PASSWORD, "pw", ""),
                    "block-me", 30, 65536, null, () -> flip.get() == 1);
            long dur = System.currentTimeMillis() - t0;

            assertTrue(r.cancelled(), "取消应中止命令: " + r + ", dur=" + dur + "ms");
            assertFalse(r.timedOut());
        } finally {
            try { sshd.stop(true); } catch (Exception ignore) {}
        }
    }
}
