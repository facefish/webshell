package org.webshell.ssh;

import net.schmizz.sshj.userauth.keyprovider.FileKeyProvider;
import net.schmizz.sshj.userauth.keyprovider.KeyFormat;
import net.schmizz.sshj.userauth.keyprovider.KeyProvider;
import net.schmizz.sshj.userauth.keyprovider.KeyProviderUtil;
import net.schmizz.sshj.userauth.keyprovider.OpenSSHKeyFile;
import net.schmizz.sshj.userauth.keyprovider.PKCS8KeyFile;
import net.schmizz.sshj.userauth.keyprovider.PuTTYKeyFile;
import net.schmizz.sshj.userauth.password.PasswordUtils;

import java.io.IOException;
import java.io.StringReader;

/**
 * v0.5.2：私钥内存加载。SSHJ 0.38 的 SSHClient.loadKeys(String,…) 系列均按「文件路径」解释参数，
 * 无字符串入口；这里复刻其语义——按内容探测格式（KeyProviderUtil），取对应 Provider 用 Reader 初始化，
 * 私钥全程不落盘（原先每次 KEY 认证都写临时文件，崩溃时会残留明文私钥）。
 */
public final class SshKeyLoader {

    private SshKeyLoader() {}

    public static KeyProvider load(String pem, String passphrase) throws IOException {
        KeyFormat format;
        try (StringReader probe = new StringReader(pem)) {
            format = KeyProviderUtil.detectKeyFileFormat(probe, false);
        }
        // 与 DefaultConfig 默认注册的 FileKeyProvider 工厂一一对应
        FileKeyProvider provider = switch (format) {
            case OpenSSHv1 -> new com.hierynomus.sshj.userauth.keyprovider.OpenSSHKeyV1KeyFile();
            case OpenSSH -> new OpenSSHKeyFile();
            case PKCS8 -> new PKCS8KeyFile();
            case PuTTY -> new PuTTYKeyFile();
            case Unknown -> null;
        };
        if (provider == null) {
            throw new IOException("无法识别的私钥格式");
        }
        char[] pass = passphrase == null || passphrase.isEmpty() ? null : passphrase.toCharArray();
        provider.init(new StringReader(pem), PasswordUtils.createOneOff(pass));
        provider.getPublic(); // init 是惰性的：强制解析，让格式/passphrase 错误在本层抛出（映射 KEY_INVALID）
        return provider;
    }
}
