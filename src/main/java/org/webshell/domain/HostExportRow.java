package org.webshell.domain;

/**
 * v0.6.6 主机清单导出投影（构造表达式）：仅 CSV 导出列，永不含凭据（S18）。
 * 此前导出走 findAll() 整表加载实体，连带 secret_cipher LOB（私钥可达数 KB/台）。
 */
public record HostExportRow(String name, String hostname, int port, String sshUsername,
                            HostEntity.AuthType authType, String groupName, String remark) {}
