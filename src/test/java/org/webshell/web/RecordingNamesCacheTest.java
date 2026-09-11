package org.webshell.web;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** v0.6.6：录制目录名 TTL 缓存——TTL 内复用、过期重建。 */
class RecordingNamesCacheTest {

    @Test
    void cachesWithinTtl() {
        SessionController.RecordingNamesCache c = new SessionController.RecordingNamesCache(60_000);
        AtomicInteger loads = new AtomicInteger();
        Supplier<Set<String>> loader = () -> {
            loads.incrementAndGet();
            return Set.of("1.cast", "2.cast");
        };
        assertEquals(Set.of("1.cast", "2.cast"), c.get(loader));
        assertEquals(Set.of("1.cast", "2.cast"), c.get(loader));
        assertEquals(1, loads.get(), "TTL 内只加载一次");
    }

    @Test
    void reloadsAfterTtlExpiry() {
        SessionController.RecordingNamesCache c = new SessionController.RecordingNamesCache(0); // 恒过期
        AtomicInteger loads = new AtomicInteger();
        Supplier<Set<String>> loader = () -> {
            loads.incrementAndGet();
            return Set.of();
        };
        c.get(loader);
        c.get(loader);
        assertEquals(2, loads.get(), "过期后必须重建");
    }
}
