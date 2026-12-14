package com.quant.alpharsix.engine.buffer;

import com.quant.alpharsix.common.enums.DailyRolloverMode;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.NormalizedTick;

import com.quant.alpharsix.common.model.TradingSession;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Strictly causal single-tick-stream aggregator for M1, M5, M10, M15, M30, H1, H4, D1.
 * - Uses mid price for OHLC.
 * - Skips empty market-closed buckets (never synthesizes flat TR=0 bars).
 * - D1 supports NY_CLOSE (17:00 America/New_York = UTC 22:00 EST / 21:00 EDT) and UTC_MIDNIGHT.
 * - Strictly guards seedHistoricalBar(bar): bar.closeTimeUtcMs <= firstTickUtcMs.
 */
public final class MultiTimeframeBarAggregator {
    private static final ZoneId NY_ZONE = ZoneId.of("America/New_York");

    private final String symbol;
    private final DailyRolloverMode dailyRolloverMode;
    private final Map<Timeframe, MutableBar> activeBars = new EnumMap<>(Timeframe.class);
    private final Map<Timeframe, Bar> lastClosedBars = new EnumMap<>(Timeframe.class);

    private boolean firstTickSeen = false;
    private long maxSeededCloseUtcMs = Long.MIN_VALUE;

    // Cached D1 boundaries to avoid ZonedDateTime allocation on every tick
    private long cachedD1OpenMs = Long.MIN_VALUE;
    private long cachedD1CloseMs = Long.MIN_VALUE;

    public MultiTimeframeBarAggregator(String symbol, DailyRolloverMode dailyRolloverMode) {
        this.symbol = symbol;
        this.dailyRolloverMode = dailyRolloverMode == null ? DailyRolloverMode.NY_CLOSE : dailyRolloverMode;
        for (Timeframe tf : Timeframe.AGGREGATED_BAR_TIMEFRAMES) {
            activeBars.put(tf, new MutableBar());
        }
    }

    public void validateSeedBar(Bar historicalBar) {
        if (firstTickSeen) {
            throw new IllegalStateException("Cannot seed historical bars after tick streaming has started");
        }
        if (!historicalBar.closed()) {
            throw new IllegalArgumentException("Seed historical bar must be closed=true");
        }
        if (!symbol.equals(historicalBar.symbol())) {
            throw new IllegalArgumentException("Symbol mismatch: expected " + symbol + ", got " + historicalBar.symbol());
        }
        if (historicalBar.closeTimeUtcMs() > maxSeededCloseUtcMs) {
            maxSeededCloseUtcMs = historicalBar.closeTimeUtcMs();
        }
        lastClosedBars.put(historicalBar.timeframe(), historicalBar);
    }

    /**
     * Process a single tick and return all bars that causally closed when this tick crossed into a new bucket.
     */
    public List<Bar> onTick(NormalizedTick tick) {
        long ts = tick.utcTimestampMs();
        if (!firstTickSeen) {
            if (maxSeededCloseUtcMs != Long.MIN_VALUE && maxSeededCloseUtcMs > ts) {
                throw new IllegalStateException(
                        "Future leakage violation: seeded historical bar closeTimeUtcMs=" + maxSeededCloseUtcMs
                                + " > firstTickUtcMs=" + ts);
            }
            firstTickSeen = true;
        }

        List<Bar> closedBars = null;
        double mid = tick.mid();

        for (Timeframe tf : Timeframe.AGGREGATED_BAR_TIMEFRAMES) {
            long openMs = computeBucketOpenMs(tf, ts);
            long closeMs = computeBucketCloseMs(tf, openMs);
            MutableBar cur = activeBars.get(tf);

            if (cur.active && openMs > cur.openTimeUtcMs) {
                Bar finished = cur.toBar(tick.sourceId(), symbol, tf, true);
                lastClosedBars.put(tf, finished);
                if (closedBars == null) {
                    closedBars = new ArrayList<>(4);
                }
                closedBars.add(finished);
                cur.start(openMs, closeMs, mid);
            } else if (!cur.active) {
                cur.start(openMs, closeMs, mid);
            } else {
                cur.update(mid);
            }
        }
        return closedBars == null ? List.of() : closedBars;
    }

    /**
     * Discard only the unclosed M1 bar on market gap > 300s (preserving all M5~D1 history).
     */
    public void discardUnclosedM1() {
        activeBars.get(Timeframe.M1).reset();
    }

    public Bar currentProvisionalBar(Timeframe tf, String sourceId) {
        MutableBar cur = activeBars.get(tf);
        if (cur == null || !cur.active) {
            return null;
        }
        return cur.toBar(sourceId, symbol, tf, false);
    }

    public Bar lastClosedBar(Timeframe tf) {
        return lastClosedBars.get(tf);
    }

    public double currentProvisionalM1TrueRange(double prevClosedM1Close) {
        MutableBar m1 = activeBars.get(Timeframe.M1);
        if (!m1.active) {
            return 0.0;
        }
        double hl = m1.high - m1.low;
        if (Double.isNaN(prevClosedM1Close) || prevClosedM1Close <= 0.0) {
            return hl;
        }
        double hc = Math.abs(m1.high - prevClosedM1Close);
        double lc = Math.abs(m1.low - prevClosedM1Close);
        return Math.max(hl, Math.max(hc, lc));
    }

    private long computeBucketOpenMs(Timeframe tf, long utcMs) {
        if (tf != Timeframe.D1) {
            long dur = tf.durationMs();
            return Math.floorDiv(utcMs, dur) * dur;
        }
        if (dailyRolloverMode == DailyRolloverMode.UTC_MIDNIGHT) {
            long dur = 86_400_000L;
            return Math.floorDiv(utcMs, dur) * dur;
        }
        // NY_CLOSE: 17:00 America/New_York
        if (utcMs >= cachedD1OpenMs && utcMs < cachedD1CloseMs) {
            return cachedD1OpenMs;
        }
        ZonedDateTime sessionStart = TradingSession.NY_17_V2.open(utcMs);
        ZonedDateTime sessionEnd = sessionStart.plusDays(1);
        cachedD1OpenMs = sessionStart.toInstant().toEpochMilli();
        cachedD1CloseMs = sessionEnd.toInstant().toEpochMilli();
        return cachedD1OpenMs;
    }

    private long computeBucketCloseMs(Timeframe tf, long openMs) {
        if (tf != Timeframe.D1 || dailyRolloverMode == DailyRolloverMode.UTC_MIDNIGHT) {
            return openMs + tf.durationMs();
        }
        if (openMs == cachedD1OpenMs) {
            return cachedD1CloseMs;
        }
        ZonedDateTime start = Instant.ofEpochMilli(openMs).atZone(NY_ZONE);
        return start.plusDays(1).toInstant().toEpochMilli();
    }

    private static final class MutableBar {
        boolean active = false;
        long openTimeUtcMs;
        long closeTimeUtcMs;
        double open;
        double high;
        double low;
        double close;
        long tickCount;

        void start(long openMs, long closeMs, double price) {
            this.active = true;
            this.openTimeUtcMs = openMs;
            this.closeTimeUtcMs = closeMs;
            this.open = price;
            this.high = price;
            this.low = price;
            this.close = price;
            this.tickCount = 1L;
        }

        void update(double price) {
            if (price > high) high = price;
            if (price < low) low = price;
            close = price;
            tickCount++;
        }

        void reset() {
            this.active = false;
            this.tickCount = 0L;
        }

        Bar toBar(String sourceId, String symbol, Timeframe tf, boolean closed) {
            return new Bar(sourceId, symbol, tf, openTimeUtcMs, closeTimeUtcMs, open, high, low, close, tickCount, closed);
        }
    }
}
