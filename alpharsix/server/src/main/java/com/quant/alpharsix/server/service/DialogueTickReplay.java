package com.quant.alpharsix.server.service;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Deterministic synthetic research replay. No trading, data access, or promotion. */
public final class DialogueTickReplay {
    private static final long RANGE_MS = 900_000L;
    private static final int MAX_QUOTES = 100_000;
    private static final double MAX_QUOTE = 1_000_000;
    private static final String[] BANDS = {"LOW", "MID", "HIGH"};
    private static final String[] SIDES = {"LONG", "SHORT"};

    private DialogueTickReplay() {}

    public record Card(String symbol, int observationSeconds, int outcomeSeconds,
                       double thresholdMinUsd, double thresholdStepUsd, double thresholdMaxUsd,
                       String direction, String priceLevelMode, int quoteAgeMs, int delayMs,
                       double commissionUsd, double slippageUsd) {}

    public record Tick(long utcMs, double bid, double ask) {
        double mid() { return bid + (ask - bid) / 2; }
    }

    public record Cell(String band, double thresholdUsd, String direction, int events, int hits, Double netMeanUsd) {}
    public record Result(String disposition, int events, List<Cell> cells) {}
    /** Causal trigger, deliberately present even when its future label or executable fill is unavailable. */
    public record Trigger(long triggerUtcMs, String band, double thresholdUsd, String direction) {}

    /** Fully settled diagnostic event; do not use this future-filtered list to gate EA entries. */
    public record Event(long triggerUtcMs, long closeUtcMs, String band, double thresholdUsd, String direction,
                        double netUsd, boolean hit) {}
    record Signal(int tick, int band, int level, int side) {}

    public static void validate(Card c) {
        grid(c);
    }

    private static double[] grid(Card c) {
        if (c == null || !"XAUUSD.s".equals(c.symbol()) || !"RANGE_15M".equals(c.priceLevelMode())
                || (c.observationSeconds() != 5 && c.observationSeconds() != 10)
                || (c.outcomeSeconds() != 10 && c.outcomeSeconds() != 30)
                || !("BOTH".equals(c.direction()) || "LONG".equals(c.direction()) || "SHORT".equals(c.direction()))
                || c.quoteAgeMs() < 100 || c.quoteAgeMs() > 2_000 || c.delayMs() < 0 || c.delayMs() > 2_000
                || !bounded(c.commissionUsd(), 0, 10) || !bounded(c.slippageUsd(), 0, 10)
                || !bounded(c.thresholdMinUsd(), .01, 100) || !bounded(c.thresholdStepUsd(), .01, 100)
                || !bounded(c.thresholdMaxUsd(), c.thresholdMinUsd(), 100)) {
            throw new IllegalArgumentException("Invalid dialogue research card");
        }
        var first = BigDecimal.valueOf(c.thresholdMinUsd());
        var step = BigDecimal.valueOf(c.thresholdStepUsd());
        var span = BigDecimal.valueOf(c.thresholdMaxUsd()).subtract(first);
        var countAndRemainder = span.divideAndRemainder(step);
        if (first.stripTrailingZeros().scale() > 2 || step.stripTrailingZeros().scale() > 2
                || countAndRemainder[1].signum() != 0 || countAndRemainder[0].compareTo(BigDecimal.valueOf(19)) > 0) {
            throw new IllegalArgumentException("Threshold bounds must align to a grid of at most 20 points");
        }
        double[] levels = new double[countAndRemainder[0].intValueExact() + 1];
        for (int i = 0; i < levels.length; i++) levels[i] = first.add(step.multiply(BigDecimal.valueOf(i))).doubleValue();
        return levels;
    }

    private static boolean bounded(double value, double min, double max) {
        return value >= min && value <= max;
    }

    public static List<Tick> syntheticTicks() {
        var ticks = new ArrayList<Tick>();
        long start = 1_767_600_000_000L;
        for (int i = 0; i <= 12_000; i++) {
            int second = i / 10;
            int cycle = second % 40;
            double impulse = cycle < 12 ? 0 : cycle < 18 ? (cycle - 11) * .55 : cycle < 24 ? (24 - cycle) * .55 : 0;
            if (second / 40 % 2 == 1) impulse = -impulse;
            double mid = 2_600 + .01 * (i % 5) + impulse + .05 * (second / 40 % 3);
            ticks.add(new Tick(start + 100L * i, mid - .11, mid + .11));
        }
        return List.copyOf(ticks);
    }

    public static Result replay(Card card, List<Tick> ticks, BooleanSupplier cancelled) {
        double[] levels = grid(card);
        var stats = new Stats[levels.length][2][3];
        for (var level : stats) for (var side : level) Arrays.setAll(side, i -> new Stats());
        int count = 0;
        QuoteSeries series = new QuoteSeries(ticks, card.quoteAgeMs(), cancelled);
        for (Signal signal : scan(card, series, levels, cancelled)) {
            checkCancellation(cancelled);
            var fill = settle(card, series, signal);
            if (fill == null) continue;
            stats[signal.level][signal.side][signal.band].add(fill);
            count++;
        }
        var cells = new ArrayList<Cell>();
        for (int band = 0; band < BANDS.length; band++) {
            for (int level = 0; level < levels.length; level++) {
                for (int side = 0; side < SIDES.length; side++) {
                    if (allows(card, side)) cells.add(stats[level][side][band].cell(band, levels[level], side));
                }
            }
        }
        // This is cells' event count; the same impulse can be counted under different candidate thresholds.
        return new Result("INSUFFICIENT_EVIDENCE", count, List.copyOf(cells));
    }

    public static List<Trigger> replayTriggers(Card card, List<Tick> ticks, BooleanSupplier cancelled) {
        double[] levels = grid(card);
        QuoteSeries series = new QuoteSeries(ticks, card.quoteAgeMs(), cancelled);
        var out = new ArrayList<Trigger>();
        for (Signal signal : scan(card, series, levels, cancelled)) {
            checkCancellation(cancelled);
            out.add(new Trigger(series.ticks[signal.tick].utcMs, BANDS[signal.band],
                    levels[signal.level], SIDES[signal.side]));
        }
        return List.copyOf(out);
    }

    public static List<Event> replayEvents(Card card, List<Tick> ticks, BooleanSupplier cancelled) {
        double[] levels = grid(card);
        QuoteSeries series = new QuoteSeries(ticks, card.quoteAgeMs(), cancelled);
        var out = new ArrayList<Event>();
        for (Signal signal : scan(card, series, levels, cancelled)) {
            checkCancellation(cancelled);
            var fill = settle(card, series, signal);
            if (fill == null) continue;
            out.add(new Event(series.ticks[signal.tick].utcMs, fill.closeUtcMs, BANDS[signal.band],
                    levels[signal.level], SIDES[signal.side], fill.net, fill.hit));
        }
        return List.copyOf(out);
    }

    static List<Signal> signals(Card card, List<Tick> ticks, BooleanSupplier cancelled) {
        double[] levels = grid(card);
        return scan(card, new QuoteSeries(ticks, card.quoteAgeMs(), cancelled), levels, cancelled);
    }

    private static List<Signal> scan(Card card, QuoteSeries series, double[] levels, BooleanSupplier cancelled) {
        var out = new ArrayList<Signal>();
        var state = new TriggerState(card, levels);
        var range = new PriorRange();
        int start = 0;
        int observation = 0;
        for (int i = 0; i < series.ticks.length; i++) {
            checkCancellation(cancelled);
            var current = series.ticks[i];
            if (series.segment[i] != start) {
                start = series.segment[i];
                observation = start;
                range.clear();
                state.disarm();
            }
            long age = current.utcMs - series.ticks[start].utcMs;
            long observationTarget = current.utcMs - 1_000L * card.observationSeconds();
            while (observation + 1 < i && series.ticks[observation + 1].utcMs <= observationTarget) observation++;
            int band = range.band(series.ticks, current);
            if (age >= RANGE_MS && observation < i && band >= 0
                    && observationTarget - series.ticks[observation].utcMs <= card.quoteAgeMs()) {
                state.observe(out, i, band, current, series.ticks[observation]);
            } else {
                state.disarm();
            }
            range.add(series.ticks, i);
        }
        return out;
    }

    private static final class TriggerState {
        private final Card card;
        private final double[] levels;
        private final boolean[][] below;
        private final long[] cooldown;

        TriggerState(Card card, double[] levels) {
            this.card = card;
            this.levels = levels;
            below = new boolean[levels.length][2];
            cooldown = new long[levels.length];
        }

        void disarm() {
            for (var sides : below) Arrays.fill(sides, false);
        }

        void observe(List<Signal> out, int index, int band, Tick current, Tick reference) {
            double displacement = current.mid() - reference.mid();
            for (int level = 0; level < levels.length; level++) {
                for (int side = 0; side < 2; side++) {
                    if (!allows(card, side)) continue;
                    double movement = side == 0 ? displacement : -displacement;
                    // Quote-derived mids can carry a few floating-point ulps at exact thresholds.
                    double roundoff = 2 * Math.max(Math.ulp(current.mid()), Math.ulp(reference.mid()));
                    boolean nowBelow = movement + roundoff < levels[level];
                    if (!nowBelow && below[level][side] && current.utcMs > cooldown[level]) {
                        out.add(new Signal(index, band, level, side));
                        cooldown[level] = current.utcMs + 1_000L * card.outcomeSeconds();
                    }
                    below[level][side] = nowBelow;
                }
            }
        }
    }

    private static final class PriorRange {
        private final ArrayDeque<Integer> lows = new ArrayDeque<>();
        private final ArrayDeque<Integer> highs = new ArrayDeque<>();

        int band(Tick[] ticks, Tick current) {
            long from = current.utcMs - RANGE_MS;
            while (!lows.isEmpty() && ticks[lows.getFirst()].utcMs < from) lows.removeFirst();
            while (!highs.isEmpty() && ticks[highs.getFirst()].utcMs < from) highs.removeFirst();
            if (lows.isEmpty() || highs.isEmpty()) return -1;
            double low = ticks[lows.getFirst()].mid();
            double high = ticks[highs.getFirst()].mid();
            if (low == high) return -1;
            double position = (current.mid() - low) / (high - low);
            return position < 1.0 / 3 ? 0 : position < 2.0 / 3 ? 1 : 2;
        }

        void add(Tick[] ticks, int index) {
            double mid = ticks[index].mid();
            while (!lows.isEmpty() && ticks[lows.getLast()].mid() >= mid) lows.removeLast();
            while (!highs.isEmpty() && ticks[highs.getLast()].mid() <= mid) highs.removeLast();
            lows.addLast(index);
            highs.addLast(index);
        }

        void clear() {
            lows.clear();
            highs.clear();
        }
    }

    private static boolean allows(Card card, int side) {
        return "BOTH".equals(card.direction()) || SIDES[side].equals(card.direction());
    }

    private static final class QuoteSeries {
        private final Tick[] ticks;
        private final int[] segment;

        QuoteSeries(List<Tick> source, int maxAge, BooleanSupplier cancelled) {
            if (source == null || source.size() > MAX_QUOTES) throw new IllegalArgumentException("Invalid quote count");
            ticks = source.toArray(Tick[]::new);
            segment = new int[ticks.length];
            for (int i = 0; i < ticks.length; i++) {
                checkCancellation(cancelled);
                var quote = ticks[i];
                if (quote == null || quote.utcMs <= 0 || quote.utcMs > Long.MAX_VALUE - 60_000
                        || !bounded(quote.bid, Double.MIN_VALUE, MAX_QUOTE)
                        || !bounded(quote.ask, quote.bid, MAX_QUOTE)
                        || (i > 0 && quote.utcMs < ticks[i - 1].utcMs)) {
                    throw new IllegalArgumentException("Malformed or out-of-order quote at " + i);
                }
                segment[i] = i == 0 || quote.utcMs - ticks[i - 1].utcMs > maxAge ? i : segment[i - 1];
            }
        }

        int boundFrom(int first, long target, boolean strictlyAfter) {
            int after = ticks.length;
            while (first < after) {
                int mid = first + ((after - first) >>> 1);
                long ts = ticks[mid].utcMs;
                if (ts < target || (strictlyAfter && ts == target)) first = mid + 1;
                else after = mid;
            }
            return first;
        }

        boolean usable(int start, int index, long target, int maxAge) {
            return index >= start && index < ticks.length && segment[start] == segment[index]
                    && Math.abs(ticks[index].utcMs - target) <= maxAge;
        }
    }

    private record Fill(boolean hit, double net, long closeUtcMs) {}

    private static Fill settle(Card card, QuoteSeries q, Signal signal) {
        int start = signal.tick;
        Tick decision = q.ticks[start];
        long target = decision.utcMs + 1_000L * card.outcomeSeconds();
        long entryDue = decision.utcMs + card.delayMs();
        int entry = q.boundFrom(start, entryDue, false);
        int exit = q.boundFrom(start, target, false);
        int outcome = q.boundFrom(start, target, true) - 1;
        if (entry >= exit || !q.usable(start, entry, entryDue, card.quoteAgeMs())
                || !q.usable(start, exit, target, card.quoteAgeMs())
                || !q.usable(start, outcome, target, card.quoteAgeMs())) return null;
        Tick entryQuote = q.ticks[entry];
        Tick exitQuote = q.ticks[exit];
        boolean longer = signal.side == 0;
        double signedMove = (q.ticks[outcome].mid() - decision.mid()) * (longer ? 1 : -1);
        double executableMove = longer ? exitQuote.bid - entryQuote.ask : entryQuote.bid - exitQuote.ask;
        return new Fill(signedMove > 0, executableMove - card.commissionUsd() - card.slippageUsd(), exitQuote.utcMs);
    }

    private static final class Stats {
        private int count;
        private int hits;
        private double net;

        void add(Fill fill) {
            count++;
            if (fill.hit) hits++;
            net += fill.net;
        }

        Cell cell(int band, double threshold, int side) {
            return new Cell(BANDS[band], threshold, SIDES[side], count, hits, count == 0 ? null : net / count);
        }
    }

    private static void checkCancellation(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("Dialogue research cancelled");
    }
}
