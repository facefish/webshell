package org.webshell.domain;

/**
 * v0.6.8 保留清理投影：只取 id + 录制文件路径——原先整实体读入
 * （超期会话可能积压大量行），分批删除时也不需要其他字段。
 */
public record SessionPurgeRow(Long id, String recordingPath) {}
