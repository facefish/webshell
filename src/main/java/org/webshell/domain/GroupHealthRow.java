package org.webshell.domain;

/**
 * v0.6.6 分组健康聚合行（构造表达式投影）：分组 × 巡检状态一行，total 为该组该状态主机数。
 * 仪表盘 hostStats 只需要 groupName/lastCheckStatus 两列——此前经 listVisible 加载完整
 * HostEntity（含 secret_cipher LOB）再内存计数，而仪表盘默认 60s 自动刷新。
 */
public record GroupHealthRow(String groupName, String lastCheckStatus, long total) {}
