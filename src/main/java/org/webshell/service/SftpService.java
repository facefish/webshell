package org.webshell.service;

import net.schmizz.sshj.sftp.FileAttributes;
import net.schmizz.sshj.sftp.FileMode;
import net.schmizz.sshj.sftp.OpenMode;
import net.schmizz.sshj.sftp.RemoteFile;
import net.schmizz.sshj.sftp.RemoteResourceInfo;
import net.schmizz.sshj.sftp.Response;
import net.schmizz.sshj.sftp.SFTPClient;
import net.schmizz.sshj.sftp.SFTPException;
import net.schmizz.sshj.xfer.FilePermission;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.webshell.config.AppProperties;
import org.webshell.domain.HostEntity;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.SftpChannel;
import org.webshell.ssh.SshConnectionService;
import org.webshell.ssh.SshErrorCode;
import org.webshell.web.ApiException;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * SFTP 文件管理（F7）：目录浏览/上传/下载/重命名/删除/修改权限。
 * 连接经 SshConnectionPool 复用（v0.4，释放归还空闲池）；路径守卫只接受绝对路径且拒绝 ".."；
 * 审计只记主机与路径，永不记录文件内容（S 系列红线）。
 */
@Service
public class SftpService {

    private static final Logger log = LoggerFactory.getLogger(SftpService.class);

    private final HostService hostService;
    private final SshConnectionService ssh;
    private final AuditService auditService;
    private final AppProperties props;

    public SftpService(HostService hostService, SshConnectionService ssh,
                       AuditService auditService, AppProperties props) {
        this.hostService = hostService;
        this.ssh = ssh;
        this.auditService = auditService;
        this.props = props;
    }

    // ---------- DTO ----------

    public record Entry(String name, boolean isDir, long size, long mtimeMs, String mode) {}

    public record ListResult(String path, boolean truncated, List<Entry> entries) {}

    /** 下载句柄：流式响应期间保持 SSH/SFTP 通道，用毕由调用方 close */
    public record DownloadHandle(String fileName, long size, SftpChannel channel, InputStream in)
            implements Closeable {
        @Override
        public void close() throws IOException {
            try (in) {
                // RemoteFileInputStream 关闭时会一并关闭 RemoteFile
            } finally {
                channel.close();
            }
        }
    }

    // ---------- 路径守卫（纯函数，单测覆盖） ----------

    /** 仅接受绝对路径；归一化空段与 "."；出现 ".." 一律拒绝 */
    public static String normalize(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("仅支持绝对路径");
        }
        List<String> segs = new ArrayList<>();
        for (String s : path.split("/")) {
            if (s.isEmpty() || s.equals(".")) continue;
            if (s.equals("..")) throw new IllegalArgumentException("路径不允许包含 ..");
            segs.add(s);
        }
        return segs.isEmpty() ? "/" : "/" + String.join("/", segs);
    }

    /** 上传文件名/重命名新名的合法性（不含路径分隔符） */
    public static String requireFileName(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("文件名不能为空");
        name = name.trim();
        if (name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")
                || name.length() > 255) {
            throw new IllegalArgumentException("文件名非法");
        }
        return name;
    }

    /** 八进制权限串（如 "644"/"755"）转 int；0-7777 之外拒绝 */
    public static int parseOctalMode(String mode) {
        if (mode == null || !mode.matches("[0-7]{3,4}")) {
            throw new IllegalArgumentException("权限须为 3-4 位八进制，如 644");
        }
        return Integer.parseInt(mode, 8);
    }

    /** FileAttributes 权限位 → 三位八进制串（供前端展示/编辑） */
    public static String octalMode(FileAttributes attrs) {
        Set<FilePermission> p = attrs.getMode().getPermissions();
        int u = (p.contains(FilePermission.USR_R) ? 4 : 0) | (p.contains(FilePermission.USR_W) ? 2 : 0)
                | (p.contains(FilePermission.USR_X) ? 1 : 0);
        int g = (p.contains(FilePermission.GRP_R) ? 4 : 0) | (p.contains(FilePermission.GRP_W) ? 2 : 0)
                | (p.contains(FilePermission.GRP_X) ? 1 : 0);
        int o = (p.contains(FilePermission.OTH_R) ? 4 : 0) | (p.contains(FilePermission.OTH_W) ? 2 : 0)
                | (p.contains(FilePermission.OTH_X) ? 1 : 0);
        return "" + u + g + o;
    }

    // ---------- 操作 ----------

    /** 列目录；path 为空 = 账号 home（canonicalize(".")）。目录在前、名称排序，超出条数上限置 truncated。 */
    public ListResult list(AppUserDetails user, Long hostId, String path) {
        HostEntity host = hostService.getVisibleHost(hostId, user);
        String target = (path == null || path.isBlank()) ? null : normalize(path);
        try (SftpChannel ch = open(host)) {
            SFTPClient sftp = ch.sftp();
            String abs = target == null ? sftp.canonicalize(".") : target;
            FileAttributes attrs;
            try {
                attrs = sftp.stat(abs);
            } catch (SFTPException e) {
                throw notFound(abs, e);
            }
            if (attrs.getType() != FileMode.Type.DIRECTORY) {
                throw new IllegalArgumentException("不是目录: " + abs);
            }
            // v0.6.10：. / .. 过滤经 RemoteResourceFilter 下推到 SSHJ scan 逐条进行——
            // 此前 ls() 返回的整目录 List（含 . / ..）再复制出第二份过滤列表，超大目录双份驻留。
            // 排序（目录在前+名称序）与 truncated 判定仍需完整枚举，SFTP 协议无服务端排序。
            List<RemoteResourceInfo> visible = sftp.ls(abs, info -> {
                String n = nameOf(info.getPath());
                return !n.equals(".") && !n.equals("..");
            });
            visible.sort(Comparator.comparing(RemoteResourceInfo::isDirectory).reversed()
                    .thenComparing(info -> nameOf(info.getPath()).toLowerCase()));
            int cap = props.getSftp().getMaxListEntries();
            boolean truncated = visible.size() > cap;
            List<Entry> entries = visible.stream().limit(cap).map(SftpService::toEntry).toList();
            return new ListResult(abs, truncated, entries);
        } catch (SshErrorCode.SshException e) {
            throw sshError(e);
        } catch (SFTPException e) {
            throw sftpError(e);
        } catch (IOException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SFTP_ERROR", "SFTP 操作失败: " + e.getMessage());
        }
    }

    /** 打开下载流；下载前校验非目录、大小不超限。句柄由调用方负责关闭。 */
    public DownloadHandle download(AppUserDetails user, Long hostId, String path) {
        String abs = normalize(path);
        HostEntity host = hostService.getVisibleHost(hostId, user);
        long limit = props.getSftp().getDownloadLimitMb() * 1_048_576L;
        SftpChannel ch = null;
        try {
            ch = open(host);
            SFTPClient sftp = ch.sftp();
            FileAttributes attrs;
            try {
                attrs = sftp.stat(abs);
            } catch (SFTPException e) {
                throw notFound(abs, e);
            }
            if (attrs.getType() == FileMode.Type.DIRECTORY) {
                throw new IllegalArgumentException("不能下载目录: " + abs);
            }
            if (attrs.getSize() > limit) {
                throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "TOO_LARGE",
                        "文件超过单文件下载上限 " + props.getSftp().getDownloadLimitMb() + "MB");
            }
            RemoteFile file = sftp.open(abs);
            InputStream in = file.new RemoteFileInputStream();
            auditService.log(user, "SFTP_DOWNLOAD", "主机 " + host.getName() + " 下载 " + abs
                    + "（" + attrs.getSize() + " 字节）");
            return new DownloadHandle(nameOf(abs), attrs.getSize(), ch, in);
        } catch (SshErrorCode.SshException e) {
            closeQuietly(ch);
            throw sshError(e);
        } catch (SFTPException e) {
            closeQuietly(ch);
            throw sftpError(e);
        } catch (IOException e) {
            closeQuietly(ch);
            throw new ApiException(HttpStatus.BAD_REQUEST, "SFTP_ERROR", "SFTP 操作失败: " + e.getMessage());
        } catch (RuntimeException e) {
            closeQuietly(ch);
            throw e;
        }
    }

    /** 流式上传到指定目录；超限中止并清理半截文件，返回写入字节数 */
    public long upload(AppUserDetails user, Long hostId, String dir, String fileName, InputStream in) {
        String absDir = normalize(dir);
        String name = requireFileName(fileName);
        HostEntity host = hostService.getVisibleHost(hostId, user);
        long limit = props.getSftp().getUploadLimitMb() * 1_048_576L;
        String abs = absDir.equals("/") ? "/" + name : absDir + "/" + name;
        try (SftpChannel ch = open(host)) {
            SFTPClient sftp = ch.sftp();
            if (sftp.stat(absDir).getType() != FileMode.Type.DIRECTORY) {
                throw new IllegalArgumentException("目标不是目录: " + absDir);
            }
            RemoteFile file = sftp.open(abs, EnumSet.of(OpenMode.CREAT, OpenMode.WRITE, OpenMode.TRUNC));
            long total = 0;
            boolean done = false;
            try (OutputStream out = file.new RemoteFileOutputStream()) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > limit) {
                        throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "TOO_LARGE",
                                "文件超过单文件上传上限 " + props.getSftp().getUploadLimitMb() + "MB");
                    }
                    out.write(buf, 0, n);
                }
                done = true;
            } finally {
                if (!done) {
                    try { sftp.rm(abs); } catch (Exception ignore) {}
                }
            }
            auditService.log(user, "SFTP_UPLOAD", "主机 " + host.getName() + " 上传 " + abs
                    + "（" + total + " 字节）");
            return total;
        } catch (SshErrorCode.SshException e) {
            throw sshError(e);
        } catch (SFTPException e) {
            throw sftpError(e);
        } catch (IOException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SFTP_ERROR", "上传失败: " + e.getMessage());
        }
    }

    /** 同目录内重命名 */
    public void rename(AppUserDetails user, Long hostId, String path, String newName) {
        String abs = normalize(path);
        String name = requireFileName(newName);
        mutate(user, hostId, abs, "SFTP_RENAME", (host, sftp) -> {
            String dest = parentOf(abs).equals("/") ? "/" + name : parentOf(abs) + "/" + name;
            sftp.rename(abs, dest);
            return "重命名 " + abs + " → " + name;
        });
    }

    /** 删除：文件 rm / 空目录 rmdir */
    public void delete(AppUserDetails user, Long hostId, String path) {
        String abs = normalize(path);
        mutate(user, hostId, abs, "SFTP_DELETE", (host, sftp) -> {
            FileAttributes attrs;
            try {
                attrs = sftp.stat(abs);
            } catch (SFTPException e) {
                throw notFound(abs, e);
            }
            if (attrs.getType() == FileMode.Type.DIRECTORY) {
                sftp.rmdir(abs);
            } else {
                sftp.rm(abs);
            }
            return "删除 " + abs;
        });
    }

    /** 修改权限（八进制） */
    public void chmod(AppUserDetails user, Long hostId, String path, String mode) {
        String abs = normalize(path);
        int octal = parseOctalMode(mode);
        mutate(user, hostId, abs, "SFTP_CHMOD", (host, sftp) -> {
            sftp.chmod(abs, octal);
            return "修改权限 " + abs + " → " + mode;
        });
    }

    // ---------- 内部 ----------

    private interface SftpOp {
        String apply(HostEntity host, SFTPClient sftp) throws IOException;
    }

    private void mutate(AppUserDetails user, Long hostId, String abs, String action, SftpOp op) {
        HostEntity host = hostService.getVisibleHost(hostId, user);
        try (SftpChannel ch = open(host)) {
            String detail = op.apply(host, ch.sftp());
            auditService.log(user, action, "主机 " + host.getName() + " " + detail);
        } catch (SshErrorCode.SshException e) {
            throw sshError(e);
        } catch (SFTPException e) {
            throw sftpError(e);
        } catch (IOException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SFTP_ERROR", "SFTP 操作失败: " + e.getMessage());
        } catch (IllegalArgumentException | ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("SFTP {} 失败: {}", action, e.toString());
            throw new ApiException(HttpStatus.BAD_REQUEST, "SFTP_ERROR", "SFTP 操作失败: " + e.getMessage());
        }
    }

    private SftpChannel open(HostEntity host) {
        return ssh.openSftp(host, hostService.loadCredential(host),
                (hostId, f) -> hostService.persistFingerprint(hostId, f));
    }

    private static Entry toEntry(RemoteResourceInfo info) {
        FileAttributes a = info.getAttributes();
        boolean isDir = info.isDirectory();
        return new Entry(nameOf(info.getPath()), isDir, a.getSize(),
                a.getMtime() * 1000L, octalMode(a));
    }

    private static String nameOf(String absPath) {
        int i = absPath.lastIndexOf('/');
        return i < 0 ? absPath : absPath.substring(i + 1);
    }

    private static String parentOf(String absPath) {
        int i = absPath.lastIndexOf('/');
        return i <= 0 ? "/" : absPath.substring(0, i);
    }

    private static ApiException notFound(String path, SFTPException e) {
        if (e.getStatusCode() == Response.StatusCode.NO_SUCH_FILE) {
            return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "路径不存在: " + path);
        }
        return sftpError(e);
    }

    private static ApiException sftpError(SFTPException e) {
        return new ApiException(HttpStatus.BAD_REQUEST, "SFTP_ERROR", "SFTP 错误: " + e.getMessage());
    }

    private static ApiException sshError(SshErrorCode.SshException e) {
        return new ApiException(HttpStatus.BAD_REQUEST, e.getCode().name(),
                e.getMessage() == null ? e.getCode().name() : e.getMessage());
    }

    private static void closeQuietly(SftpChannel ch) {
        if (ch == null) return;
        try { ch.close(); } catch (Exception ignore) {}
    }
}
