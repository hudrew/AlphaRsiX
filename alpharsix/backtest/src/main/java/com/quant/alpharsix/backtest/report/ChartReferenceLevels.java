package com.quant.alpharsix.backtest.report;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline.BarWithFeatures;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.TradingSession;

import java.time.DayOfWeek;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Dashboard-only observations: independent of confluence scoring and research labels. */
final class ChartReferenceLevels {
    record Level(String id, String state, Double price, Long periodStartUtcMs,
                 Long periodEndUtcMs, String source, String coverage) {}
    record Snapshot(Long asOfUtcMs, String sourceId, String tradingSession, List<Level> levels) {}

    private static final long HOUR = 3_600_000L;
    private static final int ATR_PERIOD = 14;

    private ChartReferenceLevels() {}

    static Map<String, Object> atr14Metadata() {
        return Map.of("period", ATR_PERIOD, "method", "WILDER", "unit", "QUOTE_PRICE",
                "seedScope", "LOADED_SERIES", "seed", "PREVIOUS_CLOSE_REQUIRED",
                "gapPolicy", "OBSERVED_BARS_ONLY");
    }

    static Map<Long, Double> wilderAtr14(List<BarWithFeatures> bars) {
        var values = new HashMap<Long, Double>();
        Bar previous = null;
        int count = 0;
        double sum = 0;
        double atr = 0;
        for (var sample : bars) {
            Bar bar = sample.bar();
            boolean valid = usable(bar) && bar.low() > 0;
            if (!valid || previous != null && (bar.openTimeUtcMs() < previous.closeTimeUtcMs()
                    || !sameSeries(bar, previous))) {
                previous = null;
                count = 0;
                sum = 0;
            }
            if (!valid) continue;
            // As in standard Wilder initialization, the first observed bar has no prior close.
            if (previous != null) {
                double tr = bar.trueRange(previous.close());
                if (count < ATR_PERIOD) {
                    sum += tr;
                    if (++count == ATR_PERIOD) atr = sum / ATR_PERIOD;
                } else {
                    atr += (tr - atr) / ATR_PERIOD;
                }
                if (count == ATR_PERIOD && Double.isFinite(atr)) values.put(bar.openTimeUtcMs(), atr);
            }
            previous = bar;
        }
        return values;
    }

    static Snapshot snapshot(List<BarWithFeatures> rows, List<BarWithFeatures> daily,
                             List<BarWithFeatures> minutes) {
        Bar anchor = rows.isEmpty() ? null : rows.getLast().bar();
        if (anchor != null && !usable(anchor)) anchor = null;
        TradingSession clock = inferSession(daily, anchor);
        long cutoff = anchor == null ? 0 : anchor.closeTimeUtcMs();
        Bar day = null;
        Range week = new Range();
        Range month = new Range();
        if (clock != null) {
            var session = clock.open(cutoff);
            long today = session.toInstant().toEpochMilli();
            var monday = session.with(TemporalAdjusters.previousOrSame(
                    clock == TradingSession.NY_17_V2 ? DayOfWeek.SUNDAY : DayOfWeek.MONDAY));
            long weekEnd = monday.toInstant().toEpochMilli();
            long weekStart = monday.minusWeeks(1).toInstant().toEpochMilli();
            week = new Range(weekStart, weekEnd);
            // NY 17:00 sessions belong to the following local trading date.
            boolean nyClock = clock == TradingSession.NY_17_V2;
            var tradingMonth = (nyClock ? session.plusDays(1) : session).withDayOfMonth(1);
            var monthEnd = nyClock ? tradingMonth.minusDays(1) : tradingMonth;
            var priorMonth = tradingMonth.minusMonths(1);
            var monthStart = nyClock ? priorMonth.minusDays(1) : priorMonth;
            month = new Range(monthStart.toInstant().toEpochMilli(), monthEnd.toInstant().toEpochMilli());
            for (var sample : daily) {
                Bar bar = sample.bar();
                if (!sameSource(bar, anchor) || !usable(bar) || !matchesClock(bar, clock)
                        || bar.closeTimeUtcMs() > cutoff) continue;
                if (bar.closeTimeUtcMs() <= today && (day == null || bar.closeTimeUtcMs() > day.closeTimeUtcMs())) {
                    day = bar;
                }
                week.add(bar, cutoff);
                month.add(bar, cutoff);
            }
        }
        var result = new ArrayList<Level>();
        Range prior = day == null ? new Range() : new Range(day.openTimeUtcMs(), day.closeTimeUtcMs());
        if (day != null) prior.add(day, cutoff);
        result.add(prior.level("PDH", "D1", true));
        result.add(prior.level("PDL", "D1", false));
        result.add(level("PDC", "D1", day == null ? null : day.close(), prior));
        result.add(week.level("PWH", "D1", true));
        result.add(week.level("PWL", "D1", false));
        result.add(month.level("PMH", "D1", true));
        result.add(month.level("PML", "D1", false));

        long utcDay = Math.floorDiv(Math.max(0, cutoff - 1), 24 * HOUR) * 24 * HOUR;
        var asia = cutoff == 0 ? new Range() : new Range(utcDay, utcDay + 7 * HOUR);
        var london = cutoff == 0 ? new Range() : new Range(utcDay + 7 * HOUR, utcDay + 12 * HOUR);
        var ny = cutoff == 0 ? new Range() : new Range(utcDay + 12 * HOUR, utcDay + 21 * HOUR);
        for (var sample : minutes) {
            Bar bar = sample.bar();
            if (!sameSource(bar, anchor) || !usable(bar)) continue;
            asia.add(bar, cutoff);
            london.add(bar, cutoff);
            ny.add(bar, cutoff);
        }
        addPair(result, "ASIA", asia);
        addPair(result, "LONDON", london);
        addPair(result, "NY", ny);
        var active = asia.containsInstant(cutoff) ? asia : london.containsInstant(cutoff) ? london
                : ny.containsInstant(cutoff) ? ny : new Range();
        addPair(result, "SESSION", active);
        return new Snapshot(cutoff == 0 ? null : cutoff, anchor == null ? null : anchor.sourceId(),
                clock == null ? null : clock.name(), List.copyOf(result));
    }

    private static void addPair(List<Level> result, String type, Range range) {
        result.add(range.level(type + "_HIGH", "M1", true));
        result.add(range.level(type + "_LOW", "M1", false));
    }

    private static TradingSession inferSession(List<BarWithFeatures> daily, Bar anchor) {
        TradingSession found = null;
        for (var entry : daily) {
            Bar bar = entry.bar();
            if (!sameSource(bar, anchor) || !usable(bar) || bar.closeTimeUtcMs() > anchor.closeTimeUtcMs()) continue;
            var candidate = matchesClock(bar, TradingSession.UTC_00_V2) ? TradingSession.UTC_00_V2
                    : matchesClock(bar, TradingSession.NY_17_V2) ? TradingSession.NY_17_V2 : null;
            if (candidate == null || found != null && candidate != found) return null;
            found = candidate;
        }
        return found;
    }

    private static boolean matchesClock(Bar bar, TradingSession clock) {
        var start = clock.open(bar.openTimeUtcMs());
        return start.toInstant().toEpochMilli() == bar.openTimeUtcMs()
                && start.plusDays(1).toInstant().toEpochMilli() == bar.closeTimeUtcMs();
    }

    private static boolean sameSource(Bar bar, Bar anchor) {
        return anchor != null && bar.sourceId() != null && !bar.sourceId().isBlank()
                && bar.sourceId().equals(anchor.sourceId()) && bar.symbol().equals(anchor.symbol());
    }

    private static boolean sameSeries(Bar bar, Bar previous) {
        return sameSource(bar, previous) && bar.timeframe() == previous.timeframe();
    }

    private static boolean usable(Bar bar) {
        return bar.closed() && bar.openTimeUtcMs() >= 0 && bar.closeTimeUtcMs() > bar.openTimeUtcMs()
                && Double.isFinite(bar.high()) && Double.isFinite(bar.low()) && Double.isFinite(bar.close())
                && bar.low() <= bar.close() && bar.close() <= bar.high();
    }

    private static Level level(String id, String source, Double price, Range range) {
        return new Level(id, price == null ? "UNAVAILABLE" : "AVAILABLE", price, range.start, range.end,
                source, price == null ? "NONE" : "OBSERVED_CLOSED_BARS");
    }

    private static final class Range {
        private final Long start;
        private final Long end;
        private double high = Double.NEGATIVE_INFINITY;
        private double low = Double.POSITIVE_INFINITY;

        Range() { start = end = null; }
        Range(long start, long end) { this.start = start; this.end = end; }
        boolean containsInstant(long time) { return start != null && start < time && time <= end; }
        void add(Bar bar, long cutoff) {
            if (start == null || bar.openTimeUtcMs() < start || bar.closeTimeUtcMs() > Math.min(cutoff, end)) return;
            high = Math.max(high, bar.high());
            low = Math.min(low, bar.low());
        }
        Level level(String id, String source, boolean isHigh) {
            return ChartReferenceLevels.level(id, source, Double.isFinite(high) ? (isHigh ? high : low) : null, this);
        }
    }
}
