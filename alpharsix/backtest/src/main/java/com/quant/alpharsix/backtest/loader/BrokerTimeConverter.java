package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.enums.BrokerTimeZoneMode;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;

/**
 * Converts MT5 broker server timestamps to strict UTC epoch milliseconds.
 * Default US_DST_EET: UTC+2 in winter, UTC+3 during US DST (2nd Sunday of March 02:00 to 1st Sunday of Nov 02:00),
 * matching standard ECN FX brokers (ICMarkets, Pepperstone, etc.) that align daily bars to NY 17:00 close.
 */
public final class BrokerTimeConverter {
    private static final ZoneId EU_EET_ZONE = ZoneId.of("Europe/Helsinki");

    private final BrokerTimeZoneMode mode;
    private final int fixedOffsetHours;
    private final ZoneId customZone;

    public BrokerTimeConverter(BrokerTimeZoneMode mode, int fixedOffsetHours, String customZoneId) {
        this.mode = mode == null ? BrokerTimeZoneMode.US_DST_EET : mode;
        this.fixedOffsetHours = fixedOffsetHours;
        this.customZone = (customZoneId != null && !customZoneId.isBlank())
                ? ZoneId.of(customZoneId)
                : EU_EET_ZONE;
    }

    public static BrokerTimeConverter defaultUsDstEet() {
        return new BrokerTimeConverter(BrokerTimeZoneMode.US_DST_EET, 2, "Europe/Helsinki");
    }

    public long toUtcMillis(LocalDateTime brokerLocalDateTime) {
        return switch (mode) {
            case UTC -> brokerLocalDateTime.toInstant(ZoneOffset.UTC).toEpochMilli();
            case FIXED_OFFSET -> brokerLocalDateTime.toInstant(ZoneOffset.ofHours(fixedOffsetHours)).toEpochMilli();
            case EU_DST_EET -> brokerLocalDateTime.atZone(EU_EET_ZONE).toInstant().toEpochMilli();
            case CUSTOM_ZONE_ID -> brokerLocalDateTime.atZone(customZone).toInstant().toEpochMilli();
            case US_DST_EET -> {
                int offsetHours = isUsDst(brokerLocalDateTime) ? 3 : 2;
                yield brokerLocalDateTime.toInstant(ZoneOffset.ofHours(offsetHours)).toEpochMilli();
            }
        };
    }

    public String formatServerTimestamp(long utcMs) {
        Instant inst = Instant.ofEpochMilli(utcMs);
        LocalDateTime ldt = switch (mode) {
            case UTC -> LocalDateTime.ofInstant(inst, ZoneOffset.UTC);
            case FIXED_OFFSET -> LocalDateTime.ofInstant(inst, ZoneOffset.ofHours(fixedOffsetHours));
            case EU_DST_EET -> LocalDateTime.ofInstant(inst, EU_EET_ZONE);
            case CUSTOM_ZONE_ID -> LocalDateTime.ofInstant(inst, customZone);
            case US_DST_EET -> {
                LocalDateTime utc = LocalDateTime.ofInstant(inst, ZoneOffset.UTC);
                int offset = isUsDst(utc.plusHours(2)) ? 3 : 2;
                yield LocalDateTime.ofInstant(inst, ZoneOffset.ofHours(offset));
            }
        };
        return ldt.toString().replace('T', ' ');
    }

    /**
     * US DST: starts 2nd Sunday in March, ends 1st Sunday in November.
     */
    public static boolean isUsDst(LocalDateTime dt) {
        int year = dt.getYear();
        LocalDate dstStartDate = LocalDate.of(year, Month.MARCH, 1)
                .with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.SUNDAY));
        LocalDate dstEndDate = LocalDate.of(year, Month.NOVEMBER, 1)
                .with(TemporalAdjusters.firstInMonth(DayOfWeek.SUNDAY));
        LocalDateTime start = LocalDateTime.of(dstStartDate, LocalTime.of(2, 0));
        LocalDateTime end = LocalDateTime.of(dstEndDate, LocalTime.of(2, 0));
        return !dt.isBefore(start) && dt.isBefore(end);
    }

    /**
     * Parses common MT5 date + time formats: "2026.01.05 14:30:01.123" or "2026-01-05 14:30:01".
     */
    public static LocalDateTime parseBrokerDateTime(String datePart, String timePart) {
        String d = datePart.trim().replace('/', '.').replace('-', '.');
        String t = timePart.trim();
        String[] dp = d.split("\\.");
        int year = Integer.parseInt(dp[0]);
        int month = Integer.parseInt(dp[1]);
        int day = Integer.parseInt(dp[2]);

        int dotIdx = t.indexOf('.');
        String hms = dotIdx >= 0 ? t.substring(0, dotIdx) : t;
        int nanos = 0;
        if (dotIdx >= 0) {
            String frac = t.substring(dotIdx + 1);
            if (frac.length() > 9) frac = frac.substring(0, 9);
            while (frac.length() < 9) frac = frac + "0";
            nanos = Integer.parseInt(frac);
        }
        String[] tp = hms.split(":");
        int hour = Integer.parseInt(tp[0]);
        int min = tp.length > 1 ? Integer.parseInt(tp[1]) : 0;
        int sec = tp.length > 2 ? Integer.parseInt(tp[2]) : 0;
        return LocalDateTime.of(year, month, day, hour, min, sec, nanos);
    }
}
