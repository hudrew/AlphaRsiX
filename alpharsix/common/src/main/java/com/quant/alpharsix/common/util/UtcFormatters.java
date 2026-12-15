package com.quant.alpharsix.common.util;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Shared UTC and Beijing Time (Asia/Shanghai) zone constants and thread-safe formatters.
 */
public final class UtcFormatters {

    public static final ZoneId BJT_ZONE = ZoneId.of("Asia/Shanghai");

    public static final DateTimeFormatter UTC_DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    public static final DateTimeFormatter UTC_MT5_DATE = DateTimeFormatter.ofPattern("yyyy.MM.dd").withZone(ZoneOffset.UTC);
    public static final DateTimeFormatter UTC_MT5_TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);
    public static final DateTimeFormatter UTC_FULL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);
    public static final DateTimeFormatter BJT_FULL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'BJT'").withZone(ZoneOffset.ofHours(8));
    public static final DateTimeFormatter UTC_COMPACT_SEC = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);
    public static final DateTimeFormatter UTC_COMPACT_MS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneOffset.UTC);

    private UtcFormatters() {}

    public static String formatUtc(long epochMs) {
        if (epochMs <= 0) {
            return "--";
        }
        return UTC_FULL.format(Instant.ofEpochMilli(epochMs));
    }

    public static String formatBjt(long epochMs) {
        if (epochMs <= 0) {
            return "--";
        }
        return BJT_FULL.format(Instant.ofEpochMilli(epochMs));
    }
}
