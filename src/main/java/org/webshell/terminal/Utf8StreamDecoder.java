package org.webshell.terminal;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 终端字节流 → 文本的增量 UTF-8 解码器：多字节字符（中文/emoji）跨读取块边界时
 * 不会因分块转换而损坏（录制文件是审计"完整真相"，F9.3）。非法字节按替换符处理，
 * 与终端容错行为一致。每个输入流一个实例（stdout/stderr 各自持有未完成序列）；
 * 非线程安全，由所属泵线程独占调用。
 */
public final class Utf8StreamDecoder {

    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);

    /** 上一块尾部未完成的多字节序列，留待与后续字节拼接 */
    private ByteBuffer pending = ByteBuffer.allocate(0);

    /** 解码一块字节；尾部不完整序列保留到下次调用，返回本次可确定的文本 */
    public String decode(byte[] data, int off, int len) {
        if (len == 0 && !pending.hasRemaining()) return "";
        ByteBuffer in;
        if (pending.hasRemaining()) {
            in = ByteBuffer.allocate(pending.remaining() + len);
            in.put(pending).put(data, off, len).flip();
        } else {
            in = ByteBuffer.wrap(data, off, len);
        }
        return drain(in, false);
    }

    public String decode(byte[] data) {
        return decode(data, 0, data.length);
    }

    /** 流结束：残留的不完整序列以替换符收尾 */
    public String flush() {
        if (!pending.hasRemaining()) return "";
        return drain(pending, true);
    }

    private String drain(ByteBuffer in, boolean end) {
        // UTF-8 每字节至多产出一个 char，容量按输入字节数分配即可
        CharBuffer out = CharBuffer.allocate(in.remaining() + 8);
        decoder.decode(in, out, end);
        if (end) decoder.flush(out);
        if (in.hasRemaining()) {
            pending = ByteBuffer.allocate(in.remaining());
            pending.put(in).flip();
        } else {
            pending = ByteBuffer.allocate(0);
        }
        out.flip();
        return out.toString();
    }
}
