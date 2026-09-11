package org.webshell.service;

import org.apache.sshd.server.SshServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;
import org.webshell.crypto.CredentialCipher;
import org.webshell.crypto.CredentialRecord;
import org.webshell.domain.HostEntity;
import org.webshell.domain.UserEntity;
import org.webshell.MiniSshd;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.AddressGuard;
import org.webshell.ssh.SshConnectionPool;
import org.webshell.ssh.SshConnectionService;
import org.webshell.web.ApiException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SFTP 文件管理（F7）：路径守卫纯单测 + 真实 SFTP 链路（MiniSshd 内嵌 SFTP 子系统，
 * home=临时目录）。chmod 的权限位断言在 Windows 上放宽（NTFS 不保真 POSIX 位）。
 */
class SftpServiceTest {

    private static SshServer sshd;
    private static Path home;
    private static SftpService service;
    private static HostService hostService;
    private static final AuditService audit = mock(AuditService.class);
    private static HostEntity host;
    private static CredentialRecord cred;

    private static final AppUserDetails USER = user(1L, "alice", UserEntity.Role.USER);
    private static final AppUserDetails OTHER = user(2L, "bob", UserEntity.Role.USER);

    // ---------- 路径守卫（纯函数） ----------

    @Test
    void normalizeAcceptsAndCanonicalizes() {
        assertEquals("/", SftpService.normalize("/"));
        assertEquals("/a/b", SftpService.normalize("/a/b"));
        assertEquals("/a/b", SftpService.normalize("/a//b/"));
        assertEquals("/a/b", SftpService.normalize("/a/./b"));
        assertEquals("/a b", SftpService.normalize("/a b"));
    }

    @Test
    void normalizeRejectsTraversalAndRelative() {
        assertThrows(IllegalArgumentException.class, () -> SftpService.normalize("/a/../b"));
        assertThrows(IllegalArgumentException.class, () -> SftpService.normalize(".."));
        assertThrows(IllegalArgumentException.class, () -> SftpService.normalize("a/b"));
        assertThrows(IllegalArgumentException.class, () -> SftpService.normalize(""));
        assertThrows(IllegalArgumentException.class, () -> SftpService.normalize(null));
    }

    @Test
    void fileNameValidation() {
        assertEquals("a.txt", SftpService.requireFileName(" a.txt "));
        assertThrows(IllegalArgumentException.class, () -> SftpService.requireFileName("a/b"));
        assertThrows(IllegalArgumentException.class, () -> SftpService.requireFileName(".."));
        assertThrows(IllegalArgumentException.class, () -> SftpService.requireFileName(" "));
        assertThrows(IllegalArgumentException.class, () -> SftpService.requireFileName(null));
    }

    @Test
    void octalModeParsing() {
        assertEquals(Integer.parseInt("644", 8), SftpService.parseOctalMode("644"));
        assertEquals(Integer.parseInt("4755", 8), SftpService.parseOctalMode("4755"));
        assertThrows(IllegalArgumentException.class, () -> SftpService.parseOctalMode("888"));
        assertThrows(IllegalArgumentException.class, () -> SftpService.parseOctalMode("64"));
        assertThrows(IllegalArgumentException.class, () -> SftpService.parseOctalMode("rwx"));
    }

    // ---------- 真实 SFTP 链路 ----------

    @Test
    void listHomeSeesSeededFilesWithDirsFirst() throws Exception {
        SftpService.ListResult r = service.list(USER, 1L, null);
        assertEquals("/", r.path(), "VirtualFileSystemFactory 应把 home 映射为 /");
        assertFalse(r.truncated());
        var names = r.entries().stream().map(SftpService.Entry::name).collect(Collectors.toSet());
        assertTrue(names.contains("hello.txt"), "应看到预置文件 hello.txt");
        assertTrue(names.contains("logs"), "应看到预置目录 logs");
        assertTrue(r.entries().get(0).isDir(), "目录应排在最前");
        var logs = r.entries().stream().filter(e -> e.name().equals("logs")).findFirst().orElseThrow();
        assertTrue(logs.mode().matches("[0-7]{3}"), "mode 应为三位八进制串: " + logs.mode());
    }

    @Test
    void uploadDownloadRoundTrip() throws Exception {
        byte[] payload = "webshell-sftp-测试内容-0123456789".getBytes(StandardCharsets.UTF_8);
        long bytes = service.upload(USER, 1L, "/", "上传测试.txt",
                new ByteArrayInputStream(payload));
        assertEquals(payload.length, bytes);
        // 真实落盘校验（服务端视角）
        assertArrayEquals(payload, Files.readAllBytes(home.resolve("上传测试.txt")));

        SftpService.DownloadHandle h = service.download(USER, 1L, "/上传测试.txt");
        try (var out = new ByteArrayOutputStream()) {
            h.in().transferTo(out);
            assertArrayEquals(payload, out.toByteArray());
        } finally {
            h.close();
        }
        verify(audit).log(any(), org.mockito.ArgumentMatchers.eq("SFTP_UPLOAD"), org.mockito.ArgumentMatchers.contains("上传测试.txt"));
        verify(audit).log(any(), org.mockito.ArgumentMatchers.eq("SFTP_DOWNLOAD"), org.mockito.ArgumentMatchers.contains("上传测试.txt"));
    }

    @Test
    void renameChmodDelete() throws Exception {
        // 自备文件与目录，不依赖其他用例的种子状态（用例间无顺序依赖）
        service.upload(USER, 1L, "/", "rename-me.txt",
                new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8)));
        service.rename(USER, 1L, "/rename-me.txt", "hi.txt");
        assertTrue(Files.exists(home.resolve("hi.txt")), "重命名应真实生效");
        assertFalse(Files.exists(home.resolve("rename-me.txt")));

        service.chmod(USER, 1L, "/hi.txt", "600"); // Windows 上不抛错即可
        service.delete(USER, 1L, "/hi.txt");
        assertFalse(Files.exists(home.resolve("hi.txt")));

        Files.createDirectories(home.resolve("logs2"));
        service.delete(USER, 1L, "/logs2"); // 空目录 rmdir
        assertFalse(Files.exists(home.resolve("logs2")));
    }

    @Test
    void missingPathMapsToNotFound() {
        ApiException e = assertThrows(ApiException.class,
                () -> service.list(USER, 1L, "/no-such-dir"));
        assertEquals("NOT_FOUND", e.getCode());
    }

    @Test
    void uploadOverLimitAbortsAndCleansUp() throws Exception {
        // uploadLimitMb=0：任意字节都超限，应清理半截文件
        AppProperties zero = new AppProperties();
        zero.getTargetGuard().setAllowLoopback(true);
        zero.getSftp().setUploadLimitMb(0);
        SftpService strict = newService(zero, hostService);
        ApiException e = assertThrows(ApiException.class, () -> strict.upload(USER, 1L, "/",
                "too-big.bin", new ByteArrayInputStream(new byte[64])));
        assertEquals("TOO_LARGE", e.getCode());
        assertFalse(Files.exists(home.resolve("too-big.bin")), "超限上传应清理半截文件");
    }

    @Test
    void invisibleHostRejectedBeforeConnecting() {
        when(hostService.getVisibleHost(1L, OTHER)).thenThrow(new SecurityException("无权访问该主机"));
        assertThrows(SecurityException.class, () -> service.list(OTHER, 1L, "/"));
    }

    @Test
    void traversalPathRejectedBeforeConnecting() {
        // 守卫在任何 SSH 发起前拒绝（这里 host 不可达也无妨——不会走到连接）
        assertThrows(IllegalArgumentException.class, () -> service.list(USER, 1L, "/a/../b"));
        assertThrows(IllegalArgumentException.class, () -> service.rename(USER, 1L, "/a", "../x"));
    }

    // ---------- 环境 ----------

    @BeforeAll
    static void startServer() throws Exception {
        home = Files.createTempDirectory("webshell-sftp-home");
        Files.writeString(home.resolve("hello.txt"), "hello", StandardCharsets.UTF_8);
        Files.createDirectories(home.resolve("logs"));
        Files.writeString(home.resolve("logs").resolve("app.log"), "line1", StandardCharsets.UTF_8);

        sshd = MiniSshd.create(0, home);
        sshd.start();

        AppProperties props = new AppProperties();
        props.setDataDir(Files.createTempDirectory("webshell-data").toString());
        props.getTargetGuard().setAllowLoopback(true);

        CredentialCipher cipher = new CredentialCipher(props);
        CredentialCipher.Sealed sealed = cipher.seal(
                new CredentialRecord(HostEntity.AuthType.PASSWORD, "pw", ""));

        host = new HostEntity();
        host.setId(1L);
        host.setName("test-host");
        host.setHostname("127.0.0.1");
        host.setPort(sshd.getPort());
        host.setSshUsername("test");
        host.setAuthType(HostEntity.AuthType.PASSWORD);
        host.setSecretCipher(java.util.Base64.getEncoder().encodeToString(sealed.cipher()));
        host.setSecretNonce(java.util.Base64.getEncoder().encodeToString(sealed.nonce()));
        cred = new CredentialRecord(HostEntity.AuthType.PASSWORD, "pw", "");

        hostService = mock(HostService.class);
        when(hostService.getVisibleHost(1L, USER)).thenReturn(host);
        when(hostService.loadCredential(host)).thenReturn(cred);

        service = newService(props, hostService);
    }

    private static SftpService newService(AppProperties props, HostService hs) {
        SshConnectionService ssh = new SshConnectionService(props, new AddressGuard(props),
                new SshConnectionPool(props));
        return new SftpService(hs, ssh, audit, props);
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (sshd != null) sshd.stop(true);
    }

    private static AppUserDetails user(long id, String name, UserEntity.Role role) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(name);
        u.setPasswordHash("x");
        u.setRole(role);
        u.setEnabled(true);
        return new AppUserDetails(u);
    }
}
