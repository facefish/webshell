package org.webshell.crypto;

import org.webshell.domain.HostEntity;

/**
 * 凭据信封：密码认证时 secret=密码；私钥认证时 secret=PEM 私钥文本，passphrase 可空。
 * 序列化为 JSON 后整体加密存入 hosts.secret_cipher（S3）。
 */
public record CredentialRecord(HostEntity.AuthType type, String secret, String passphrase) {
}
