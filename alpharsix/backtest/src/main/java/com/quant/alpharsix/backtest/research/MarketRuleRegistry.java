package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.common.enums.BrokerTimeZoneMode;
import com.quant.alpharsix.common.enums.DailyRolloverMode;
import com.quant.alpharsix.common.model.TradingSession;

import java.time.DayOfWeek;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Declarative registry for research partition clocks, trading calendars, and instrument types.
 * Keeps market-specific scheduling and metadata rules out of hard-coded validation branches.
 */
final class MarketRuleRegistry {
    record CalendarRule(String name, TradingSession session, DailyRolloverMode rolloverMode) {}

    private static final Map<String, Supplier<BrokerTimeConverter>> CLOCKS = Map.of(
            "US_DST_EET", BrokerTimeConverter::defaultUsDstEet,
            "EU_DST_EET", () -> new BrokerTimeConverter(BrokerTimeZoneMode.EU_DST_EET, 2, "Europe/Helsinki"),
            "UTC", () -> new BrokerTimeConverter(BrokerTimeZoneMode.UTC, 0, "UTC")
    );

    private static final Map<String, CalendarRule> CALENDARS = Map.of(
            "NY_17_V2", new CalendarRule("NY_17_V2", TradingSession.NY_17_V2, DailyRolloverMode.NY_CLOSE),
            "UTC_22_V2", new CalendarRule("UTC_22_V2", TradingSession.UTC_22_V2, DailyRolloverMode.NY_CLOSE),
            "UTC_00", new CalendarRule("UTC_00", TradingSession.UTC_00_V2, DailyRolloverMode.UTC_MIDNIGHT),
            "UTC_00_V2", new CalendarRule("UTC_00_V2", TradingSession.UTC_00_V2, DailyRolloverMode.UTC_MIDNIGHT)
    );

    private static final Set<String> INSTRUMENT_TYPES = Set.of(
            "SPOT", "FUTURES", "EQUITY", "ETF", "PERP", "CFD"
    );

    private MarketRuleRegistry() {}

    static String requireClock(String clock) {
        if (clock == null || !CLOCKS.containsKey(clock)) {
            throw new IllegalArgumentException("Unsupported clock: " + clock);
        }
        return clock;
    }

    static BrokerTimeConverter clockConverter(String clock) {
        requireClock(clock);
        return CLOCKS.get(clock).get();
    }

    static CalendarRule requireCalendar(String calendar) {
        CalendarRule rule = calendar == null ? null : CALENDARS.get(calendar);
        if (rule == null) {
            throw new IllegalArgumentException("Unsupported calendar: " + calendar);
        }
        return rule;
    }

    static String requireInstrumentType(String instrumentType) {
        if (instrumentType == null || !INSTRUMENT_TYPES.contains(instrumentType)) {
            throw new IllegalArgumentException("Unsupported instrumentType: " + instrumentType);
        }
        return instrumentType;
    }

    static boolean isClosedAt(long utcMs, List<AlphaReplay.MarketClosure> closures) {
        if (closures == null || closures.isEmpty()) return false;
        for (var c : closures) {
            if (utcMs >= c.startMs() && utcMs < c.endMs()) {
                return true;
            }
        }
        return false;
    }

    static boolean overlapsClosure(long startMs, long endMs, List<AlphaReplay.MarketClosure> closures) {
        if (closures == null || closures.isEmpty()) return false;
        for (var c : closures) {
            if (startMs < c.endMs() && endMs > c.startMs()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Counts overnight financing rollover days crossed in (entryMs, exitMs] under the given session.
     * If tripleDay is non-null (e.g. WEDNESDAY for FX T+2 settlement), crossing that local rollover
     * day counts as 3 financing days; other rollovers count as 1 day.
     */
    static int countRolloverDays(long entryMs, long exitMs, TradingSession session, DayOfWeek tripleDay) {
        if (exitMs <= entryMs) return 0;
        ZonedDateTime nextRollover = session.open(entryMs).plusDays(1);
        int days = 0;
        while (nextRollover.toInstant().toEpochMilli() <= exitMs) {
            days += (tripleDay != null && nextRollover.getDayOfWeek() == tripleDay) ? 3 : 1;
            nextRollover = nextRollover.plusDays(1);
        }
        return days;
    }
}
