package com.quant.alpharsix.backtest.metrics;

import java.time.Instant;
import java.time.ZoneOffset;

/**
 * UTC four-session slicer (ASIA, LONDON, OVERLAP, NY_PM, ROLLOVER).
 */
public final class SessionSlicer {
    public enum UtcSession {
        ASIA_00_07,
        LONDON_07_12,
        OVERLAP_12_16,
        NY_PM_16_21,
        ROLLOVER_21_24
    }

    private SessionSlicer() {}

    public static UtcSession classify(long utcMs) {
        int hour = Instant.ofEpochMilli(utcMs).atZone(ZoneOffset.UTC).getHour();
        if (hour < 7) return UtcSession.ASIA_00_07;
        if (hour < 12) return UtcSession.LONDON_07_12;
        if (hour < 16) return UtcSession.OVERLAP_12_16;
        if (hour < 21) return UtcSession.NY_PM_16_21;
        return UtcSession.ROLLOVER_21_24;
    }

    public static boolean isActiveSession(long utcMs) {
        int hour = Instant.ofEpochMilli(utcMs).atZone(ZoneOffset.UTC).getHour();
        return hour >= 7 && hour < 20;
    }
}
