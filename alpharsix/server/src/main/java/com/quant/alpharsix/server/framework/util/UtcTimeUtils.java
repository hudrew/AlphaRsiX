package com.quant.alpharsix.server.framework.util;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Standard UTC & Beijing Time (UTC+8) formatting utilities.
 */
public final class UtcTimeUtils {

    private static final DateTimeFormatter UTC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter BJT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'BJT'").withZone(ZoneOffset.ofHours(8));

    private UtcTimeUtils() {}

    public static String formatUtc(long epochMs) {
        if (epochMs <= 0) return "--";
        return UTC_FMT.format(Instant.ofEpochMilli(epochMs));
    }

    public static String formatBjt(long epochMs) {
        if (epochMs <= 0) return "--";
        return BJT_FMT.format(Instant.ofEpochMilli(epochMs));
    }

    public static String nowUtcIso() {
        return Instant.now().toString();
    }
}
