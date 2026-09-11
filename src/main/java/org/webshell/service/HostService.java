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
import java.util.Set;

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

    /**
     * 可见范围口径（F2.4：ADMIN 全部；USER 自有 + ACL 授权）：下列三个方法共用同一分流
     * （ADMIN 直取 / 非ADMIN ownerId = ? OR id IN (授权集)，空授权集走单条件查询避免空 IN
     * 的方言差异）。v0.6.3 起 ADMIN 的整表 findAll() 路径已按列裁剪，凭据 LOB 永不进堆。
     */
    private List<Long> grantedHostIds(AppUserDetails user) {
        return aclRepo.findByUserId(user.getId()).stream()
                .map(HostAclEntity::getHostId).toList();
    }

    /**
     * v0.6.6：分组健康聚合（分组×巡检状态一行，SQL group by）——仪表盘 hostStats
     * 只需要 groupName/lastCheckStatus，不再加载完整实体（含凭据 LOB）再内存计数；
     * 仪表盘是默认页且 60s 自动刷新，每个打开的标签页都会周期性查询。
     */
    public List<org.webshell.domain.GroupHealthRow> hostGroupHealth(AppUserDetails user) {
        if (user.isAdmin()) return hostRepo.groupHealthAll();
        List<Long> granted = grantedHostIds(user);
        return granted.isEmpty()
                ? hostRepo.groupHealthByOwnerId(user.getId())
                : hostRepo.groupHealthByOwnerIdOrIdIn(user.getId(), granted);
    }

    /**
     * v0.6.7：主机列表投影行（GET /api/hosts）——响应只需要列表列 + hasCredential 布尔，
     * 不加载 secret_cipher/secret_nonce LOB（ADMIN 是整表）。可见范围分流与 hostGroupHealth
     * 逐字一致（ADMIN 全部 / USER 自有 + ACL）。
     */
    public List<org.webshell.domain.HostListRow> hostListRows(AppUserDetails user) {
        if (user.isAdmin()) return hostRepo.listRowsAll();
        List<Long> granted = grantedHostIds(user);
        return granted.isEmpty()
                ? hostRepo.listRowsByOwnerId(user.getId())
                : hostRepo.listRowsByOwnerIdOrIdIn(user.getId(), granted);
    }

    public HostEntity getVisibleHost(Long id, AppUserDetails user) {
        HostEntity host = hostRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("主机不存在: " + id));
        if (!user.isAdmin() && !Objects.equals(host.getOwnerId(), user.getId())
                && !aclRepo.existsByUserIdAndHostId(user.getId(), id)) {
            throw new SecurityException("无权访问该主机");
        }
        return host;
    }

    /** 批量鉴权（v0.6.5，批量任务创建等一次校验多台的路径）：一次 findAllById +
     *  非 ADMIN 再一次 ACL 取回后内存比对，固定 2 条 SQL——原先逐台调 getVisibleHost，
     *  100 台主机最多 200 条查询。任一 id 不存在或未授权即抛异常（消息含 id，供整单
     *  拒绝的审计文案使用）；返回顺序与入参去重后一致。 */
    public List<HostEntity> getVisibleHosts(java.util.Collection<Long> ids, AppUserDetails user) {
        List<Long> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        java.util.Map<Long, HostEntity> found = new java.util.HashMap<>();
        for (HostEntity h : hostRepo.findAllById(distinct)) found.put(h.getId(), h);
        Set<Long> granted = null;
        if (!user.isAdmin()) {
            granted = aclRepo.findByUserId(user.getId()).stream()
                    .map(HostAclEntity::getHostId).collect(java.util.stream.Collectors.toSet());
        }
        for (Long id : distinct) {
            HostEntity h = found.get(id);
            if (h == null) throw new IllegalArgumentException("主机不存在: " + id);
            if (granted != null && !Objects.equals(h.getOwnerId(), user.getId()) && !granted.contains(id)) {
                throw new SecurityException("包含未授权主机 #" + id);
            }
        }
        return distinct.stream().map(found::get).toList();
    }

    /** 变更类操作（修改/删除）鉴权：仅 owner 或 ADMIN。ACL 只授予连接/批量/SFTP 等使用权限（v0.5.2） */
    private HostEntity getOwnedHost(Long id, AppUserDetails user) {
        HostEntity host = hostRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("主机不存在: " + id));
        if (!user.isAdmin() && !Objects.equals(host.getOwnerId(), user.getId())) {
            throw new SecurityException("仅主机所有者或管理员可修改/删除主机");
        }
        return host;
    }

    public List<Long> aclUserIds(Long hostId) {
        return aclRepo.findByHostId(hostId).stream().map(HostAclEntity::getUserId).toList();
    }

    /** v0.5.1：多台主机的 ACL 一次取回（hostId → 授权 userId 列表），修复列表页 N+1 */
    public java.util.Map<Long, List<Long>> aclUserIdsByHost(java.util.Collection<Long> hostIds) {
        if (hostIds == null || hostIds.isEmpty()) return java.util.Map.of();
        return aclRepo.findByHostIdIn(hostIds).stream().collect(java.util.stream.Collectors.groupingBy(
                HostAclEntity::getHostId,
                java.util.stream.Collectors.mapping(HostAclEntity::getUserId,
                        java.util.stream.Collectors.toList())));
    }

    @Transactional
    public HostEntity create(AppUserDetails user, String name, String hostname, int port, String sshUsername,
                             HostEntity.AuthType authType, String secret, String passphrase,
                             boolean allowRecording, String groupName, String remark, List<Long> aclUserIds) {
        HostEntity host = new HostEntity();
        apply(host, name, hostname, port, sshUsername, authType, allowRecording, groupName, remark);
        host.setOwnerId(user.getId());
        if (secret == null || secret.isBlank()) {
            // F10.2 导入创建的主机不带凭据：空占位满足 NOT NULL，列表标"未设凭据"，连接前统一拦截
            host.setSecretCipher("");
            host.setSecretNonce("");
        } else {
            saveSecret(host, secret, passphrase);
        }
        host = hostRepo.save(host);
        replaceAcl(host.getId(), aclUserIds);
        return host;
    }

    @Transactional
    public HostEntity update(AppUserDetails user, Long id, String name, String hostname, int port, String sshUsername,
                             HostEntity.AuthType authType, String secret /* 可空=不修改 */, String passphrase,
                             boolean allowRecording, String groupName, String remark, List<Long> aclUserIds) {
        HostEntity host = getOwnedHost(id, user);
        apply(host, name, hostname, port, sshUsername, authType, allowRecording, groupName, remark);
        if (secret != null && !secret.isBlank()) {
            saveSecret(host, secret, passphrase);
        }
        host = hostRepo.save(host);
        // 地址/账号/凭据可能已变：失效该主机的池化连接，后续操作按新配置新建（v0.4）。
        // v0.6.8：移到事务提交后——原先提交前失效，invalidate 与 commit 的窗口内并发
        // borrow 会按旧 DB 行建连并入池，提交后最长 max-idle-sec 内仍被复用旧配置
        invalidatePooledAfterCommit(id);
        if (user.isAdmin()) replaceAcl(host.getId(), aclUserIds);
        return host;
    }

    /** v0.6.8：有活动事务时延迟到 afterCommit 再失效池化连接；无事务（测试直调）同步执行 */
    private void invalidatePooledAfterCommit(Long hostId) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { sshService.invalidateHost(hostId); }
                    });
        } else {
            sshService.invalidateHost(hostId);
        }
    }

    private void apply(HostEntity host, String name, String hostname, int port, String sshUsername,
                       HostEntity.AuthType authType, boolean allowRecording, String groupName, String remark) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("名称不能为空");
        if (hostname == null || hostname.isBlank()) throw new IllegalArgumentException("主机地址不能为空");
        if (sshUsername == null || sshUsername.isBlank()) throw new IllegalArgumentException("SSH 用户名不能为空");
        if (port <= 0 || port > 65535) throw new IllegalArgumentException("端口非法");
        // v0.6.11：字段长度上限（与实体列宽/CSV 导入路径 HostCsv.parseRow 一致）——
        // 此前超长输入穿透到 DB 抛 DataIntegrityViolationException 落入兜底 handler 返回 500
        if (name.length() > 128) throw new IllegalArgumentException("名称过长（≤128）");
        if (hostname.length() > 255) throw new IllegalArgumentException("主机地址过长（≤255）");
        if (sshUsername.length() > 64) throw new IllegalArgumentException("SSH 用户名过长（≤64）");
        if (groupName != null && groupName.length() > 64) throw new IllegalArgumentException("分组过长（≤64）");
        if (remark != null && remark.length() > 512) throw new IllegalArgumentException("备注过长（≤512）");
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
        // v0.6.11：凭据长度上限——超长输入在 AES seal（内存/CPU 放大）之前拦截；
        // 65536 对 PEM 私钥余量充足，口令与实体列宽一致
        if (secret.length() > 65536) throw new IllegalArgumentException("凭据过长（≤65536 字符）");
        if (passphrase != null && passphrase.length() > 128) throw new IllegalArgumentException("密钥口令过长（≤128）");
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
        List<HostAclEntity> rows = new java.util.ArrayList<>(userIds.size());
        for (Long uid : new java.util.LinkedHashSet<>(userIds)) {
            HostAclEntity a = new HostAclEntity();
            a.setHostId(hostId);
            a.setUserId(uid);
            rows.add(a);
        }
        aclRepo.saveAll(rows); // v0.6.5：批量落库，替代逐条 save
    }

    @Transactional
    public void delete(AppUserDetails user, Long id) {
        HostEntity host = getOwnedHost(id, user);
        // 先失效池化连接再删记录，避免残留已删除主机的活动连接（v0.4）；
        // v0.6.8：与 update 一致延迟到 afterCommit，消除提交前窗口内旧配置连接回池
        invalidatePooledAfterCommit(id);
        aclRepo.deleteByHostId(id);
        hostRepo.delete(host);
    }

    public CredentialRecord loadCredential(HostEntity host) {
        // 导入创建的主机可能尚未补填凭据（F10.2）：所有连接类操作在此统一拦截
        if (host.getSecretCipher() == null || host.getSecretCipher().isBlank()) {
            throw new IllegalArgumentException("主机「" + host.getName() + "」尚未设置 SSH 凭据，请先在主机编辑中补填");
        }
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

    /** 回填最近一次连通性巡检结果（F10.3）。
     *  v0.6.6：单语句 UPDATE 只写 last_check 两列——原先 findById+save 全列回写，
     *  既多一次查询也可能把并发修改的其他字段一并写回。 */
    @Transactional
    public void recordCheck(Long hostId, boolean up) {
        hostRepo.updateCheckStatus(hostId, java.time.Instant.now(), up ? "UP" : "DOWN");
    }

    public record TestResult(boolean ok, String fingerprint, String error) {}

    public TestResult test(AppUserDetails user, Long id) {
        return test(getVisibleHost(id, user));
    }

    /** v0.6.6：已鉴权版本（批量巡检等调用方已过 getVisibleHost）——原先 checkOne 内
     *  test(user,id) 会再做一次 getVisibleHost + findById，每台主机 3 次查询。 */
    public TestResult test(HostEntity host) {
        try {
            String fp = sshService.testConnection(host, loadCredential(host),
                    (hostId, f) -> persistFingerprint(hostId, f));
            return new TestResult(true, fp, null);
        } catch (Exception e) {
            return new TestResult(false, null, e.getMessage());
        }
    }
}
