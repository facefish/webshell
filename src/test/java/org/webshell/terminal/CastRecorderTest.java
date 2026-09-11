package org.webshell.terminal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 录制器热路径优化（v0.3.2）的行为验证：
 * 时间戳手工格式化后仍是合法 asciinema v2 事件行；去抖 flush 不丢数据
 * （resize/close 强制落盘），文件在任意时刻被读取都保持完整 JSON lines。
 */
class CastRecorderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** asciinema v2 事件时间戳：6 位小数 */
    private static final Pattern TS = Pattern.compile("\\d+\\.\\d{6}");

    @TempDir
    Path dir;

    private Path cast() {
        return dir.resolve("test.cast");
    }

    /** 输出事件行格式合法、时间戳 6 位小数且单调不减、内容与顺序完整（含中文/换行转义） */
    @Test
    void writesValidAsciiinemaV2Events() throws Exception {
        try (CastRecorder r = new CastRecorder(cast(), 120, 40)) {
            r.writeOutput("你好");
            r.writeOutput("line1\nline2");
            r.writeOutput("quote\"and\\slash");
            r.writeResize(200, 50);
            r.writeOutput("tail");
        }
        List<String> lines = Files.readAllLines(cast());
        assertEquals(6, lines.size(), "header + 5 事件");
        JsonNode header = MAPPER.readTree(lines.get(0));
        assertEquals(2, header.path("version").asInt());

        double prev = -1;
        for (int i = 1; i < lines.size(); i++) {
            JsonNode ev = MAPPER.readTree(lines.get(i));
            assertTrue(ev.isArray() && ev.size() == 3, "事件必须是 3 元素数组: " + lines.get(i));
            double t = ev.get(0).asDouble();
            assertTrue(TS.matcher(lines.get(i)).find(), "时间戳应为 6 位小数: " + lines.get(i));
            assertTrue(t >= prev, "时间戳单调不减");
            prev = t;
        }
        assertEquals("o", MAPPER.readTree(lines.get(1)).get(1).asText());
        assertEquals("你好", MAPPER.readTree(lines.get(1)).get(2).asText());
        assertEquals("r", MAPPER.readTree(lines.get(4)).get(1).asText());
        assertEquals("200x50", MAPPER.readTree(lines.get(4)).get(2).asText());
        assertEquals("tail", MAPPER.readTree(lines.get(5)).get(2).asText());
    }

    /**
     * 去抖（间隔设为 10 分钟排除时间因素）：普通输出滞留在缓冲区不落盘；
     * resize 立即强制落盘；close 把全部内容完整写出——任何路径都不丢事件。
     */
    @Test
    void debounceFlushesOnResizeAndCloseWithoutLosingEvents() throws Exception {
        Path f = cast();
        CastRecorder r = new CastRecorder(f, 80, 24, 10L * 60 * 1_000_000_000L, 0L);

        r.writeOutput("early");
        assertFalse(Files.readString(f).contains("early"), "间隔未到，输出应滞留在缓冲区");

        r.writeResize(100, 30);
        String afterResize = Files.readString(f);
        assertTrue(afterResize.contains("early"), "resize 应把此前缓冲的输出一并落盘");
        assertTrue(afterResize.contains("100x30"));

        r.writeOutput("late");
        assertFalse(Files.readString(f).contains("late"));

        r.close();
        String all = Files.readString(f);
        assertTrue(all.contains("late"), "close 必须写出全部残留事件");
        assertEquals(4, Files.readAllLines(f).size(), "header + 3 事件，一个不少");
    }

    /** 大批量输出（模拟 cat 大文件刷屏）后文件仍完整有效——去抖不引入数据丢失 */
    @Test
    void survivesLargeBurst() throws Exception {
        try (CastRecorder r = new CastRecorder(cast(), 100, 30)) {
            for (int i = 0; i < 20_000; i++) r.writeOutput("chunk-" + i);
        }
        List<String> lines = Files.readAllLines(cast());
        assertEquals(20_001, lines.size());
        assertEquals("chunk-19999", MAPPER.readTree(lines.get(20_000)).get(2).asText());
    }

    /** v0.6.8：底层写入抛 IOException（磁盘满）→ 置 broken，后续事件丢弃而非追加残行；
     *  close 时异常被吞掉，不向调用方抛出（会话关闭路径不受磁盘故障影响）。 */
    @Test
    void ioFailureStopsRecordingInsteadOfCorrupting() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.io.Writer backing = new java.io.Writer() {
            @Override public void write(char[] cbuf, int off, int len) throws java.io.IOException {
                calls.incrementAndGet();
                throw new java.io.IOException("disk full");
            }
            @Override public void flush() throws java.io.IOException { throw new java.io.IOException("disk full"); }
            @Override public void close() throws java.io.IOException { throw new java.io.IOException("disk full"); }
        };
        CastRecorder r = new CastRecorder(new java.io.BufferedWriter(backing), 0L); // 每事件必 flush
        assertDoesNotThrow(() -> {
            r.writeOutput("hello");   // flush 抛 IOException → 置 broken
            r.writeOutput("world");   // 已 broken：直接丢弃
            r.writeResize(80, 24);
            r.close();
        });
        // 触达底层流的只有第一次事件的 flush 和 close，之后的写入全部被丢弃
        assertTrue(calls.get() <= 2, "写入失败后不应继续写底层流, calls=" + calls.get());
    }

    /**
     * v0.6.9：达到大小上限（字符数）后停止录制——文件停在最后一个完整 JSON 行
     * （静默截断，文件保持可解析），超限事件全部丢弃；close 不受影响。
     */
    @Test
    void sizeCapStopsRecordingAtCompleteLine() throws Exception {
        Path f = cast();
        try (CastRecorder r = new CastRecorder(f, 80, 24, 0L, 100)) { // 每事件必 flush；上限 100 字符
            r.writeOutput("first-output");              // ~45 字符，写入
            r.writeOutput("second-longer-output");       // ~53 字符，累计 98，写入
            r.writeOutput("far-past-the-cap-should-be-dropped"); // 越限（98+67 > 100）→ 丢弃
        }
        List<String> lines = Files.readAllLines(f);
        String all = String.join("\n", lines);
        assertFalse(all.contains("far-past-the-cap"), "超上限后的事件必须丢弃");
        for (int i = 1; i < lines.size(); i++) {
            assertTrue(MAPPER.readTree(lines.get(i)).isArray(), "超限截断不得留下残行: " + lines.get(i));
        }
        assertTrue(lines.size() >= 3, "header + 至少一个事件");
    }
}
