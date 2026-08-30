package org.webshell.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.webshell.crypto.CredentialCipher;
import org.webshell.crypto.CredentialRecord;
import org.webshell.domain.HostAclEntity;
import org.webshell.domain.HostEntity;
import org.webshell.repo.HostAclRepo;
import org.webshell.repo.HostRepo;
import org.webshell.security.AppUserDetails;
import org.webshell.ssh.SshConnectionService;

import java.util.List;
import java.util.Objects;

@Service
public class HostService {

    private final HostRepo hostRepo;
    private final HostAclRepo aclRepo;
    private final CredentialCipher cipher;
    private final SshConnectionService sshService;

    public HostService(HostRepo hostRepo, HostAclRepo aclRepo, CredentialCipher cipher,
                       SshConnectionService sshService) {
        this.hostRepo = hostRepo;
        this.aclRepo = aclRepo;
        this.cipher = cipher;
        this.sshService = sshService;
    }

    /** ADMIN 全部可见；USER 仅本人拥有或被授权（F2.4） */
    public List<HostEntity> listVisible(AppUserDetails user) {
        if (user.isAdmin()) return hostRepo.findAll();
        List<Long> granted = aclRepo.findByUserId(user.getId()).stream().map(HostAclEntity::getHostId).toList();
        return hostRepo.findAll().stream()
                .filter(h -> Objects.equals(h.getOwnerId(), user.getId()) || granted.contains(h.getId()))
                .toList();
    }

    public HostEntity getVisibleHost(Long id, AppUserDetails user) {
        HostEntity host = hostRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("主机不存在: " + id));
        if (!user.isAdmin() && !Objects.equals(host.getOwnerId(), user.getId())
                && aclRepo.findByUserId(user.getId()).stream().noneMatch(a -> a.getHostId().equals(id))) {
            throw new SecurityException("无权访问该主机");
        }
        return host;
    }

    public List<Long> aclUserIds(Long hostId) {
        return aclRepo.findByHostId(hostId).stream().map(HostAclEntity::getUserId).toList();
    }

    @Transactional
    public HostEntity create(AppUserDetails user, String name, String hostname, int port, String sshUsername,
                             HostEntity.AuthType authType, String secret, String passphrase,
                             boolean allowRecording, String groupName, String remark, List<Long> aclUserIds) {
        HostEntity host = new HostEntity();
        apply(host, name, hostname, port, sshUsername, authType, allowRecording, groupName, remark);
        host.setOwnerId(user.getId());
        saveSecret(host, secret, passphrase); // NOT NULL 列：首次保存前必须写入密文
        host = hostRepo.save(host);
        replaceAcl(host.getId(), aclUserIds);
        return host;
    }

    @Transactional
    public HostEntity update(AppUserDetails user, Long id, String name, String hostname, int port, String sshUsername,
                             HostEntity.AuthType authType, String secret /* 可空=不修改 */, String passphrase,
                             boolean allowRecording, String groupName, String remark, List<Long> aclUserIds) {
        HostEntity host = getVisibleHost(id, user);
        apply(host, name, hostname, port, sshUsername, authType, allowRecording, groupName, remark);
        if (secret != null && !secret.isBlank()) {
            saveSecret(host, secret, passphrase);
        }
        host = hostRepo.save(host);
        if (user.isAdmin()) replaceAcl(host.getId(), aclUserIds);
        return host;
    }

    private void apply(HostEntity host, String name, String hostname, int port, String sshUsername,
                       HostEntity.AuthType authType, boolean allowRecording, String groupName, String remark) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("名称不能为空");
        if (hostname == null || hostname.isBlank()) throw new IllegalArgumentException("主机地址不能为空");
        if (sshUsername == null || sshUsername.isBlank()) throw new IllegalArgumentException("SSH 用户名不能为空");
        if (port <= 0 || port > 65535) throw new IllegalArgumentException("端口非法");
        host.setName(name.trim());
        host.setHostname(hostname.trim());
        host.setPort(port);
        host.setSshUsername(sshUsername.trim());
        host.setAuthType(authType == null ? HostEntity.AuthType.PASSWORD : authType);
        host.setAllowRecording(allowRecording);
        host.setGroupName(groupName == null ? "" : groupName.trim());
        host.setRemark(remark == null ? "" : remark.trim());
    }

    private void saveSecret(HostEntity host, String secret, String passphrase) {
        if (secret == null || secret.isBlank()) throw new IllegalArgumentException("凭据不能为空");
        CredentialRecord record = new CredentialRecord(host.getAuthType(), secret,
                passphrase == null ? "" : passphrase);
        CredentialCipher.Sealed sealed = cipher.seal(record);
        host.setSecretCipher(java.util.Base64.getEncoder().encodeToString(sealed.cipher()));
        host.setSecretNonce(java.util.Base64.getEncoder().encodeToString(sealed.nonce()));
        hostRepo.save(host);
    }

    private void replaceAcl(Long hostId, List<Long> userIds) {
        if (userIds == null) return;
        aclRepo.deleteByHostId(hostId);
        for (Long uid : new java.util.LinkedHashSet<>(userIds)) {
            HostAclEntity a = new HostAclEntity();
            a.setHostId(hostId);
            a.setUserId(uid);
            aclRepo.save(a);
        }
    }

    @Transactional
    public void delete(AppUserDetails user, Long id) {
        HostEntity host = getVisibleHost(id, user);
        aclRepo.deleteByHostId(id);
        hostRepo.delete(host);
    }

    public CredentialRecord loadCredential(HostEntity host) {
        return cipher.unseal(
                java.util.Base64.getDecoder().decode(host.getSecretCipher()),
                java.util.Base64.getDecoder().decode(host.getSecretNonce()));
    }

    /** TOFU 首次指纹回写（F2.3） */
    @Transactional
    public void persistFingerprint(Long hostId, String fingerprint) {
        hostRepo.findById(hostId).ifPresent(h -> {
            if (h.getHostKeyFingerprint() == null) {
                h.setHostKeyFingerprint(fingerprint);
                hostRepo.save(h);
            }
        });
    }

    public record TestResult(boolean ok, String fingerprint, String error) {}

    public TestResult test(AppUserDetails user, Long id) {
        HostEntity host = getVisibleHost(id, user);
        try {
            String fp = sshService.testConnection(host, loadCredential(host),
                    (hostId, f) -> persistFingerprint(hostId, f));
            return new TestResult(true, fp, null);
        } catch (Exception e) {
            return new TestResult(false, null, e.getMessage());
        }
    }
}
