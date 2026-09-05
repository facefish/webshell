package org.webshell.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TotpUtilTest {

    // RFC 6238 附录 B（HMAC-SHA1）：密钥为 ASCII "12345678901234567890"
    private static final String RFC_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    private static final String RFC_SECRET_B32 = TotpUtil.base32Encode(
            "12345678901234567890".getBytes(StandardCharsets.UTF_8));

    @Test
    void rfc6238Vectors() {
        assertEquals(RFC_SECRET, RFC_SECRET_B32);
        // 8 位官方值取模 10^6 即 6 位结果
        assertTrue(TotpUtil.verify(RFC_SECRET, "287082", 59L, 0));
        assertTrue(TotpUtil.verify(RFC_SECRET, "081804", 1111111109L, 0));
        assertTrue(TotpUtil.verify(RFC_SECRET, "050471", 1111111111L, 0));
        assertTrue(TotpUtil.verify(RFC_SECRET, "005924", 1234567890L, 0));
        assertTrue(TotpUtil.verify(RFC_SECRET, "279037", 2000000000L, 0));
        assertTrue(TotpUtil.verify(RFC_SECRET, "353130", 20000000000L, 0));
    }

    @Test
    void wrongCodeRejected() {
        assertFalse(TotpUtil.verify(RFC_SECRET, "000000", 59L, 0));
        // 相邻步长的正确码在 window=0 下必须拒绝
        String codeAtStep2 = String.valueOf(TotpUtil.hotp(TotpUtil.base32Decode(RFC_SECRET), 2));
        String zeroPadded = ("000000" + codeAtStep2).substring(codeAtStep2.length());
        assertFalse(TotpUtil.verify(RFC_SECRET, zeroPadded, 59L, 0));
    }

    @Test
    void windowTolerance() {
        // T+30s 时刻校验 T 的码，±1 窗口内应通过
        int codePrev = TotpUtil.hotp(TotpUtil.base32Decode(RFC_SECRET), 1);
        String prev = pad(codePrev);
        assertTrue(TotpUtil.verify(RFC_SECRET, prev, 89L, 1));
        assertFalse(TotpUtil.verify(RFC_SECRET, prev, 89L, 0));
    }

    @Test
    void malformedCodeRejected() {
        assertFalse(TotpUtil.verify(RFC_SECRET, null, 59L, 1));
        assertFalse(TotpUtil.verify(RFC_SECRET, "", 59L, 1));
        assertFalse(TotpUtil.verify(RFC_SECRET, "28708", 59L, 1));
        assertFalse(TotpUtil.verify(RFC_SECRET, "28708a", 59L, 1));
        assertFalse(TotpUtil.verify(RFC_SECRET, "abcdef", 59L, 1));
    }

    @Test
    void base32Roundtrip() {
        byte[] raw = new byte[32];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte) (i * 7 + 1);
        assertArrayEquals(raw, TotpUtil.base32Decode(TotpUtil.base32Encode(raw)));
    }

    @Test
    void recoveryCodes() {
        List<String> codes = TotpUtil.generateRecoveryCodes(10);
        assertEquals(10, codes.size());
        for (String c : codes) {
            assertTrue(c.matches("[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}"), "格式: " + c);
        }
        // 哈希校验与归一化（大小写/横杠不敏感）
        String hash = TotpUtil.sha256Hex(TotpUtil.normalizeRecoveryCode(codes.get(0)));
        assertEquals(hash, TotpUtil.sha256Hex(
                TotpUtil.normalizeRecoveryCode(codes.get(0).toLowerCase().replace("-", ""))));
        assertNotEquals(hash, TotpUtil.sha256Hex(TotpUtil.normalizeRecoveryCode(codes.get(1))));
    }

    private static String pad(int code) {
        return code < 100000 ? "0" + code : String.valueOf(code);
    }
}
