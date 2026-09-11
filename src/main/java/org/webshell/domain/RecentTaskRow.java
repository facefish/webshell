package org.webshell.domain;

import java.time.Instant;

/**
 * v0.6.6 仪表盘"最近批量任务"投影：commandText 由 DB 侧 substring 截 61 字符
 * （服务端再裁为 60 + 省略号），不再为 Top5 预览加载整段 commandText CLOB。
 */
public record RecentTaskRow(Long id, String command, BatchTaskEntity.Status status, String username,
                            Instant createdAt, int successCount, int totalHosts) {}
