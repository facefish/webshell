package org.webshell.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * RFC 6238 TOTP（HMAC-SHA1，6 位数字，30s 步长）+ Base32 + 恢复码工具（F8）。
 * 自实现以保持零第三方依赖；测试覆盖 RFC 6238 官方向量。
 */
public final class TotpUtil {

    private static final char[] B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();
    /** 恢复码字符集：去除易混淆的 I/O/0/1 */
    private static final String RC_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private TotpUtil() {}

    /** 生成 20 字节随机密钥，Base32 编码（无填充） */
    public static String generateSecret() {
        byte[] raw = new byte[20];
        RANDOM.nextBytes(raw);
        return base32Encode(raw);
    }

    public static String base32Encode(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length * 8 + 4) / 5);
        int buffer = 0, bits = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;
            while (bits >= 5) {
                sb.append(B32[(buffer >>> (bits - 5)) & 31]);
                bits -= 5;
            }
        }
        if (bits > 0) sb.append(B32[(buffer << (5 - bits)) & 31]);
        return sb.toString();
    }

    public static byte[] base32Decode(String encoded) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0, bits = 0;
        for (char c : encoded.toCharArray()) {
            if (c == '=' || c == ' ' || c == '-') continue;
            int v;
            if (c >= 'A' && c <= 'Z') v = c - 'A';
            else if (c >= 'a' && c <= 'z') v = c - 'a';
            else if (c >= '2' && c <= '7') v = c - '2' + 26;
            else throw new IllegalArgumentException("非法 Base32 字符: " + c);
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out.write((buffer >>> (bits - 8)) & 0xFF);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }

    /** 用当前系统时间校验（±1 窗口容差，S14）。登录/开关 2FA 路径自 v0.7 起改用
     *  {@link #verifyStep}（重放防护）；此布尔版仅供无重放语义的调用与向量测试。 */
    public static boolean verify(String base32Secret, String code) {
        return verify(base32Secret, code, System.currentTimeMillis() / 1000L, 1);
    }

    /** 包内可见：供 RFC 向量测试注入固定时间 */
    static boolean verify(String base32Secret, String code, long unixSeconds, int window) {
        return verifyStep(base32Secret, code, unixSeconds, window) >= 0;
    }

    /** v0.7 重放防护：命中时返回该动态码的绝对步进（unixSeconds/30 + 窗口偏移，
     *  同一码的绝对步进恒定，不受校验时刻滑动影响），未命中返回 -1。
     *  服务端记录已消费的最大步进（users.last_totp_step，经 UserRepo.advanceTotpStep
     *  原子推进），仅严格更大的步进可通过——同一码在有效窗内二次提交必被拒（RFC 6238 §5.2） */
    public static long verifyStep(String base32Secret, String code) {
        return verifyStep(base32Secret, code, System.currentTimeMillis() / 1000L, 1);
    }

    static long verifyStep(String base32Secret, String code, long unixSeconds, int window) {
        if (code == null || !code.trim().matches("\\d{6}")) return -1;
        byte[] key = base32Decode(base32Secret);
        long step = unixSeconds / 30L;
        int expected = Integer.parseInt(code.trim());
        for (int i = -window; i <= window; i++) {
            if (hotp(key, step + i) == expected) return step + i;
        }
        return -1;
    }

    /** RFC 4226 HOTP 截断，取模 10^6 */
    static int hotp(byte[] key, long counter) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(java.nio.ByteBuffer.allocate(8).putLong(counter).array());
            int off = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[off] & 0x7F) << 24) | ((hash[off + 1] & 0xFF) << 16)
                    | ((hash[off + 2] & 0xFF) << 8) | (hash[off + 3] & 0xFF);
            return binary % 1_000_000;
        } catch (Exception e) {
            throw new IllegalStateException("TOTP 计算失败", e);
        }
    }

    // ---------- 恢复码（F8.2） ----------

    public static List<String> generateRecoveryCodes(int n) {
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            StringBuilder sb = new StringBuilder(9);
            for (int j = 0; j < 8; j++) {
                if (j == 4) sb.append('-');
                sb.append(RC_CHARS.charAt(RANDOM.nextInt(RC_CHARS.length())));
            }
            out.add(sb.toString());
        }
        return out;
    }

    public static String normalizeRecoveryCode(String code) {
        return code == null ? "" : code.trim().toUpperCase().replace("-", "").replace(" ", "");
    }

    public static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 计算失败", e);
        }
    }
}
