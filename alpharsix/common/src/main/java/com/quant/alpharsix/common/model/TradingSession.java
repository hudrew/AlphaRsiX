package com.quant.alpharsix.common.model;

import java.time.*;

/** A timestamp belongs to [open, close). Closed bars belong to the session just ended. */
public enum TradingSession {
    LEGACY_INDICATOR_V1(ZoneOffset.UTC, 22),
    NY_17_V2(ZoneId.of("America/New_York"), 17),
    UTC_22_V2(ZoneOffset.UTC, 22),
    UTC_00_V2(ZoneOffset.UTC, 0);

    private final ZoneId zone;
    private final int hour;

    TradingSession(ZoneId zone, int hour) {
        this.zone = zone;
        this.hour = hour;
    }

    public ZonedDateTime open(long utcMs) {
        var local = Instant.ofEpochMilli(utcMs).atZone(zone);
        var date = local.toLocalDate();
        if (local.getHour() < hour) date = date.minusDays(1);
        return date.atTime(hour, 0).atZone(zone);
    }

    public long barDay(long closeMs) {
        if (this == NY_17_V2) return open(closeMs - 1).toLocalDate().toEpochDay();
        long last = this == LEGACY_INDICATOR_V1 ? closeMs : closeMs - 1;
        return Math.floorDiv(last - hour * 3600000L, 86400000L);
    }
}
