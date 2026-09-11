package org.webshell.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "webshell")
public class AppProperties {

    private String masterKey = "";
    private String dataDir = "./data";
    private Admin defaultAdmin = new Admin();
    private Terminal terminal = new Terminal();
    private TargetGuard targetGuard = new TargetGuard();
    private Batch batch = new Batch();
    private Retention retention = new Retention();
    private Sftp sftp = new Sftp();
    private SshPool sshPool = new SshPool();
    private Hosts hosts = new Hosts();
    private Ssh ssh = new Ssh();
    private Security security = new Security();
    private Commands commands = new Commands();
    private Webhook webhook = new Webhook();

    public static class Admin {
        private String username = "admin";
        private String password = "admin123";

        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
    }

    public static class Terminal {
        private int idleTimeoutMin = 15;
        private int heartbeatTimeoutSec = 60;
        private int sshKeepaliveSec = 30;
        /** F9 会话暂留时长（分钟）：WS 异常断开后服务端保留 SSH 通道供恢复；0 = 关闭 */
        private int parkMin = 5;
        /** v0.6.2：每用户最大暂留会话数（每个暂留会话占 1 条 SSH shell + 泵线程），超限踢除最旧；0 = 不限制 */
        private int maxParkedPerUser = 5;
        /** WS 单帧消息缓冲上限（KB）：终端粘贴大段脚本时分块发送，服务端需允许对应帧大小（v0.5.2） */
        private int wsMaxMessageKb = 256;
        /** v0.6.9：单次发送时限（毫秒），经 ConcurrentWebSocketSessionDecorator 生效——
         *  慢客户端时发送排队，超时限/超缓冲即主动断开（而非泵线程无限期阻塞）；0 = 关闭装饰保护 */
        private int wsSendTimeoutMs = 5000;
        /** v0.6.9：发送缓冲上限（KB）：排队待发的输出帧总量超过即断开会话 */
        private int wsSendBufferKb = 512;
        /** v0.6.9：单会话录像大小上限（MB，按字符近似）：刷屏输出不再写出无界 .cast 文件；0 = 不限制 */
        private int maxRecordingMb = 256;

        public int getIdleTimeoutMin() { return idleTimeoutMin; }
        public void setIdleTimeoutMin(int v) { this.idleTimeoutMin = v; }
        public int getHeartbeatTimeoutSec() { return heartbeatTimeoutSec; }
        public void setHeartbeatTimeoutSec(int v) { this.heartbeatTimeoutSec = v; }
        public int getSshKeepaliveSec() { return sshKeepaliveSec; }
        public void setSshKeepaliveSec(int v) { this.sshKeepaliveSec = v; }
        public int getParkMin() { return parkMin; }
        public void setParkMin(int v) { this.parkMin = v; }
        public int getMaxParkedPerUser() { return maxParkedPerUser; }
        public void setMaxParkedPerUser(int v) { this.maxParkedPerUser = v; }
        public int getWsMaxMessageKb() { return wsMaxMessageKb; }
        public void setWsMaxMessageKb(int v) { this.wsMaxMessageKb = v; }
        public int getWsSendTimeoutMs() { return wsSendTimeoutMs; }
        public void setWsSendTimeoutMs(int v) { this.wsSendTimeoutMs = v; }
        public int getWsSendBufferKb() { return wsSendBufferKb; }
        public void setWsSendBufferKb(int v) { this.wsSendBufferKb = v; }
        public int getMaxRecordingMb() { return maxRecordingMb; }
        public void setMaxRecordingMb(int v) { this.maxRecordingMb = v; }
    }

    /** SSH 建连参数（v0.5.2）：TCP 建连与握手（banner/kex/认证）整体有界，防止僵死服务器挂死调用线程 */
    public static class Ssh {
        /** TCP 建连超时（毫秒） */
        private int tcpConnectTimeoutMs = 10_000;
        /** 握手整体读超时（秒）：banner+密钥交换+认证；认证成功后恢复阻塞读（长连接靠 keepalive） */
        private int handshakeTimeoutSec = 20;

        public int getTcpConnectTimeoutMs() { return tcpConnectTimeoutMs; }
        public void setTcpConnectTimeoutMs(int v) { this.tcpConnectTimeoutMs = v; }
        public int getHandshakeTimeoutSec() { return handshakeTimeoutSec; }
        public void setHandshakeTimeoutSec(int v) { this.handshakeTimeoutSec = v; }
    }

    public static class TargetGuard {
        private String mode = "blacklist"; // blacklist | whitelist
        private boolean allowLoopback = false;
        private java.util.List<String> whitelist = new java.util.ArrayList<>();
        private java.util.List<String> blacklistExtra = new java.util.ArrayList<>();

        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public boolean isAllowLoopback() { return allowLoopback; }
        public void setAllowLoopback(boolean v) { this.allowLoopback = v; }
        public java.util.List<String> getWhitelist() { return whitelist; }
        public void setWhitelist(java.util.List<String> v) { this.whitelist = v; }
        public java.util.List<String> getBlacklistExtra() { return blacklistExtra; }
        public void setBlacklistExtra(java.util.List<String> v) { this.blacklistExtra = v; }
    }

    public static class Batch {
        private int maxHosts = 100;
        private int concurrency = 10;
        private int defaultTimeoutSec = 60;
        private int maxTimeoutSec = 300;
        private long outputLimitBytes = 1024 * 1024;
        private int perUserRunning = 3;
        private int retentionDays = 90;
        /** v0.6.7：单任务命令文本字符上限（渲染后文本落库前校验）；0 = 不限制 */
        private int maxCommandChars = 65536;

        public int getMaxHosts() { return maxHosts; }
        public void setMaxHosts(int v) { this.maxHosts = v; }
        public int getConcurrency() { return concurrency; }
        public void setConcurrency(int v) { this.concurrency = v; }
        public int getDefaultTimeoutSec() { return defaultTimeoutSec; }
        public void setDefaultTimeoutSec(int v) { this.defaultTimeoutSec = v; }
        public int getMaxTimeoutSec() { return maxTimeoutSec; }
        public void setMaxTimeoutSec(int v) { this.maxTimeoutSec = v; }
        public long getOutputLimitBytes() { return outputLimitBytes; }
        public void setOutputLimitBytes(long v) { this.outputLimitBytes = v; }
        public int getPerUserRunning() { return perUserRunning; }
        public void setPerUserRunning(int v) { this.perUserRunning = v; }
        public int getRetentionDays() { return retentionDays; }
        public void setRetentionDays(int v) { this.retentionDays = v; }
        public int getMaxCommandChars() { return maxCommandChars; }
        public void setMaxCommandChars(int v) { this.maxCommandChars = v; }
    }

    /** 数据保留清理（每日 04:15）：超期的已结束终端会话（含录制文件）与审计操作日志 */
    public static class Retention {
        /** 已结束（CLOSED）终端会话及其录制文件保留天数；0 = 永久保留 */
        private int sessionDays = 90;
        /** 审计操作日志保留天数；0 = 永久保留（合规默认） */
        private int auditLogDays = 0;

        public int getSessionDays() { return sessionDays; }
        public void setSessionDays(int v) { this.sessionDays = v; }
        public int getAuditLogDays() { return auditLogDays; }
        public void setAuditLogDays(int v) { this.auditLogDays = v; }
    }

    /** SFTP 文件管理（F7）：单文件传输上限与列目录条目上限 */
    public static class Sftp {
        private int uploadLimitMb = 500;
        private int downloadLimitMb = 500;
        private int maxListEntries = 2000;

        public int getUploadLimitMb() { return uploadLimitMb; }
        public void setUploadLimitMb(int v) { uploadLimitMb = v; }
        public int getDownloadLimitMb() { return downloadLimitMb; }
        public void setDownloadLimitMb(int v) { downloadLimitMb = v; }
        public int getMaxListEntries() { return maxListEntries; }
        public void setMaxListEntries(int v) { maxListEntries = v; }
    }

    /** SSH 连接复用池（v0.4）：批量 exec 与 SFTP 操作释放后的空闲连接缓存（详见 docs/优化方案-v0.4-SSH连接池.md） */
    public static class SshPool {
        /** 总开关；false 时借用恒空、归还恒断开（回到 v0.3.x 每次新建行为） */
        private boolean enabled = true;
        /** 单主机空闲连接上限 */
        private int maxIdlePerHost = 3;
        /** 全局空闲连接上限（防止大批量任务后持有过多 fd） */
        private int maxTotalIdle = 32;
        /** 空闲保留秒数；0 = 禁用复用（等价关闭） */
        private int maxIdleSec = 120;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { enabled = v; }
        public int getMaxIdlePerHost() { return maxIdlePerHost; }
        public void setMaxIdlePerHost(int v) { maxIdlePerHost = v; }
        public int getMaxTotalIdle() { return maxTotalIdle; }
        public void setMaxTotalIdle(int v) { maxTotalIdle = v; }
        public int getMaxIdleSec() { return maxIdleSec; }
        public void setMaxIdleSec(int v) { maxIdleSec = v; }
    }

    /** 主机批量操作（F10）：CSV 导入行数上限与批量巡检并发/批量上限 */
    public static class Hosts {
        /** 单次 CSV 导入数据行上限 */
        private int maxImportRows = 500;
        /** 批量连通性巡检并发上限 */
        private int checkConcurrency = 10;
        /** 单次批量巡检主机数上限 */
        private int checkBatchLimit = 100;

        public int getMaxImportRows() { return maxImportRows; }
        public void setMaxImportRows(int v) { maxImportRows = v; }
        public int getCheckConcurrency() { return checkConcurrency; }
        public void setCheckConcurrency(int v) { checkConcurrency = v; }
        public int getCheckBatchLimit() { return checkBatchLimit; }
        public void setCheckBatchLimit(int v) { checkBatchLimit = v; }
    }

    /** 账号时效复核（v0.6.8）：逐请求核对 enabled/role/凭证纪元，停用/降权/改密后旧会话失效 */
    public static class Security {
        /** 复核缓存 TTL（秒）：用户变更路径主动逐出缓存（立即生效），此值只是兜底间隔；0 = 关闭复核 */
        private int accountCheckSec = 30;
        /** v0.6.10：同一来源 IP 10 分钟窗口内登录失败（含验证码尝试）的锁定阈值（跨用户名累计）；
         *  0 = 关闭 IP 维度。防单 IP 低频遍历用户名的 spraying（按用户名的计数对它不生效） */
        private int loginMaxFailsPerIp = 30;
        /** v0.6.10：可信代理列表（精确 IP 或 IPv4 CIDR，如 10.0.0.0/8）。仅当 TCP 对端命中时才
         *  采信 X-Forwarded-For（取最右不可信跳）；为空（默认）时 XFF 一律不采信（最左段可伪造） */
        private java.util.List<String> trustedProxies = new java.util.ArrayList<>();
        /** v0.6.11：登录失败（密码错/验证码错）响应前的固定延迟毫秒数；0 = 关闭。
         *  锁定阈值（用户名 5 次/IP 30 次）之前的尝试原先可全速并发，此延迟同时降低
         *  「恶意按用户名锁定受害者」的性价比（攻击者付出同样的时间成本） */
        private int loginFailDelayMs = 500;
        /** v0.7.1：application/json 请求体服务端大小上限（字节）。声明超限直接 413 不读 body，
         *  chunked 超限在读流时截断（防匿名端点被超大 JSON 全量缓冲压堆）；multipart 不受此限
         *  （已有容器层 max-request-size）。默认 1MB 覆盖所有合法请求（最大为导入 CSV ~150KB）；
         *  0 = 关闭 */
        private long maxJsonBodyBytes = 1048576L;

        public int getAccountCheckSec() { return accountCheckSec; }
        public void setAccountCheckSec(int v) { accountCheckSec = v; }
        public int getLoginMaxFailsPerIp() { return loginMaxFailsPerIp; }
        public void setLoginMaxFailsPerIp(int v) { loginMaxFailsPerIp = v; }
        public java.util.List<String> getTrustedProxies() { return trustedProxies; }
        public void setTrustedProxies(java.util.List<String> v) { trustedProxies = v; }
        public int getLoginFailDelayMs() { return loginFailDelayMs; }
        public void setLoginFailDelayMs(int v) { loginFailDelayMs = v; }
        public long getMaxJsonBodyBytes() { return maxJsonBodyBytes; }
        public void setMaxJsonBodyBytes(long v) { maxJsonBodyBytes = v; }
    }

    /** 命令库（F5）输入边界（v0.6.8）：name/tags/remark 上限与列宽一致，content 可配 */
    public static class Commands {
        /** 命令内容字符上限；0 = 不限制 */
        private int maxContentChars = 65536;

        public int getMaxContentChars() { return maxContentChars; }
        public void setMaxContentChars(int v) { maxContentChars = v; }
    }

    /** 批量任务完成 Webhook 通知（F11，v0.7）：任务收尾后向接收端 POST 事件 JSON。
     *  仅服务端配置（application.yaml/环境变量），无 Web 修改入口——URL 属可信配置，
     *  开放界面配置会引入 SSRF 面。默认关闭。 */
    public static class Webhook {
        /** 接收端 URL；空 = 功能关闭 */
        private String url = "";
        /** HMAC-SHA256 签名密钥；空 = 不带签名头 */
        private String secret = "";
        /** 连接与响应整体超时（毫秒） */
        private int timeoutMs = 5000;
        /** v0.7.1：投递失败（非 2xx/IO 异常）后的重试次数；0 = 不重试（v0.7.0 单次行为）。
         *  重试在同一虚拟线程内退避后重发，全部失败仍只记日志 */
        private int retries = 2;
        /** v0.7.1：每次重试前的固定退避（毫秒） */
        private int retryBackoffMs = 5000;

        public String getUrl() { return url; }
        public void setUrl(String v) { this.url = v; }
        public String getSecret() { return secret; }
        public void setSecret(String v) { this.secret = v; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int v) { timeoutMs = v; }
        public int getRetries() { return retries; }
        public void setRetries(int v) { retries = v; }
        public int getRetryBackoffMs() { return retryBackoffMs; }
        public void setRetryBackoffMs(int v) { retryBackoffMs = v; }
    }

    public String getMasterKey() { return masterKey; }
    public void setMasterKey(String v) { this.masterKey = v; }
    public String getDataDir() { return dataDir; }
    public void setDataDir(String v) { this.dataDir = v; }
    public Admin getDefaultAdmin() { return defaultAdmin; }
    public void setDefaultAdmin(Admin v) { this.defaultAdmin = v; }
    public Terminal getTerminal() { return terminal; }
    public void setTerminal(Terminal v) { this.terminal = v; }
    public TargetGuard getTargetGuard() { return targetGuard; }
    public void setTargetGuard(TargetGuard v) { this.targetGuard = v; }
    public Batch getBatch() { return batch; }
    public void setBatch(Batch v) { this.batch = v; }
    public Retention getRetention() { return retention; }
    public void setRetention(Retention v) { retention = v; }
    public Sftp getSftp() { return sftp; }
    public void setSftp(Sftp v) { sftp = v; }
    public SshPool getSshPool() { return sshPool; }
    public void setSshPool(SshPool v) { this.sshPool = v; }
    public Hosts getHosts() { return hosts; }
    public void setHosts(Hosts v) { this.hosts = v; }
    public Ssh getSsh() { return ssh; }
    public void setSsh(Ssh v) { this.ssh = v; }
    public Security getSecurity() { return security; }
    public void setSecurity(Security v) { this.security = v; }
    public Commands getCommands() { return commands; }
    public void setCommands(Commands v) { this.commands = v; }
    public Webhook getWebhook() { return webhook; }
    public void setWebhook(Webhook v) { this.webhook = v; }
}
