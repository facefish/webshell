package org.webshell.ssh;

import net.schmizz.sshj.userauth.keyprovider.KeyProvider;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * v0.5.2：私钥内存加载（SshKeyLoader）。SSHJ 0.38 的 SSHClient.loadKeys(String,…) 系列
 * 按「文件路径」解释参数（无字符串入口），故独立实现按内容探测格式 + Reader 初始化。
 * 两把密钥均为测试专用（ed25519，passphrase 分别为 testphrase / 无）。
 */
class SshKeyLoadingTest {

    private static final String ED25519_ENCRYPTED = """
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABDbxiBuvv
            PGpgsES4HQqZN/AAAAGAAAAAEAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIAjHljpnxuJX8D8c
            b7nQqxmnQQ3lLKQdnxJNaQl+PAG+AAAAkFIS/uBVO2wPEief/MKE8RzkfDi9q8WtG2PETz
            kZGhhh22+92tTXfWLM2tka9VC/2k5k1MKvFxHP4UHqjWjE2M17zD7ekTiDSeGgY25HyDTs
            k/GRn31uRDp5FB29DybVcjAZtD0X9ZlnuKTi9DTwL5HguZrgGNfb4F0sMOAUG9eK17mvZB
            XIljMuFiySqzinTw==
            -----END OPENSSH PRIVATE KEY-----
            """;

    private static final String ED25519_PLAIN = """
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW
            QyNTUxOQAAACDHoAronPyeaZbEqiKdqrdEeu1V7LWMkxuBDCKdOI63FQAAAJhjwoVwY8KF
            cAAAAAtzc2gtZWQyNTUxOQAAACDHoAronPyeaZbEqiKdqrdEeu1V7LWMkxuBDCKdOI63FQ
            AAAEBkWz0ht/PtXKbEigK615hPkK64ASUNwL1bEpirT0tChcegCuic/J5plsSqIp2qt0R6
            7VXstYyTG4EMIp04jrcVAAAAFHdlYnNoZWxsLXRlc3Qtbm9wYXNzAQ==
            -----END OPENSSH PRIVATE KEY-----
            """;

    @Test
    void loadEncryptedKeyWithCorrectPassphrase() throws Exception {
        KeyProvider provider = SshKeyLoader.load(ED25519_ENCRYPTED, "testphrase");
        assertNotNull(provider.getPublic());
        assertEquals("ssh-ed25519", provider.getType().toString());
    }

    @Test
    void loadEncryptedKeyWithWrongPassphraseFails() {
        assertThrows(IOException.class, () -> SshKeyLoader.load(ED25519_ENCRYPTED, "wrong"));
    }

    @Test
    void loadEncryptedKeyWithoutPassphraseFails() {
        assertThrows(IOException.class, () -> SshKeyLoader.load(ED25519_ENCRYPTED, null));
    }

    @Test
    void loadPlainKeyWithoutPassphrase() throws Exception {
        KeyProvider provider = SshKeyLoader.load(ED25519_PLAIN, null);
        assertNotNull(provider.getPublic());
    }

    @Test
    void loadGarbageFails() {
        assertThrows(IOException.class, () -> SshKeyLoader.load("not a key", null));
    }
}
