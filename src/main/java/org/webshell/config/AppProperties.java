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

        public int getIdleTimeoutMin() { return idleTimeoutMin; }
        public void setIdleTimeoutMin(int v) { this.idleTimeoutMin = v; }
        public int getHeartbeatTimeoutSec() { return heartbeatTimeoutSec; }
        public void setHeartbeatTimeoutSec(int v) { this.heartbeatTimeoutSec = v; }
        public int getSshKeepaliveSec() { return sshKeepaliveSec; }
        public void setSshKeepaliveSec(int v) { this.sshKeepaliveSec = v; }
        public int getParkMin() { return parkMin; }
        public void setParkMin(int v) { this.parkMin = v; }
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
}
