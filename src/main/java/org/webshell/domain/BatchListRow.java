package org.webshell.domain;

import java.time.Instant;

/**
 * v0.6.9 批量历史列表投影：commandText 由 DB 侧 substring 截 121 字符（控制器再做
 * 空白折叠 + 120 截断），不再为列表页加载 commandText/variablesJson LONGVARCHAR
 * （单条上限 64KB × 页大小 100，原先一页最坏白拉 ~6MB LOB 后立即丢弃原文）。
 * v0.8：追加 cancelledCount——取消任务的 成功/失败/超时 三项不再加总为 total。
 */
public record BatchListRow(Long id, String commandPreview, BatchTaskEntity.Status status,
                           String username, Instant createdAt, Instant finishedAt,
                           int totalHosts, int successCount, int failedCount, int timeoutCount,
                           int cancelledCount) {}
