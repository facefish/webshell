package org.webshell.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.webshell.config.AppProperties;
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
    private final AppProperties props;

    public CommandService(CommandRepo repo, AuditService audit, AppProperties props) {
        this.repo = repo;
        this.audit = audit;
        this.props = props;
    }

    public List<CommandEntity> listFor(AppUserDetails user) {
        return listFor(user, null, null);
    }

    /** v0.6.3：q（name/content/tags 包含，忽略大小写）+ tag（tags 逗号列表精确包含）过滤。
     *  命令库为"个人 + 共享"的小集合，两条查询合并后在内存过滤即可。 */
    public List<CommandEntity> listFor(AppUserDetails user, String q, String tag) {
        // 共享命令 + 个人命令，同一命令只出现一次
        Map<Long, CommandEntity> out = new java.util.LinkedHashMap<>();
        for (CommandEntity c : repo.findBySharedTrueOrderByNameAsc()) out.put(c.getId(), c);
        for (CommandEntity c : repo.findByOwnerIdOrderByNameAsc(user.getId())) {
            if (!c.isShared()) out.put(c.getId(), c);
        }
        String needle = q == null ? null : q.trim().toLowerCase();
        String wantTag = tag == null ? null : tag.trim();
        return out.values().stream()
                .filter(c -> needle == null || needle.isEmpty()
                        || (c.getName() + "\n" + c.getContent() + "\n" + nullToEmpty(c.getTags()))
                                .toLowerCase().contains(needle))
                .filter(c -> wantTag == null || wantTag.isEmpty()
                        || splitTags(c.getTags()).contains(wantTag))
                .toList();
    }

    private static String nullToEmpty(String s) { return s == null ? "" : s; }

    private static java.util.Set<String> splitTags(String tags) {
        return java.util.Arrays.stream(nullToEmpty(tags).split("[,，]"))
                .map(String::trim).filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toSet());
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
        validate(name, content, tags, remark);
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
        validate(name, content, tags, remark);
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

    /** 终端快捷面板/批量执行引用命令时调用（F5.4）。
     *  v0.6.3：先按 getUsable 鉴权（此前任意登录用户可对他人私有命令刷计数），
     *  自增改为单条 UPDATE 原子执行。 */
    @Transactional
    public void recordUse(Long id, AppUserDetails user) {
        getUsable(id, user);
        repo.incrementUse(id, Instant.now());
    }

    /** v0.6.8：字段长度上限——name/tags/remark 与列宽一致（超宽触发 DB 异常 500），
     *  content 为无界 LONGVARCHAR 且 listFor 每次 GET 全量回读，必须挡在写入前。 */
    private void validate(String name, String content, String tags, String remark) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("命令名称不能为空");
        if (name.trim().length() > 128) throw new IllegalArgumentException("命令名称不能超过 128 字符");
        if (content == null || content.isBlank()) throw new IllegalArgumentException("命令内容不能为空");
        int max = props.getCommands().getMaxContentChars();
        if (max > 0 && content.length() > max) {
            throw new IllegalArgumentException("命令内容超过上限 " + max + " 字符，请精简或拆分");
        }
        if (tags != null && tags.trim().length() > 255) throw new IllegalArgumentException("标签不能超过 255 字符");
        if (remark != null && remark.trim().length() > 512) throw new IllegalArgumentException("备注不能超过 512 字符");
    }

    private String preview(String content) {
        String oneLine = content.replaceAll("\\s+", " ");
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "..." : oneLine;
    }
}
