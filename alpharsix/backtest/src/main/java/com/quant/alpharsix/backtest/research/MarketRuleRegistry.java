package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.common.enums.BrokerTimeZoneMode;
import com.quant.alpharsix.common.enums.DailyRolloverMode;
import com.quant.alpharsix.common.model.TradingSession;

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
            "SPOT", "FUTURES", "EQUITY", "ETF", "PERP"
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
}
