package org.webshell.domain;

import java.time.Instant;

/**
 * v0.6.7：主机列表投影（GET /api/hosts）——列表页只需要这 14 列。
 * 此前经 listVisible 加载完整实体，含 secret_cipher/secret_nonce LOB（私钥型主机为 KB 级
 * Base64），而响应只用到 hasCredential 一个布尔；ADMIN 路径整表加载，主机页/终端侧栏/
 * 批量网格/文件下拉四个视图都拉这个接口。
 * hasCredential 由 JPQL case when 计算为布尔——绝不回传密文长度或内容（避免侧信道）。
 */
public record HostListRow(
        Long id,
        String name,
        String hostname,
        int port,
        String sshUsername,
        HostEntity.AuthType authType,
        boolean allowRecording,
        String groupName,
        String remark,
        String hostKeyFingerprint,
        boolean hasCredential,
        String lastCheckStatus,
        Instant lastCheckAt,
        Long ownerId) {}
