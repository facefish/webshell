package org.webshell.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.webshell.domain.CommandEntity;
import org.webshell.repo.CommandRepo;
import org.webshell.security.AppUserDetails;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 命令库（F5）：个人命令仅本人可见，共享命令 ADMIN 维护、全员可用。 */
@Service
public class CommandService {

    private final CommandRepo repo;
    private final AuditService audit;

    public CommandService(CommandRepo repo, AuditService audit) {
        this.repo = repo;
        this.audit = audit;
    }

    public List<CommandEntity> listFor(AppUserDetails user) {
        // 共享命令 + 个人命令，同一命令只出现一次
        Map<Long, CommandEntity> out = new java.util.LinkedHashMap<>();
        for (CommandEntity c : repo.findBySharedTrueOrderByNameAsc()) out.put(c.getId(), c);
        for (CommandEntity c : repo.findByOwnerIdOrderByNameAsc(user.getId())) {
            if (!c.isShared()) out.put(c.getId(), c);
        }
        return List.copyOf(out.values());
    }

    public CommandEntity get(Long id) {
        return repo.findById(id).orElseThrow(() -> new IllegalArgumentException("命令不存在: " + id));
    }

    public CommandEntity getUsable(Long id, AppUserDetails user) {
        CommandEntity c = get(id);
        if (!c.isShared() && !c.getOwnerId().equals(user.getId()) && !user.isAdmin()) {
            throw new SecurityException("无权使用该命令");
        }
        return c;
    }

    @Transactional
    public CommandEntity create(AppUserDetails user, String name, String content, String tags,
                                String remark, boolean shared) {
        if (shared && !user.isAdmin()) throw new SecurityException("仅管理员可创建共享命令");
        validate(name, content);
        CommandEntity c = new CommandEntity();
        c.setName(name.trim());
        c.setContent(content);
        c.setTags(tags == null ? "" : tags.trim());
        c.setRemark(remark == null ? "" : remark.trim());
        c.setShared(shared);
        c.setOwnerId(user.getId());
        c = repo.save(c);
        if (shared) audit.log(user, "COMMAND_SHARED_CREATE", name + ": " + preview(content));
        return c;
    }

    @Transactional
    public CommandEntity update(AppUserDetails user, Long id, String name, String content, String tags,
                                String remark, Boolean shared) {
        CommandEntity c = get(id);
        boolean owner = c.getOwnerId().equals(user.getId());
        if (!owner && !user.isAdmin()) throw new SecurityException("无权修改该命令");
        boolean sharedChange = shared != null && shared != c.isShared();
        if ((sharedChange || (Boolean.TRUE.equals(shared) && !owner)) && !user.isAdmin()) {
            throw new SecurityException("仅管理员可变更共享状态");
        }
        validate(name, content);
        c.setName(name.trim());
        c.setContent(content);
        c.setTags(tags == null ? "" : tags.trim());
        c.setRemark(remark == null ? "" : remark.trim());
        if (shared != null) c.setShared(shared);
        c.setUpdatedAt(Instant.now());
        c = repo.save(c);
        if (c.isShared()) audit.log(user, "COMMAND_SHARED_UPDATE", name + ": " + preview(content));
        return c;
    }

    @Transactional
    public void delete(AppUserDetails user, Long id) {
        CommandEntity c = get(id);
        if (!c.getOwnerId().equals(user.getId()) && !user.isAdmin()) {
            throw new SecurityException("无权删除该命令");
        }
        repo.delete(c);
        if (c.isShared()) audit.log(user, "COMMAND_SHARED_DELETE", c.getName());
    }

    /** 终端快捷面板/批量执行引用命令时调用（F5.4） */
    @Transactional
    public void recordUse(Long id) {
        repo.findById(id).ifPresent(c -> {
            c.setUseCount(c.getUseCount() + 1);
            c.setLastUsedAt(Instant.now());
            repo.save(c);
        });
    }

    private void validate(String name, String content) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("命令名称不能为空");
        if (content == null || content.isBlank()) throw new IllegalArgumentException("命令内容不能为空");
    }

    private String preview(String content) {
        String oneLine = content.replaceAll("\\s+", " ");
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "..." : oneLine;
    }
}
