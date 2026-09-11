package org.webshell.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * asciinema v2 格式录制器（F4.2）：文件为 JSON lines，
 * 首行 header，后续 [相对秒,"o",输出文本] / [相对秒,"r","cols x rows"]。
 * v0.3.2 优化：热路径去抖——时间戳手工格式化（不再走 String.format 的格式串解析），
 * flush 降频为最多每 250ms 一次（此前每事件一次 write syscall，刷屏输出时每秒数千次）；
 * resize 与 close 仍强制落盘，异常退出最多丢失 250ms 尾部。
 */
public class CastRecorder implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CastRecorder.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 去抖间隔：250ms；仅测试通过包级构造器注入不同值 */
    static final long FLUSH_INTERVAL_NANOS = 250_000_000L;

    private final BufferedWriter writer;
    private final long startNanos = System.nanoTime();
    private final long flushIntervalNanos;
    /** v0.6.9：大小上限（字符数，0 = 不限制）——刷屏输出不再写出无界 .cast 文件 */
    private final long maxChars;
    /** v0.6.9：累计写出字符数（按字符近似；终端输出以 ASCII 为主，UTF-8 多字节场景略保守） */
    private long written;
    private long lastFlushNanos = System.nanoTime();
    /** v0.6.8：写入失败（磁盘满/IO 错误）后置位——后续事件直接丢弃，不再往损坏文件
     *  追加残行（'[' 已写而 ']' 未写的行会让整个 cast 文件无法解析）。
     *  录制静默截断比文件损坏好：审计页仍能回放到故障点。 */
    private boolean broken = false;
    /** v0.6.9：达到大小上限后置位（复用 broken 的静默截断语义，单独标志便于日志区分原因） */
    private boolean sizeCapped = false;

    public CastRecorder(Path file, int cols, int rows) {
        this(file, cols, rows, 0L);
    }

    /** v0.6.9：maxChars ≤ 0 表示不限大小 */
    public CastRecorder(Path file, int cols, int rows, long maxChars) {
        this(file, cols, rows, FLUSH_INTERVAL_NANOS, maxChars);
    }

    /** 包级构造器：测试用确定性的 flush 间隔 */
    CastRecorder(Path file, int cols, int rows, long flushIntervalNanos, long maxChars) {
        this.flushIntervalNanos = flushIntervalNanos;
        this.maxChars = maxChars;
        try {
            Files.createDirectories(file.getParent());
            this.writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            writeHeader(cols, rows);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建录制文件: " + file, e);
        }
        log.debug("asciinema 录制开始: {}", file);
    }

    /** v0.6.8：测试注入 writer（模拟 IO 失败）用 */
    CastRecorder(BufferedWriter writer, long flushIntervalNanos) {
        this.writer = writer;
        this.flushIntervalNanos = flushIntervalNanos;
        this.maxChars = 0;
    }

    private void writeHeader(int cols, int rows) throws IOException {
        Header header = new Header(2, Math.max(cols, 10), Math.max(rows, 4),
                Instant.now().getEpochSecond(),
                java.util.Map.of("SHELL", "/bin/bash", "TERM", "xterm-256color"));
        writer.write(MAPPER.writeValueAsString(header));
        writer.newLine();
        writer.flush();
    }

    private record Header(int version, int width, int height, long timestamp, java.util.Map<String, String> env) {}

    public synchronized void writeOutput(String text) {
        if (text.isEmpty()) return;
        writeEvent("o", text, false);
    }

    public synchronized void writeResize(int cols, int rows) {
        // resize 是结构性事件（影响后续帧的呈现语义），立即落盘
        writeEvent("r", cols + "x" + rows, true);
    }

    private void writeEvent(String code, Object data, boolean forceFlush) {
        if (broken || sizeCapped) return; // 已损坏/超上限：丢弃后续事件，避免向文件追加无法解析的残行
        try {
            // asciinema v2：[秒(6位小数), 事件码, 数据]
            long nanos = System.nanoTime() - startNanos;
            String codeJson = quote(code);
            String dataJson = quote(data);
            int len = codeJson.length() + dataJson.length() + 28;
            if (maxChars > 0 && written + len > maxChars) {
                // v0.6.9：本事件会越限 → 不写，置位封顶（文件停在最后一个完整行，且不超上限）
                sizeCapped = true;
                writer.flush();
                log.warn("录像达到大小上限（约 {} MB），本会话后续输出不再录制", maxChars / 1024 / 1024);
                return;
            }
            writer.write('[');
            writer.write(Long.toString(nanos / 1_000_000_000L));
            writer.write('.');
            // +1e6 后取 substring 实现 6 位零填充，避免 String.format 的格式串解析开销
            writer.write(Long.toString(nanos / 1_000_000L % 1_000_000L + 1_000_000L), 1, 6);
            writer.write(", ");
            writer.write(codeJson);
            writer.write(", ");
            writer.write(dataJson);
            writer.write(']');
            writer.newLine();
            written += len;
            long now = System.nanoTime();
            if (forceFlush || now - lastFlushNanos >= flushIntervalNanos) {
                writer.flush();
                lastFlushNanos = now;
            }
        } catch (IOException e) {
            broken = true;
            log.warn("录制写入失败，本会话后续输出不再录制: {}", e.getMessage());
        }
    }

    private String quote(Object s) {
        try {
            return MAPPER.writeValueAsString(s);
        } catch (Exception e) {
            return "\"\"";
        }
    }

    @Override
    public synchronized void close() {
        // v0.6.8：close 自带 flush——原先 flush(); close(); 连写，flush 抛异常（磁盘满时
        // 最易发生）则 close 被跳过，每次该场景泄漏一个文件句柄。只 close，异常吞掉。
        try { writer.close(); } catch (IOException ignore) {}
    }
}
