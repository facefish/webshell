package org.webshell.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.webshell.config.AppProperties;
import org.webshell.domain.CommandEntity;
import org.webshell.domain.UserEntity;
import org.webshell.repo.CommandRepo;
import org.webshell.security.AppUserDetails;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v0.6.3 命令库修复：recordUse 带鉴权 + 原子自增；listFor 的 q/tag 过滤。
 */
class CommandServiceTest {

    private final CommandRepo repo = mock(CommandRepo.class);
    private final AuditService audit = mock(AuditService.class);
    private final AppProperties props = new AppProperties();

    private final AppUserDetails admin = user(1L, "admin", UserEntity.Role.ADMIN);
    private final AppUserDetails alice = user(2L, "alice", UserEntity.Role.USER);
    private final AppUserDetails bob = user(3L, "bob", UserEntity.Role.USER);

    private CommandService service;

    @BeforeEach
    void setUp() {
        service = new CommandService(repo, audit, props);
        // 共享命令 2 条 + alice 私有命令 1 条
        when(repo.findBySharedTrueOrderByNameAsc()).thenReturn(List.of(
                cmd(1L, 1L, "磁盘检查", "df -h", "巡检,磁盘", true),
                cmd(2L, 1L, "进程列表", "ps aux", "诊断", true)));
        when(repo.findByOwnerIdOrderByNameAsc(2L)).thenReturn(List.of(
                cmd(3L, 2L, "重启nginx", "systemctl restart nginx", "运维,nginx", false)));
    }

    private static CommandEntity cmd(long id, long ownerId, String name, String content, String tags, boolean shared) {
        CommandEntity c = new CommandEntity();
        c.setId(id);
        c.setOwnerId(ownerId);
        c.setName(name);
        c.setContent(content);
        c.setTags(tags);
        c.setShared(shared);
        return c;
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

    // ---------- recordUse ----------

    @Test
    void recordUseRejectsOthersPrivateCommand() {
        // bob 用 alice 的私有命令：403 且不落计数
        when(repo.findById(9L)).thenReturn(Optional.of(cmd(9L, 2L, "私有", "ls", "", false)));
        SecurityException e = assertThrows(SecurityException.class, () -> service.recordUse(9L, bob));
        assertTrue(e.getMessage().contains("无权使用"), e.getMessage());
        verify(repo, never()).incrementUse(org.mockito.ArgumentMatchers.eq(9L), any());
    }

    @Test
    void recordUseAllowsSharedAndOwnCommand() {
        when(repo.findById(8L)).thenReturn(Optional.of(cmd(8L, 2L, "共享", "uptime", "", true)));
        assertDoesNotThrow(() -> service.recordUse(8L, bob));
        verify(repo).incrementUse(org.mockito.ArgumentMatchers.eq(8L), any());

        when(repo.findById(9L)).thenReturn(Optional.of(cmd(9L, 3L, "bob的", "ls", "", false)));
        assertDoesNotThrow(() -> service.recordUse(9L, bob));
        verify(repo).incrementUse(org.mockito.ArgumentMatchers.eq(9L), any());
    }

    @Test
    void recordUseMissingCommandRejected() {
        when(repo.findById(404L)).thenReturn(Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> service.recordUse(404L, bob));
        verify(repo, never()).incrementUse(org.mockito.ArgumentMatchers.eq(404L), any());
    }

    @Test
    void recordUseAllowsAdminForAnyCommand() {
        // 既有语义：getUsable 对 ADMIN 放行（管理员可维护/使用全部命令）
        when(repo.findById(9L)).thenReturn(Optional.of(cmd(9L, 2L, "私有", "ls", "", false)));
        assertDoesNotThrow(() -> service.recordUse(9L, admin));
        verify(repo).incrementUse(org.mockito.ArgumentMatchers.eq(9L), any());
    }

    // ---------- listFor 过滤 ----------

    @Test
    void listForReturnsSharedPlusOwn() {
        List<CommandEntity> all = service.listFor(alice);
        assertEquals(List.of(1L, 2L, 3L), all.stream().map(CommandEntity::getId).toList());
    }

    @Test
    void keywordMatchesNameContentTagsCaseInsensitive() {
        assertEquals(List.of(1L), ids(service.listFor(alice, "磁盘", null)), "命中名称");
        assertEquals(List.of(2L), ids(service.listFor(alice, "PS AUX", null)), "命中内容（忽略大小写）");
        assertEquals(List.of(1L), ids(service.listFor(alice, "巡检", null)), "命中标签");
        assertEquals(List.of(3L), ids(service.listFor(alice, "NGINX", null)), "内容与标签命中同一命令");
    }

    @Test
    void tagFilterMatchesCommaSeparatedList() {
        assertEquals(List.of(1L), ids(service.listFor(alice, null, "巡检")));
        assertEquals(List.of(1L), ids(service.listFor(alice, null, "磁盘")), "逗号列表中的非首标签可命中");
        assertEquals(List.of(3L), ids(service.listFor(alice, null, "运维")));
        assertEquals(List.of(), ids(service.listFor(alice, null, "不存在")), "标签为精确匹配而非包含");
    }

    @Test
    void keywordAndTagCombine() {
        assertEquals(List.of(3L), ids(service.listFor(alice, "nginx", "nginx")));
        assertEquals(List.of(), ids(service.listFor(alice, "df", "nginx")));
    }

    // ---------- v0.6.8 字段长度上限 ----------

    @Test
    void createRejectsOverlongFields() {
        String longName = "n".repeat(129);
        String longContent = "x".repeat(props.getCommands().getMaxContentChars() + 1);
        String longTags = "t".repeat(256);
        String longRemark = "r".repeat(513);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.create(admin, longName, "ls", "", "", false));
        assertTrue(e.getMessage().contains("128"), e.getMessage());

        e = assertThrows(IllegalArgumentException.class,
                () -> service.create(admin, "名字", longContent, "", "", false));
        assertTrue(e.getMessage().contains("超过上限"), e.getMessage());

        e = assertThrows(IllegalArgumentException.class,
                () -> service.create(admin, "名字", "ls", longTags, "", false));
        assertTrue(e.getMessage().contains("255"), e.getMessage());

        e = assertThrows(IllegalArgumentException.class,
                () -> service.create(admin, "名字", "ls", "", longRemark, false));
        assertTrue(e.getMessage().contains("512"), e.getMessage());
        verify(repo, never()).save(any(CommandEntity.class));
    }

    @Test
    void boundaryLengthsAccepted() {
        service.create(admin, "n".repeat(128), "x".repeat(props.getCommands().getMaxContentChars()),
                "t".repeat(255), "r".repeat(512), false);
        verify(repo).save(any(CommandEntity.class));
    }

    @Test
    void contentLimitDisabledWhenZero() {
        props.getCommands().setMaxContentChars(0);
        service.create(admin, "大命令", "x".repeat(100_000), "", "", false);
        verify(repo).save(any(CommandEntity.class));
    }

    private static List<Long> ids(List<CommandEntity> list) {
        return list.stream().map(CommandEntity::getId).toList();
    }
}
