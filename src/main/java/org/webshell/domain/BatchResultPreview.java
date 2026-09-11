package org.webshell.domain;

/**
 * 批量结果行的查询投影（v0.6.1）：详情轮询只需轻量列 + 输出预览，
 * 不再加载 stdout/stderr LOB 全文——预览与全文长度由 DB 侧 SUBSTRING/LENGTH 计算，
 * 空输出列投影为 null（由 controller 映射回 ""/0/false）。
 */
public record BatchResultPreview(Long id, Long hostId, String hostName, String hostEndpoint,
                                 BatchTaskResultEntity.Status status, Integer exitCode, Long durationMs,
                                 String errorMsg, String stdoutPreview, Integer stdoutLen,
                                 String stderrPreview, Integer stderrLen) {}
