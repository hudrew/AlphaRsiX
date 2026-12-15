package com.quant.alpharsix.server.framework.util;

import com.quant.alpharsix.common.util.UtcFormatters;

import java.time.Instant;

/**
 * Standard UTC & Beijing Time (UTC+8) formatting utilities delegating to {@link UtcFormatters}.
 */
public final class UtcTimeUtils {

    private UtcTimeUtils() {}

    public static String formatUtc(long epochMs) {
        return UtcFormatters.formatUtc(epochMs);
    }

    public static String formatBjt(long epochMs) {
        return UtcFormatters.formatBjt(epochMs);
    }

    public static String nowUtcIso() {
        return Instant.now().toString();
    }
}
