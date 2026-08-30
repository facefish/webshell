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
 */
public class CastRecorder implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CastRecorder.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final BufferedWriter writer;
    private final long startNanos = System.nanoTime();

    public CastRecorder(Path file, int cols, int rows) {
        try {
            Files.createDirectories(file.getParent());
            this.writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Header header = new Header(2, Math.max(cols, 10), Math.max(rows, 4),
                    Instant.now().getEpochSecond(),
                    java.util.Map.of("SHELL", "/bin/bash", "TERM", "xterm-256color"));
            writer.write(MAPPER.writeValueAsString(header));
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            throw new IllegalStateException("无法创建录制文件: " + file, e);
        }
        log.debug("asciinema 录制开始: {}", file);
    }

    private record Header(int version, int width, int height, long timestamp, java.util.Map<String, String> env) {}

    private double elapsedSeconds() {
        return (System.nanoTime() - startNanos) / 1_000_000_000.0;
    }

    public synchronized void writeOutput(String text) {
        if (text.isEmpty()) return;
        writeEvent("o", text);
    }

    public synchronized void writeResize(int cols, int rows) {
        writeEvent("r", cols + "x" + rows);
    }

    private void writeEvent(String code, String data) {
        try {
            // asciinema v2：[秒(6位小数), 事件码, 数据]
            writer.write("[" + String.format("%.6f", elapsedSeconds()) + ", " + quote(code) + ", " + quote(data) + "]");
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            log.warn("录制写入失败: {}", e.getMessage());
        }
    }

    private String quote(String s) {
        try {
            return MAPPER.writeValueAsString(s);
        } catch (Exception e) {
            return "\"\"";
        }
    }

    @Override
    public void close() {
        try { writer.close(); } catch (IOException ignore) {}
    }
}
