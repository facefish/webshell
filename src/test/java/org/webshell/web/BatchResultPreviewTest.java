package org.webshell.web;

import org.junit.jupiter.api.Test;
import org.webshell.domain.BatchResultPreview;
import org.webshell.domain.BatchTaskResultEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批量任务详情输出预览（v0.3.3 轮询瘦身；v0.6.1 输入改为 DB 投影）：
 * stdout/stderr 只回头部预览，全文长度与截断标志准确——轮询响应不再携带全部主机的完整输出。
 */
class BatchResultPreviewTest {

    private BatchResultPreview preview(String stdout, String stderr) {
        return new BatchResultPreview(1L, 2L, "h", "h:22",
                BatchTaskResultEntity.Status.SUCCESS, 0, 5L, null,
                stdout, stdout == null ? null : stdout.length(),
                stderr, stderr == null ? null : stderr.length());
    }

    @Test
    void shortOutputPassedThroughUntruncated() {
        Map<String, Object> m = BatchTaskController.resultPreview(preview("ok", "warn"));
        assertEquals("ok", m.get("stdout"));
        assertEquals("warn", m.get("stderr"));
        assertEquals(2, m.get("stdoutLen"));
        assertEquals(4, m.get("stderrLen"));
        assertFalse((Boolean) m.get("stdoutTruncated"));
        assertFalse((Boolean) m.get("stderrTruncated"));
    }

    @Test
    void longOutputTruncatedToPreviewWithExactLength() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < BatchTaskController.PREVIEW_CHARS + 1000; i++) sb.append('x');
        String full = sb.toString();
        // 模拟 DB 投影：预览=SUBSTRING 全文头部，长度=LENGTH 全文
        Map<String, Object> m = BatchTaskController.resultPreview(new BatchResultPreview(
                1L, 2L, "h", "h:22", BatchTaskResultEntity.Status.SUCCESS, 0, 5L, null,
                full.substring(0, BatchTaskController.PREVIEW_CHARS), full.length(), null, null));

        assertEquals(BatchTaskController.PREVIEW_CHARS, ((String) m.get("stdout")).length(),
                "stdout 只应携带头部预览");
        assertEquals(sb.length(), m.get("stdoutLen"), "全文长度应如实上报");
        assertTrue((Boolean) m.get("stdoutTruncated"));
        assertTrue(full.startsWith((String) m.get("stdout")), "预览必须是全文的前缀");
    }

    @Test
    void boundaryExactlyAtLimitNotTruncated() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < BatchTaskController.PREVIEW_CHARS; i++) sb.append('y');
        Map<String, Object> m = BatchTaskController.resultPreview(preview(sb.toString(), ""));
        assertEquals(sb.length(), ((String) m.get("stdout")).length());
        assertFalse((Boolean) m.get("stdoutTruncated"), "恰好等于预览长度不应标记截断");
    }

    @Test
    void nullFieldsSafe() {
        // DB 投影对空输出列返回 null（而非实体默认的空串）
        Map<String, Object> m = BatchTaskController.resultPreview(preview(null, null));
        assertEquals("", m.get("stdout"));
        assertEquals("", m.get("stderr"));
        assertEquals(0, m.get("stdoutLen"));
        assertEquals(0, m.get("stderrLen"));
        assertFalse((Boolean) m.get("stdoutTruncated"));
        assertFalse((Boolean) m.get("stderrTruncated"));
    }
}
