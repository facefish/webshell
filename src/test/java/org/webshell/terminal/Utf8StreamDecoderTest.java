package org.webshell.terminal;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 增量 UTF-8 解码：多字节字符在任意字节边界切分后仍能正确重组，
 * 否则审计录制（.cast）中会出现 U+FFFD 乱码。
 */
class Utf8StreamDecoderTest {

    private static final String SAMPLE = "中文abc混合🎉emoji-END-日本語テスト";

    /** 在每个可能的字节边界切成两块，重组结果必须与整块解码一致 */
    @Test
    void reassemblesAcrossEveryByteBoundary() {
        byte[] bytes = SAMPLE.getBytes(StandardCharsets.UTF_8);
        String expected = new String(bytes, StandardCharsets.UTF_8);
        for (int split = 1; split < bytes.length; split++) {
            Utf8StreamDecoder d = new Utf8StreamDecoder();
            String got = d.decode(bytes, 0, split) + d.decode(bytes, split, bytes.length - split);
            assertEquals(expected, got, "切分点 " + split + " 处多字节字符被损坏");
        }
    }

    /** 逐字节喂入（最极端的碎块），中文与 4 字节 emoji 必须完整 */
    @Test
    void byteByByteFeeding() {
        Utf8StreamDecoder d = new Utf8StreamDecoder();
        StringBuilder sb = new StringBuilder();
        for (byte b : SAMPLE.getBytes(StandardCharsets.UTF_8)) {
            sb.append(d.decode(new byte[]{b}));
        }
        assertEquals(SAMPLE, sb.toString());
    }

    /** 流结束时残留的不完整序列输出替换符（不抛异常、不丢字节） */
    @Test
    void flushEmitsReplacementForTruncatedSequence() {
        byte[] emoji = "🎉".getBytes(StandardCharsets.UTF_8); // 4 字节
        Utf8StreamDecoder d = new Utf8StreamDecoder();
        String part = d.decode(emoji, 0, 3); // 只喂前 3 字节
        assertTrue(part.isEmpty(), "不完整序列不应产出文本");
        assertEquals("\uFFFD", d.flush());
    }

    /** 流正常结束后 flush 应无输出 */
    @Test
    void flushAfterCompleteStreamIsEmpty() {
        Utf8StreamDecoder d = new Utf8StreamDecoder();
        assertEquals("ok-", d.decode("ok-".getBytes(StandardCharsets.UTF_8)));
        assertEquals("", d.flush());
    }

    /** 非法字节（0xFF）以替换符呈现，且不影响后续合法字符 */
    @Test
    void invalidBytesReplacedWithoutBreakingStream() {
        Utf8StreamDecoder d = new Utf8StreamDecoder();
        String got = d.decode(new byte[]{0x61, (byte) 0xFF, 0x62})
                + d.decode("中文".getBytes(StandardCharsets.UTF_8));
        assertEquals("a\uFFFDb中文", got);
    }

    /** 残留序列与新块拼接后正确解码（两块合成一个完整 emoji） */
    @Test
    void pendingJoinsNextChunk() {
        byte[] emoji = "🚀".getBytes(StandardCharsets.UTF_8);
        Utf8StreamDecoder d = new Utf8StreamDecoder();
        String first = d.decode(emoji, 0, 2);
        assertTrue(first.isEmpty());
        String second = d.decode(emoji, 2, 2);
        assertEquals("🚀", second);
    }
}
