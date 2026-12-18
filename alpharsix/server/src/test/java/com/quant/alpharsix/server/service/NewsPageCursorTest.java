package com.quant.alpharsix.server.service;

import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NewsPageCursorTest {
    @Test void keepsMicrosecondsAndQueryIdentity() {
        var c = new NewsPageCursor(Instant.parse("2026-12-18T12:36:45.123456Z"), "cn-nbs", "a".repeat(64));
        var hash = NewsPageCursor.viewKey("非农", "OFFICIAL", 50, true);
        assertEquals(c, NewsPageCursor.decode(c.encode(hash), hash));
        assertThrows(IllegalArgumentException.class,
                () -> NewsPageCursor.decode(c.encode(hash), NewsPageCursor.viewKey("非农", "OFFICIAL", 50, false)));
    }

    @Test void rejectsUnboundedOrMalformedAndPreservesParameterBoundaries() {
        var hash = NewsPageCursor.viewKey("ab", "c");
        assertNull(NewsPageCursor.decode("", hash));
        assertNotEquals(hash, NewsPageCursor.viewKey("a", "bc"));
        assertThrows(IllegalArgumentException.class, () -> NewsPageCursor.decode("x".repeat(301), hash));
        assertThrows(IllegalArgumentException.class, () -> NewsPageCursor.decode("YQ==", hash));
        assertThrows(IllegalArgumentException.class,
                () -> new NewsPageCursor(Instant.parse("1969-12-31T00:00:00Z"), "cn-nbs", "a".repeat(64)));
    }
}
