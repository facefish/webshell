package org.webshell.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.webshell.config.AppProperties;
import org.webshell.domain.HostEntity;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CredentialCipherTest {

    @Test
    void sealAndUnsealRoundtrip(@TempDir Path dir) {
        AppProperties props = new AppProperties();
        props.setDataDir(dir.toString());
        CredentialCipher cipher = new CredentialCipher(props);

        CredentialRecord in = new CredentialRecord(HostEntity.AuthType.KEY,
                "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n", "pass123");
        CredentialCipher.Sealed sealed = cipher.seal(in);

        assertNotNull(sealed.nonce());
        assertEquals(12, sealed.nonce().length);
        assertNotEquals(in.secret(), new String(sealed.cipher()));

        CredentialRecord out = cipher.unseal(sealed.cipher(), sealed.nonce());
        assertEquals(in, out);
    }

    @Test
    void tamperFails(@TempDir Path dir) {
        AppProperties props = new AppProperties();
        props.setDataDir(dir.toString());
        CredentialCipher cipher = new CredentialCipher(props);
        CredentialCipher.Sealed sealed = cipher.seal(
                new CredentialRecord(HostEntity.AuthType.PASSWORD, "secret", ""));
        byte[] tampered = sealed.cipher().clone();
        tampered[0] ^= 0x01;
        assertThrows(Exception.class, () -> cipher.unseal(tampered, sealed.nonce()));
    }

    @Test
    void keyFilePersistedAcrossInstances(@TempDir Path dir) {
        AppProperties props = new AppProperties();
        props.setDataDir(dir.toString());
        CredentialCipher c1 = new CredentialCipher(props);
        CredentialCipher.Sealed sealed = c1.seal(new CredentialRecord(HostEntity.AuthType.PASSWORD, "s3cret", ""));
        // 新实例（同 dataDir）应能解密
        CredentialCipher c2 = new CredentialCipher(props);
        assertEquals("s3cret", c2.unseal(sealed.cipher(), sealed.nonce()).secret());
    }

    @Test
    void sealBytesRoundtrip(@TempDir Path dir) {
        // F8：TOTP 密钥等任意字节与凭据共用同一 AES-256-GCM 方案
        AppProperties props = new AppProperties();
        props.setDataDir(dir.toString());
        CredentialCipher cipher = new CredentialCipher(props);
        byte[] plain = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP".getBytes();
        CredentialCipher.Sealed sealed = cipher.sealBytes(plain);
        assertArrayEquals(plain, cipher.unsealBytes(sealed.cipher(), sealed.nonce()));
        byte[] tampered = sealed.cipher().clone();
        tampered[0] ^= 0x01;
        assertThrows(Exception.class, () -> cipher.unsealBytes(tampered, sealed.nonce()));
    }
}
