package org.webshell.web;

import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.webshell.domain.CommandEntity;
import org.webshell.security.AppUserDetails;
import org.webshell.service.CommandService;
import org.webshell.service.PlaceholderUtil;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 命令库（F5）。 */
@RestController
@RequestMapping("/api/commands")
public class CommandController {

    record CommandRequest(
            @NotBlank String name,
            @NotBlank String content,
            String tags,
            String remark,
            Boolean shared) {}

    private final CommandService commandService;

    public CommandController(CommandService commandService) {
        this.commandService = commandService;
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String q,
                                          @RequestParam(required = false) String tag,
                                          Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        return commandService.listFor(user, q, tag).stream().map(c -> toMap(c, user)).toList();
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody CommandRequest req, Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        CommandEntity c = commandService.create(user, req.name(), req.content(), req.tags(),
                req.remark(), Boolean.TRUE.equals(req.shared()));
        return Map.of("id", c.getId());
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody CommandRequest req, Authentication auth) {
        AppUserDetails user = (AppUserDetails) auth.getPrincipal();
        commandService.update(user, id, req.name(), req.content(), req.tags(), req.remark(), req.shared());
        return Map.of("ok", true);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id, Authentication auth) {
        commandService.delete((AppUserDetails) auth.getPrincipal(), id);
        return Map.of("ok", true);
    }

    /** 终端快捷面板/批量执行引用命令时记录使用（F5.4）。v0.6.3：带鉴权 + 原子自增 */
    @PostMapping("/{id}/use")
    public Map<String, Object> use(@PathVariable Long id, Authentication auth) {
        commandService.recordUse(id, (AppUserDetails) auth.getPrincipal());
        return Map.of("ok", true);
    }

    private Map<String, Object> toMap(CommandEntity c, AppUserDetails user) {
        return Map.of(
                "id", c.getId(),
                "name", c.getName(),
                "content", c.getContent(),
                "tags", c.getTags() == null ? "" : c.getTags(),
                "remark", c.getRemark() == null ? "" : c.getRemark(),
                "shared", c.isShared(),
                "mine", c.getOwnerId().equals(user.getId()),
                "useCount", c.getUseCount(),
                "lastUsedAt", c.getLastUsedAt() == null ? "" : c.getLastUsedAt().toString(),
                "placeholders", List.copyOf(PlaceholderUtil.names(c.getContent())));
    }
}
