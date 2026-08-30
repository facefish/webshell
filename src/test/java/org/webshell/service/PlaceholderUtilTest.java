package org.webshell.service;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PlaceholderUtilTest {

    @Test
    void namesInOrderDedup() {
        Set<String> names = PlaceholderUtil.names("systemctl restart {{service}} && systemctl status {{ service }}");
        assertEquals(Set.of("service"), names);
        assertEquals(1, names.size());

        Set<String> multi = PlaceholderUtil.names("{{a}} {{b}} {{a}}");
        assertEquals(2, multi.size());
    }

    @Test
    void renderReplacesAll() {
        String out = PlaceholderUtil.render("restart {{service}} on {{host}}",
                Map.of("service", "nginx", "host", "web-1"));
        assertEquals("restart nginx on web-1", out);
    }

    @Test
    void renderMissingThrows() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PlaceholderUtil.render("restart {{service}}", Map.of()));
        assertTrue(e.getMessage().contains("service"));
    }

    @Test
    void renderEmptyValueThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> PlaceholderUtil.render("x {{v}}", Map.of("v", "")));
    }

    @Test
    void noPlaceholdersPassthrough() {
        assertEquals("uptime", PlaceholderUtil.render("uptime", Map.of()));
        assertTrue(PlaceholderUtil.names("echo {{}}").isEmpty());
    }

    @Test
    void valueWithSpecialCharsNotEscaped() {
        // F5.2：原样替换，不做 shell 转义
        assertEquals("echo a;b|c", PlaceholderUtil.render("echo {{x}}", Map.of("x", "a;b|c")));
    }
}
