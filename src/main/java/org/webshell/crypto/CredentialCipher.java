package org.webshell.crypto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.webshell.config.AppProperties;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 凭据静态加密：AES-256-GCM（S3）。
 * 主密钥来源：环境变量/配置 WEBSHELL_MASTER_KEY（Base64, 32 字节）；
 * 未配置时首次启动自动生成并写入 {dataDir}/master.key（开箱即用，生产请用环境变量）。
 */
public class CredentialCipher {

    private static final Logger log = LoggerFactory.getLogger(CredentialCipher.class);
    private static final int GCM_TAG_BITS = 128;
    private static final int NONCE_BYTES = 12;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private final ObjectMapper mapper = new ObjectMapper();

    public CredentialCipher(AppProperties props) {
        this.key = new SecretKeySpec(loadOrCreateMasterKey(props), "AES");
    }

    private byte[] loadOrCreateMasterKey(AppProperties props) {
        String configured = props.getMasterKey();
        if (configured != null && !configured.isBlank()) {
            byte[] decoded = Base64.getDecoder().decode(configured.trim());
            if (decoded.length != 32) {
                throw new IllegalStateException("WEBSHELL_MASTER_KEY 必须是 Base64 编码的 32 字节");
            }
            return decoded;
        }
        Path keyFile = Path.of(props.getDataDir(), "master.key");
        try {
            if (Files.exists(keyFile)) {
                byte[] decoded = Base64.getDecoder().decode(Files.readString(keyFile).trim());
                if (decoded.length != 32) throw new IllegalStateException("master.key 内容非法");
                return decoded;
            }
            byte[] generated = new byte[32];
            random.nextBytes(generated);
            Files.createDirectories(keyFile.getParent());
            Files.writeString(keyFile, Base64.getEncoder().encodeToString(generated), StandardCharsets.UTF_8);
            log.warn("未配置 WEBSHELL_MASTER_KEY，已自动生成主密钥并保存到 {}（生产环境请改用环境变量注入）", keyFile.toAbsolutePath());
            return generated;
        } catch (IOException e) {
            throw new IllegalStateException("无法加载/生成主密钥: " + e.getMessage(), e);
        }
    }

    public record Sealed(byte[] cipher, byte[] nonce) {}

    public Sealed seal(CredentialRecord record) {
        try {
            return sealBytes(mapper.writeValueAsBytes(record));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("凭据序列化失败", e);
        }
    }

    public CredentialRecord unseal(byte[] cipherBytes, byte[] nonce) {
        try {
            return mapper.readValue(unsealBytes(cipherBytes, nonce), CredentialRecord.class);
        } catch (Exception e) {
            throw new IllegalStateException("凭据解密失败（主密钥是否变更？）", e);
        }
    }

    /** 任意字节的对称加密封装——TOTP 密钥等敏感数据与凭据共用同一方案（S3/S14） */
    public Sealed sealBytes(byte[] plain) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            return new Sealed(cipher.doFinal(plain), nonce);
        } catch (Exception e) {
            throw new IllegalStateException("加密失败", e);
        }
    }

    public byte[] unsealBytes(byte[] cipherBytes, byte[] nonce) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            return cipher.doFinal(cipherBytes);
        } catch (Exception e) {
            throw new IllegalStateException("解密失败（主密钥是否变更？）", e);
        }
    }

    /**
     * 主密钥原始字节，仅供进程内派生用途（如"记住此设备"Cookie 的 HMAC 签名，F8.3）。
     * 严禁写入日志或任何响应。
     */
    public byte[] masterKeyBytes() {
        return key.getEncoded();
    }
}
