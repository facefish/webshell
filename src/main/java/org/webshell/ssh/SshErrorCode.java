package org.webshell.ssh;

/** 终端与批量执行共用的错误码（对应 spec 5.2 节错误码 + 批量执行扩展）。 */
public enum SshErrorCode {
    HOST_UNREACHABLE("无法连接目标主机（网络不通/端口未开放/超时）"),
    AUTH_FAILED("认证失败：用户名或密码/私钥不正确"),
    HOSTKEY_CHANGED("主机公钥指纹变更，连接已拒绝（可能的中间人攻击，请人工核实）"),
    TARGET_NOT_ALLOWED("目标地址被安全策略拒绝（环回/链路本地/云元数据/白名单外）"),
    KEY_INVALID("私钥格式无法解析或 passphrase 错误");

    private final String defaultMessage;

    SshErrorCode(String defaultMessage) { this.defaultMessage = defaultMessage; }

    public String getDefaultMessage() { return defaultMessage; }

    public static class SshException extends RuntimeException {
        private final SshErrorCode code;

        public SshException(SshErrorCode code, String message, Throwable cause) {
            super(message != null ? message : code.getDefaultMessage(), cause);
            this.code = code;
        }

        public SshErrorCode getCode() { return code; }
    }
}
