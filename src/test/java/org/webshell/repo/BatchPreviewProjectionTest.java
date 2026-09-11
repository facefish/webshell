package org.webshell.repo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.webshell.domain.BatchResultPreview;
import org.webshell.domain.BatchTaskResultEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v0.6.1 批量结果投影查询（findPreviewsByTaskId / findHostIdsByTaskId / findStatusesByTaskId）
 * 的 H2 真实执行验证：SUBSTRING/LENGTH 对 LONGVARCHAR 列的裁剪结果与全文一致，
 * 空输出列投影为 null——详情轮询不再加载 LOB 全文。
 */
@DataJpaTest
class BatchPreviewProjectionTest {

    @Autowired
    private BatchTaskResultRepo repo;

    private BatchTaskResultEntity result(long taskId, long hostId, String stdout, String stderr) {
        BatchTaskResultEntity r = new BatchTaskResultEntity();
        r.setTaskId(taskId);
        r.setHostId(hostId);
        r.setHostName("h" + hostId);
        r.setHostEndpoint("h" + hostId + ":22");
        r.setStatus(BatchTaskResultEntity.Status.SUCCESS);
        r.setExitCode(0);
        r.setDurationMs(123L);
        r.setStdout(stdout); // null 显式覆盖实体默认的空串，用于验证空列投影
        r.setStderr(stderr);
        return repo.save(r);
    }

    @Test
    void previewProjectionMatchesFullColumn() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 2048 + 500; i++) sb.append('z');
        String full = sb.toString();
        BatchTaskResultEntity saved = result(100L, 1L, full, "err");

        List<BatchResultPreview> previews = repo.findPreviewsByTaskId(100L, 2048);

        assertEquals(1, previews.size());
        BatchResultPreview p = previews.get(0);
        assertEquals(saved.getId(), p.id());
        assertEquals(1L, p.hostId());
        assertEquals("h1", p.hostName());
        assertEquals(BatchTaskResultEntity.Status.SUCCESS, p.status());
        assertEquals(0, p.exitCode());
        assertEquals(123L, p.durationMs());
        assertEquals(2048, p.stdoutPreview().length(), "DB 侧预览长度应为 SUBSTRING 上限");
        assertTrue(full.startsWith(p.stdoutPreview()), "预览必须是全文的前缀");
        assertEquals(full.length(), p.stdoutLen(), "LENGTH 应如实返回全文长度");
        assertEquals("err", p.stderrPreview());
        assertEquals(3, p.stderrLen());
    }

    @Test
    void shortOutputPreviewEqualsFullText() {
        result(101L, 2L, "ok", "");

        BatchResultPreview p = repo.findPreviewsByTaskId(101L, 2048).get(0);

        assertEquals("ok", p.stdoutPreview());
        assertEquals(2, p.stdoutLen());
        assertEquals("", p.stderrPreview(), "空串列的预览仍为空串（区别于 null 列投影 null）");
        assertEquals(0, p.stderrLen());
    }

    @Test
    void nullOutputColumnsProjectToNull() {
        result(102L, 3L, null, null);

        BatchResultPreview p = repo.findPreviewsByTaskId(102L, 2048).get(0);

        assertNull(p.stdoutPreview(), "空 stdout 列的 SUBSTRING 投影为 null");
        assertNull(p.stdoutLen(), "空 stdout 列的 LENGTH 投影为 null");
        assertNull(p.stderrPreview());
        assertNull(p.stderrLen());
    }

    @Test
    void hostIdsAndStatusesProjections() {
        result(103L, 11L, "a", null);
        result(103L, 12L, "b", null);
        result(104L, 13L, "c", null);

        List<Long> hostIds = repo.findHostIdsByTaskId(103L);
        assertEquals(List.of(11L, 12L), hostIds.stream().sorted().toList());

        List<BatchTaskResultEntity.Status> statuses = repo.findStatusesByTaskId(104L);
        assertEquals(List.of(BatchTaskResultEntity.Status.SUCCESS), statuses);
    }
}
