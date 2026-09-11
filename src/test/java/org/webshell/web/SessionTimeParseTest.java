package org.webshell.web;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v0.6.7：审计/会话时间过滤参数严格化——parseInstant 非法值原先静默返回 null，
 * from/to 过滤被丢弃后接口返回未过滤全量（审计"所见范围大于请求范围"），改为抛
 * IllegalArgumentException → 400。本用例锁定三种合法格式与空白/非法行为。
 */
class SessionTimeParseTest {

    @Test
    void blankMeansNoFilter() {
        assertNull(SessionController.parseInstant(null));
        assertNull(SessionController.parseInstant(""));
        assertNull(SessionController.parseInstant("   "));
    }

    @Test
    void isoInstantAccepted() {
        assertEquals(Instant.parse("2026-09-10T04:30:00Z"), SessionController.parseInstant("2026-09-10T04:30:00Z"));
    }

    @Test
    void legacyWallClockAcceptedInServerZone() {
        Instant expected = LocalDateTime.parse("2026-09-10T12:30:45")
                .atZone(ZoneId.systemDefault()).toInstant();
        // "yyyy-MM-dd HH:mm:ss" 与缺秒写法（补 :00）
        assertEquals(expected, SessionController.parseInstant("2026-09-10 12:30:45"));
        Instant minute = LocalDateTime.parse("2026-09-10T12:30:00")
                .atZone(ZoneId.systemDefault()).toInstant();
        assertEquals(minute, SessionController.parseInstant("2026-09-10 12:30"));
    }

    @Test
    void datetimeLocalAccepted() {
        Instant expected = LocalDateTime.parse("2026-09-10T12:30:45")
                .atZone(ZoneId.systemDefault()).toInstant();
        assertEquals(expected, SessionController.parseInstant("2026-09-10T12:30:45"));
    }

    @Test
    void malformedInputRejected() {
        for (String bad : new String[]{"not-a-time", "2026-13-45 99:99", "2026-09-10", "2026/09/10 12:00"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> SessionController.parseInstant(bad), "应拒绝: " + bad);
            assertTrue(e.getMessage().contains("时间参数非法"), "错误消息应说明时间参数非法: " + e.getMessage());
        }
    }
}
