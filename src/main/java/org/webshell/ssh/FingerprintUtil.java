package org.webshell.ssh;

import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.Base64;

public final class FingerprintUtil {

    private FingerprintUtil() {}

    /** OpenSSH 风格指纹：SHA256:base64(sha256(pubkey encoded))，无填充 */
    public static String sha256(PublicKey key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getEncoded());
            return "SHA256:" + Base64.getEncoder().encodeToString(digest).replaceFirst("=+$", "");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
