package org.webshell.ssh;

import net.schmizz.sshj.sftp.SFTPClient;

import java.io.Closeable;
import java.io.IOException;

/**
 * SFTP 通道（F7）：持有 SFTPClient，close 时通过 Release 归还底层 SSH 连接
 * （v0.4 起入池复用；sftp.close() 失败视为连接不健康，池会直接断开）。
 */
public class SftpChannel implements Closeable {

    /** 归还底层连接：healthy=false 表示连接已不可靠，应断开而非缓存 */
    public interface Release {
        void release(boolean healthy);
    }

    private final SFTPClient sftp;
    private final Release release;

    public SftpChannel(SFTPClient sftp, Release release) {
        this.sftp = sftp;
        this.release = release;
    }

    public SFTPClient sftp() {
        return sftp;
    }

    @Override
    public void close() throws IOException {
        boolean healthy = true;
        try {
            sftp.close();
        } catch (IOException e) {
            healthy = false;
            throw e;
        } catch (Exception e) {
            healthy = false;
            throw new IOException(e);
        } finally {
            release.release(healthy);
        }
    }
}
