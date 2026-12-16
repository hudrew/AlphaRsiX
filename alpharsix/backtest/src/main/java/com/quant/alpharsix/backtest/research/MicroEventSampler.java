package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.*;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.engine.feature.MicroFeatureSnapshot;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.quant.alpharsix.common.enums.Timeframe.*;

/**
 * Strictly causal dual-clock microstructure wide-table sampler for short-term and ultra-short-term
 * native strategy mining (docs/v3.0/11).
 *
 * <p>Zero label, settlement, IO, AI, or Spring dependency: compiles solely against
 * {@code alpharsix-common}, {@code alpharsix-engine}, and {@code alpharsix-indicator}.
 *
 * <p>Dual emission clocks:
 * <ol>
 *   <li>M1 closed bars ({@code M1_CLOSE}) for intraday short-term strategies (5m-60m).</li>
 *   <li>Breakout and first reclaim events, plus cooldown-gated quote shocks, spread recoveries
 *       and squeeze breaks, for ultra-short-term
 *       strategies (30s-5m).</li>
 * </ol>
 */
final class MicroEventSampler {
    static final String SWEEP_EVENT_SEMANTICS = "first-full-reclaim-v2";
    static final long EVENT_COOLDOWN_MS = 10_000L;
    private static final long MARKET_GAP_RESET_MS = 300_000L;

    record MicroWideRow(
            String row_id,
            String instrument_id,
            String trigger_type,
            String feature_set,
            long bar_open_ms,
            long bar_close_ms,
            long signal_available_ms,
            long max_input_available_ms,
            long decision_seq,
            double bid,
            double ask,
            double mid,
            double spread_pips,
            double spread_to_atr1m,
            double spread_slope_30s,
            boolean execution_halt,
            String halt_reason,
            boolean warmup_ready,
            double atr1m,
            double m5_atr,
            // Session micro-clock & intraday exhaustion
            int utc_hour,
            int utc_minute,
            String session_code,
            double adr_usage_ratio,
            // Full L1 MicroFeatureSnapshot fields
            double micro_spread_ratio,
            double micro_atr_ratio,
            double micro_ratio,
            double micro_vol_pct,
            double micro_er30s,
            double micro_er5m,
            double micro_delta_mid_30s_atr,
            double micro_pullback_30s,
            double micro_pos15m,
            double micro_pos3m,
            double micro_flip_rate_120s,
            double micro_tick_rate_z,
            double micro_bocpd_prob,
            // Native real-Tick microstructure features
            double quote_imbalance_3s,
            double quote_imbalance_10s,
            double quote_imbalance_30s,
            int tick_count_10s,
            int tick_count_30s,
            double absorption_ratio_10s,
            double absorption_ratio_30s,
            double dist_high15m_atr,
            double dist_low15m_atr,
            double sweep_reclaim_ratio,
            // Alignment summary scores (-100 .. +100)
            int micro_align,
            int intraday_align,
            int macro_align,
            int overall_align,
            // 8-timeframe confirmed states & directions
            String micro_alpharsix,
            int micro_direction,
            String m5_alpharsix,
            int m5_direction,
            double m5_adx,
            double m5_pos,
            String m10_alpharsix,
            int m10_direction,
            String m15_alpharsix,
            int m15_direction,
            String m30_alpharsix,
            int m30_direction,
            String h1_alpharsix,
            int h1_direction,
            double h1_adx,
            double h1_pos,
            String h4_alpharsix,
            int h4_direction,
            String d1_alpharsix,
            int d1_direction,
            // M1 streaming indicators & strictly pre-close key levels
            double m1_open,
            double m1_high,
            double m1_low,
            double m1_close,
            double ema9,
            double ema21,
            double ema55,
            String ema_alignment,
            double rsi14,
            double boll_width_pct,
            boolean boll_squeeze,
            double vwap,
            double vwap_dev_atr,
            double poc_price,
            double vah_price,
            double val_price,
            Double prev_nearest_support,
            Double prev_nearest_resistance,
            Long sweep_breach_ms,
            Double sweep_anchor_px,
            Double sweep_extreme_px
    ) {}

    /** Zero-boxing circular tick window for 3s/10s/30s quote push, absorption, and spread dynamics. */
    private static final class TickMicroWindow {
        private static final int CAP = 8192;
        private final long[] ts = new long[CAP];
        private final double[] mid = new double[CAP];
        private final double[] spread = new double[CAP];
        private final byte[] push = new byte[CAP];
        private int head = 0;
        private int size = 0;
        private int count10s;
        private int pushSum10s;
        private double prevBid = Double.NaN;
        private double prevAsk = Double.NaN;
        private long lastWideSpreadMs = Long.MIN_VALUE;

        void reset() {
            head = 0;
            size = 0;
            count10s = 0;
            pushSum10s = 0;
            prevBid = Double.NaN;
            prevAsk = Double.NaN;
            lastWideSpreadMs = Long.MIN_VALUE;
        }

        void add(long utcMs, double bid, double ask, double spreadPrice, double spreadRatio) {
            byte p = 0;
            if (Double.isFinite(prevBid) && Double.isFinite(prevAsk)) {
                boolean up = ask > prevAsk || bid > prevBid;
                boolean dn = bid < prevBid || ask < prevAsk;
                if (up && !dn) p = 1;
                else if (dn && !up) p = -1;
                else if (up && dn) {
                    double dMid = (bid + ask) - (prevBid + prevAsk);
                    p = dMid > 0.0 ? (byte) 1 : (dMid < 0.0 ? (byte) -1 : (byte) 0);
                }
            }
            prevBid = bid;
            prevAsk = ask;
            if (spreadRatio >= 1.8) {
                lastWideSpreadMs = utcMs;
            }
            while (count10s > 0) {
                int oldest = (head - count10s + CAP) % CAP;
                if (count10s < CAP && ts[oldest] >= utcMs - 10_000L) break;
                pushSum10s -= push[oldest];
                count10s--;
            }
            pushSum10s += p;
            count10s++;
            ts[head] = utcMs;
            mid[head] = 0.5 * (bid + ask);
            spread[head] = spreadPrice;
            push[head] = p;
            head = (head + 1) % CAP;
            if (size < CAP) size++;
        }

        double imbalance10s() {
            return count10s == 0 ? 0.0 : (double) pushSum10s / count10s;
        }

        boolean hadWideSpreadWithin(long nowMs, long windowMs) {
            return lastWideSpreadMs != Long.MIN_VALUE && (nowMs - lastWideSpreadMs) <= windowMs;
        }

        void clearWideSpreadFlag() {
            lastWideSpreadMs = Long.MIN_VALUE;
        }

        WindowStats stats(long nowMs, long windowMs, double atr1m, double eps) {
            if (size == 0) return WindowStats.EMPTY;
            long cutoff = nowMs - windowMs;
            int count = 0;
            int pushSum = 0;
            int latestIdx = (head - 1 + CAP) % CAP;
            double newestMid = mid[latestIdx];
            double oldestMid = newestMid;
            double oldestSpread = spread[latestIdx];
            for (int k = 0; k < size; k++) {
                int idx = (latestIdx - k + CAP) % CAP;
                if (ts[idx] < cutoff) break;
                count++;
                pushSum += push[idx];
                oldestMid = mid[idx];
                oldestSpread = spread[idx];
            }
            if (count == 0) return WindowStats.EMPTY;
            double imbalance = (double) pushSum / (double) count;
            double absorption = Math.abs(newestMid - oldestMid) / (Math.max(1, count) * Math.max(atr1m, eps));
            double spreadSlope = (spread[latestIdx] - oldestSpread) / Math.max(oldestSpread, eps);
            return new WindowStats(count, imbalance, absorption, spreadSlope);
        }

        record WindowStats(int count, double imbalance, double absorption, double spreadSlope) {
            static final WindowStats EMPTY = new WindowStats(0, 0.0, 0.0, 0.0);
        }
    }

    /** Zero-boxing rolling M1 bar high/low window for 15m/30m liquidity sweeps & ADR tracking. */
    private static final class RollingBarExtremes {
        private static final int M1_CAP = 30;
        private static final int D1_CAP = 20;
        private final double[] m1Highs = new double[M1_CAP];
        private final double[] m1Lows = new double[M1_CAP];
        private int m1Head = 0;
        private int m1Size = 0;

        private final double[] d1Ranges = new double[D1_CAP];
        private int d1Head = 0;
        private int d1Size = 0;

        private long currentUtcDay = Long.MIN_VALUE;
        private double dayHigh = Double.NaN;
        private double dayLow = Double.NaN;

        void onClosedM1(Bar b) {
            m1Highs[m1Head] = b.high();
            m1Lows[m1Head] = b.low();
            m1Head = (m1Head + 1) % M1_CAP;
            if (m1Size < M1_CAP) m1Size++;
        }

        void onClosedD1(Bar b) {
            double r = b.high() - b.low();
            if (Double.isFinite(r) && r > 0.0) {
                d1Ranges[d1Head] = r;
                d1Head = (d1Head + 1) % D1_CAP;
                if (d1Size < D1_CAP) d1Size++;
            }
        }

        void onTick(long utcMs, double mid) {
            long day = Math.floorDiv(utcMs, 86_400_000L);
            if (day != currentUtcDay) {
                currentUtcDay = day;
                dayHigh = mid;
                dayLow = mid;
            } else {
                if (mid > dayHigh) dayHigh = mid;
                if (mid < dayLow) dayLow = mid;
            }
        }

        double highN(int n) {
            int count = Math.min(n, m1Size);
            if (count == 0) return Double.NaN;
            double max = Double.NEGATIVE_INFINITY;
            for (int k = 1; k <= count; k++) {
                int idx = (m1Head - k + M1_CAP) % M1_CAP;
                if (m1Highs[idx] > max) max = m1Highs[idx];
            }
            return max;
        }

        double lowN(int n) {
            int count = Math.min(n, m1Size);
            if (count == 0) return Double.NaN;
            double min = Double.POSITIVE_INFINITY;
            for (int k = 1; k <= count; k++) {
                int idx = (m1Head - k + M1_CAP) % M1_CAP;
                if (m1Lows[idx] < min) min = m1Lows[idx];
            }
            return min;
        }

        double adrUsageRatio(double fallbackDailyRange, double eps) {
            if (!Double.isFinite(dayHigh) || !Double.isFinite(dayLow)) return 0.0;
            double adr = fallbackDailyRange;
            if (d1Size > 0) {
                double sum = 0.0;
                for (int i = 0; i < d1Size; i++) sum += d1Ranges[i];
                adr = sum / d1Size;
            }
            return (dayHigh - dayLow) / Math.max(adr, eps);
        }
    }

    record SweepEvent(String type, long breachMs, double anchor, double extreme, double reclaimRatio) {}

    static final class SweepTracker {
        private static final long MAX_RECLAIM_MS = 60_000L;
        private double previousMid = Double.NaN;
        private long breachMs;
        private int side;
        private double anchor;
        private double extreme;

        SweepEvent onQuote(long now, double mid, double high, double low, double atr) {
            double previous = previousMid;
            previousMid = mid;
            if (side != 0 && now - breachMs <= MAX_RECLAIM_MS) {
                if (side * (mid - anchor) <= 0) {
                    double ratio = (extreme - mid) / (extreme - anchor);
                    String type = side > 0 ? "RECLAIM_HIGH" : "RECLAIM_LOW";
                    side = 0;
                    return new SweepEvent(type, breachMs, anchor, extreme, Math.min(3.0, ratio));
                }
                if (side * (mid - extreme) > 0) extreme = mid;
                return null;
            }
            side = 0;
            double band = 0.10 * atr;
            if (previous <= high + band && mid > high + band) return start(now, mid, high, 1, "SWEEP_HIGH");
            if (previous >= low - band && mid < low - band) return start(now, mid, low, -1, "SWEEP_LOW");
            return null;
        }

        void reset() {
            previousMid = Double.NaN;
            side = 0;
        }

        private SweepEvent start(long now, double mid, double level, int direction, String type) {
            breachMs = now;
            side = direction;
            anchor = level;
            extreme = mid;
            return new SweepEvent(type, now, level, mid, 0.0);
        }
    }

    private final DefaultMultiTimeframeEngine engine;
    private final StreamingIndicatorEngine indicators;
    private final String version;
    private final String identityPrefix;
    private final TickMicroWindow tickWindow = new TickMicroWindow();
    private final RollingBarExtremes extremes = new RollingBarExtremes();
    private final SweepTracker sweepTracker = new SweepTracker();
    private final List<MicroWideRow> rows = new ArrayList<>();

    private long seq;
    private long lastTickMs = Long.MIN_VALUE;
    private long lastEventEmitMs = Long.MIN_VALUE;
    private long lastQuoteReversalMs = Long.MIN_VALUE;
    private int lastQuoteReversalDirection;
    private Bar closedM1;
    private Bar latestM1Bar;
    private IndicatorSnapshot latestM1Ind;
    private KeyLevelsSnapshot prevM1KeyLevels;

    MicroEventSampler(DefaultMultiTimeframeEngine engine, StreamingIndicatorEngine indicators,
                      String version, String rawAndSpec, String source) {
        this.engine = engine;
        this.indicators = indicators;
        this.version = version;
        this.identityPrefix = rawAndSpec + "|" + source + "|" + engine.instrumentSpec().symbol()
                + "|MICRO_EVENT|" + SWEEP_EVENT_SEMANTICS + "|" + version + "|";
        engine.setClosedBarListener(b -> {
            if (b.timeframe() == M1) {
                closedM1 = b;
            } else if (b.timeframe() == D1) {
                extremes.onClosedD1(b);
            }
        });
    }

    void seed(Bar b) {
        engine.seedHistoricalBar(b);
        indicators.seedHistoricalBar(b);
        if (b.timeframe() == M1) {
            extremes.onClosedM1(b);
            latestM1Bar = b;
            latestM1Ind = indicators.latestSnapshot(MICRO);
            prevM1KeyLevels = indicators.latestKeyLevels(MICRO);
        } else if (b.timeframe() == D1) {
            extremes.onClosedD1(b);
        }
    }

    List<MicroWideRow> rows() {
        return List.copyOf(rows);
    }

    void onTick(NormalizedTick tick) {
        ++seq;
        long nowMs = tick.utcTimestampMs();
        if (lastTickMs != Long.MIN_VALUE && (nowMs - lastTickMs) > MARKET_GAP_RESET_MS) {
            tickWindow.reset();
            sweepTracker.reset();
            lastQuoteReversalDirection = 0;
        }
        lastTickMs = nowMs;

        engine.onTick(tick);
        MicroFeatureSnapshot mf = engine.currentMicroFeatures();
        double spreadRatio = mf != null ? finiteOrZero(mf.spreadRatio()) : 1.0;
        tickWindow.add(nowMs, tick.bid(), tick.ask(), tick.spreadPrice(), spreadRatio);

        Bar m1JustClosed = closedM1;
        closedM1 = null;
        var microState = engine.currentState(MICRO);
        if (m1JustClosed != null) {
            prevM1KeyLevels = indicators.latestKeyLevels(MICRO);
            latestM1Ind = indicators.onClosedBar(m1JustClosed, microState.alpharsix(), microState.direction());
            latestM1Bar = m1JustClosed;
            extremes.onClosedM1(m1JustClosed);
        }
        extremes.onTick(nowMs, tick.mid());
        var sweep = trackSweep(tick, microState.alpharsix(), mf);
        if (sweep != null && sweep.reclaimRatio() > 0) {
            lastQuoteReversalMs = nowMs;
            emitRow(tick, latestM1Bar, sweep.type(), engine.currentSnapshot(), mf, sweep);
            return;
        }
        if (m1JustClosed != null) {
            emitRow(tick, m1JustClosed, "M1_CLOSE", engine.currentSnapshot(), mf, null);
            return;
        }
        if (sweep != null) {
            emitRow(tick, latestM1Bar, sweep.type(), engine.currentSnapshot(), mf, sweep);
            return;
        }
        if (mf == null || !mf.warmupComplete() || latestM1Ind == null || latestM1Bar == null
                || microState.alpharsix() == MarketAlpharsix.HALT) {
            lastQuoteReversalDirection = 0;
            return;
        }
        var reversal = detectQuoteReversal(nowMs, mf);
        if (reversal != null) {
            emitRow(tick, latestM1Bar, reversal, engine.currentSnapshot(), mf, null);
            return;
        }
        if (lastEventEmitMs != Long.MIN_VALUE && nowMs - lastEventEmitMs < EVENT_COOLDOWN_MS) {
            return;
        }

        String trigger = detectMicroTrigger(nowMs, tick, mf);
        if (trigger != null) {
            lastEventEmitMs = nowMs;
            emitRow(tick, latestM1Bar, trigger, engine.currentSnapshot(), mf, null);
        }
    }

    private SweepEvent trackSweep(NormalizedTick tick, MarketAlpharsix state, MicroFeatureSnapshot mf) {
        if (state == MarketAlpharsix.HALT || mf == null || !mf.warmupComplete()
                || !engine.currentState(M5).warmupComplete() || latestM1Ind == null
                || !latestM1Ind.warmedUp() || extremes.m1Size < 15) {
            sweepTracker.reset();
            return null;
        }
        double atr = Math.max(engine.currentMicroAtrBase(), engine.instrumentSpec().priceEpsilon());
        return sweepTracker.onQuote(tick.utcTimestampMs(), tick.mid(), extremes.highN(15), extremes.lowN(15), atr);
    }

    private String detectQuoteReversal(long now, MicroFeatureSnapshot mf) {
        if (sweepTracker.side != 0 || !engine.currentState(M5).warmupComplete() || !latestM1Ind.warmedUp()) {
            lastQuoteReversalDirection = 0;
            return null;
        }
        double eps = engine.instrumentSpec().priceEpsilon();
        double imbalance = tickWindow.imbalance10s();
        int direction = mf.deltaMid30s() > eps && imbalance <= -0.25 ? -1
                : mf.deltaMid30s() < -eps && imbalance >= 0.25 ? 1 : 0;
        int previous = lastQuoteReversalDirection;
        lastQuoteReversalDirection = direction;
        if (direction == 0 || direction == previous
                || lastQuoteReversalMs != Long.MIN_VALUE && now - lastQuoteReversalMs < EVENT_COOLDOWN_MS) {
            return null;
        }
        lastQuoteReversalMs = now;
        return direction > 0 ? "QUOTE_REVERSAL_UP" : "QUOTE_REVERSAL_DOWN";
    }

    private String detectMicroTrigger(long nowMs, NormalizedTick tick, MicroFeatureSnapshot mf) {
        double eps = engine.instrumentSpec().priceEpsilon();
        double atr1m = Math.max(engine.currentMicroAtrBase(), eps);
        var w10 = tickWindow.stats(nowMs, 10_000L, atr1m, eps);
        if (mf.tickRateZ() >= 2.5 && Math.abs(w10.imbalance()) >= 0.45 && w10.count() >= 5) {
            return "TICK_SHOCK";
        }
        if (tickWindow.hadWideSpreadWithin(nowMs, 30_000L) && mf.spreadRatio() <= 1.25) {
            tickWindow.clearWideSpreadFlag();
            return "SPREAD_RECOVER";
        }
        if (latestM1Ind.bollSqueeze() && Math.abs(mf.deltaMid30s()) / atr1m >= 0.60) {
            return "SQUEEZE_BREAK";
        }
        return null;
    }

    private void emitRow(NormalizedTick tick, Bar refBar, String triggerType,
                         MultiTimeframeSnapshot snap, MicroFeatureSnapshot mf, SweepEvent sweep) {
        long time = tick.utcTimestampMs();
        double eps = engine.instrumentSpec().priceEpsilon();
        double atr1m = Math.max(engine.currentMicroAtrBase(), eps);
        double m5Atr = Math.max(finiteOrZero(engine.currentBarAtr20(M5)), atr1m * Math.sqrt(5.0));
        double h1Atr = Math.max(finiteOrZero(engine.currentBarAtr20(H1)), atr1m * Math.sqrt(60.0));

        var states = snap.states();
        var micro = states.get(MICRO);
        var m5 = states.get(M5);
        var m10 = states.get(M10);
        var m15 = states.get(M15);
        var m30 = states.get(M30);
        var h1 = states.get(H1);
        var h4 = states.get(H4);
        var d1 = states.get(D1);
        boolean halt = micro.alpharsix() == MarketAlpharsix.HALT;
        boolean ready = micro.warmupComplete() && m5.warmupComplete() && latestM1Ind != null && latestM1Ind.warmedUp();

        var w3 = tickWindow.stats(time, 3_000L, atr1m, eps);
        var w10 = tickWindow.stats(time, 10_000L, atr1m, eps);
        var w30 = tickWindow.stats(time, 30_000L, atr1m, eps);

        double h15 = extremes.highN(15);
        double l15 = extremes.lowN(15);
        double distH15 = Double.isFinite(h15) ? (h15 - tick.mid()) / atr1m : 0.0;
        double distL15 = Double.isFinite(l15) ? (tick.mid() - l15) / atr1m : 0.0;
        double adrUsage = extremes.adrUsageRatio(h1Atr * 4.5, eps);

        long secOfDay = Math.floorMod(Math.floorDiv(time, 1000L), 86_400L);
        int utcHour = (int) (secOfDay / 3600L);
        int utcMinute = (int) ((secOfDay % 3600L) / 60L);
        String sessionCode = sessionCodeForUtcHour(utcHour);

        Double nearestSupport = null;
        Double nearestResistance = null;
        if (prevM1KeyLevels != null && prevM1KeyLevels.confluenceZones() != null) {
            double ref = tick.mid();
            for (KeyLevelZone zone : prevM1KeyLevels.confluenceZones()) {
                double c = zone.centerPrice();
                if (!Double.isFinite(c)) continue;
                if (c <= ref && (nearestSupport == null || c > nearestSupport)) {
                    nearestSupport = c;
                } else if (c >= ref && (nearestResistance == null || c < nearestResistance)) {
                    nearestResistance = c;
                }
            }
        }

        double vwap = latestM1Ind != null ? finiteOrZero(latestM1Ind.vwap()) : 0.0;
        double vwapDevAtr = vwap > 0.0 ? (tick.mid() - vwap) / atr1m : 0.0;

        String rowId = HexFormat.of().formatHex(CryptoHashUtils.sha256Bytes(
                (identityPrefix + triggerType + "|" + time + "|" + seq).getBytes(StandardCharsets.UTF_8)));

        rows.add(new MicroWideRow(
                rowId,
                tick.symbol(),
                triggerType,
                version,
                refBar.openTimeUtcMs(),
                refBar.closeTimeUtcMs(),
                time,
                time,
                seq,
                tick.bid(),
                tick.ask(),
                tick.mid(),
                finiteOrZero(tick.spreadPips()),
                finiteOrZero(tick.spreadPrice() / atr1m),
                finiteOrZero(w30.spreadSlope()),
                halt,
                halt ? nonNull(micro.reasonCode()) : "",
                ready,
                atr1m,
                m5Atr,
                utcHour,
                utcMinute,
                sessionCode,
                finiteOrZero(adrUsage),
                mf != null ? finiteOrZero(mf.spreadRatio()) : 1.0,
                mf != null ? finiteOrZero(mf.atrRatio()) : finiteOrZero(micro.atrRatio()),
                mf != null ? finiteOrZero(mf.microRatio()) : 0.0,
                mf != null ? finiteOrZero(mf.volPercentile()) : finiteOrZero(micro.volPercentile()),
                mf != null ? finiteOrZero(mf.er30s()) : finiteOrZero(micro.efficiencyRatio()),
                mf != null ? finiteOrZero(mf.er5m()) : 0.0,
                mf != null ? finiteOrZero(mf.deltaMid30s() / atr1m) : 0.0,
                mf != null ? finiteOrZero(mf.pullback30s()) : 0.0,
                mf != null ? finiteOrZero(mf.pos15m()) : 0.5,
                mf != null ? finiteOrZero(mf.pos3m()) : 0.5,
                mf != null ? finiteOrZero(mf.flipRate120s()) : 0.0,
                mf != null ? finiteOrZero(mf.tickRateZ()) : 0.0,
                mf != null ? finiteOrZero(mf.bocpdProb()) : 0.0,
                finiteOrZero(w3.imbalance()),
                finiteOrZero(w10.imbalance()),
                finiteOrZero(w30.imbalance()),
                w10.count(),
                w30.count(),
                finiteOrZero(w10.absorption()),
                finiteOrZero(w30.absorption()),
                finiteOrZero(distH15),
                finiteOrZero(distL15),
                sweep == null ? 0.0 : sweep.reclaimRatio(),
                snap.microAlignmentScore(),
                snap.intradayAlignmentScore(),
                snap.macroAlignmentScore(),
                snap.overallAlignmentScore(),
                micro.alpharsix().name(),
                micro.direction().sign(),
                m5.alpharsix().name(),
                m5.direction().sign(),
                finiteOrZero(m5.adx()),
                finiteOrZero(m5.rangePosition()),
                m10.alpharsix().name(),
                m10.direction().sign(),
                m15.alpharsix().name(),
                m15.direction().sign(),
                m30.alpharsix().name(),
                m30.direction().sign(),
                h1.alpharsix().name(),
                h1.direction().sign(),
                finiteOrZero(h1.adx()),
                finiteOrZero(h1.rangePosition()),
                h4.alpharsix().name(),
                h4.direction().sign(),
                d1.alpharsix().name(),
                d1.direction().sign(),
                refBar.open(),
                refBar.high(),
                refBar.low(),
                refBar.close(),
                latestM1Ind != null ? finiteOrZero(latestM1Ind.ema9()) : 0.0,
                latestM1Ind != null ? finiteOrZero(latestM1Ind.ema21()) : 0.0,
                latestM1Ind != null ? finiteOrZero(latestM1Ind.ema55()) : 0.0,
                latestM1Ind != null ? nonNull(latestM1Ind.emaAlignment()) : "",
                latestM1Ind != null ? finiteOrZero(latestM1Ind.rsi14()) : 50.0,
                latestM1Ind != null ? finiteOrZero(latestM1Ind.bollWidthPct()) : 0.0,
                latestM1Ind != null && latestM1Ind.bollSqueeze(),
                vwap,
                finiteOrZero(vwapDevAtr),
                latestM1Ind != null ? finiteOrZero(latestM1Ind.pocPrice()) : 0.0,
                latestM1Ind != null ? finiteOrZero(latestM1Ind.vahPrice()) : 0.0,
                latestM1Ind != null ? finiteOrZero(latestM1Ind.valPrice()) : 0.0,
                nearestSupport,
                nearestResistance,
                sweep == null ? null : sweep.breachMs(),
                sweep == null ? null : sweep.anchor(),
                sweep == null ? null : sweep.extreme()
        ));
    }

    static String sessionCodeForUtcHour(int utcHour) {
        if (utcHour >= 0 && utcHour <= 6) return "ASIA";
        if (utcHour >= 7 && utcHour <= 11) return "LONDON";
        if (utcHour >= 12 && utcHour <= 15) return "OVERLAP";
        if (utcHour >= 16 && utcHour <= 20) return "NY";
        return "ROLLOVER";
    }

    private static double finiteOrZero(double v) {
        return Double.isFinite(v) ? v : 0.0;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
