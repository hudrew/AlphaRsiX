package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.*;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.quant.alpharsix.common.enums.Timeframe.*;

/**
 * Strictly causal wide-table feature sampler (09 §3.1 / 10 §4).
 * Zero label, settlement, IO, AI or Spring dependency: compiles solely against common + engine + indicator.
 * Emits one full-precision row on every closed M5 bar, capturing all 8 confirmed timeframes,
 * streaming technical indicators, VPVR, pre-close key levels, approximate order flow, and HALT context.
 */
final class BaseFeatureSampler {
    record WideRow(
            String row_id,
            String instrument_id,
            String timeframe,
            String feature_set,
            long bar_open_ms,
            long bar_close_ms,
            long signal_available_ms,
            long max_input_available_ms,
            long decision_seq,
            double spread_pips,
            boolean execution_halt,
            String halt_reason,
            boolean warmup_ready,
            boolean is_first_hvt_entry,
            String alpha001_reason_code,
            // M5 OHLC & volatility
            double open,
            double high,
            double low,
            double close,
            Double prev_m5_close,
            long tick_count,
            double m5_atr,
            // Alignment summary scores (-100 .. +100)
            int micro_align,
            int intraday_align,
            int macro_align,
            int overall_align,
            // L1 MICRO
            String micro_alpharsix,
            int micro_direction,
            double micro_atr_ratio,
            double micro_vol_pct,
            double micro_er,
            double micro_pos,
            // L2 M5
            String m5_alpharsix,
            int m5_direction,
            double m5_atr_ratio,
            double m5_vol_pct,
            double m5_er,
            double m5_pos,
            double m5_adx,
            double m5_chop,
            // L2 M10, M15, M30, H1
            String m10_alpharsix,
            int m10_direction,
            Long m10_age_ms,
            String m15_alpharsix,
            int m15_direction,
            Long m15_age_ms,
            String m30_alpharsix,
            int m30_direction,
            Long m30_age_ms,
            String h1_alpharsix,
            int h1_direction,
            long h1_close_ms,
            Long h1_age_ms,
            double h1_atr_ratio,
            double h1_adx,
            double h1_pos,
            // L3 H4, D1
            String h4_alpharsix,
            int h4_direction,
            Long h4_age_ms,
            String d1_alpharsix,
            int d1_direction,
            Long d1_age_ms,
            // M5 streaming indicators & VPVR
            double ema9,
            double ema21,
            double ema55,
            double ema200,
            String ema_alignment,
            double macd_line,
            double macd_signal,
            double macd_hist,
            double rsi14,
            double kdj_k,
            double kdj_d,
            double kdj_j,
            double boll_upper,
            double boll_mid,
            double boll_lower,
            double boll_width_pct,
            boolean boll_squeeze,
            double vwap,
            double volume_ratio,
            double poc_price,
            double vah_price,
            double val_price,
            // Strictly causal pre-close key levels & approximate order flow
            Double prev_nearest_support,
            Double prev_nearest_resistance,
            Double bar_delta,
            Double session_cvd,
            double buy_ratio,
            String volume_mode,
            // ALPHA-001 reference factor columns (for direct zero-diff reconciliation)
            int factor_mtf,
            double factor_rev
    ) {}

    private final DefaultMultiTimeframeEngine engine;
    private final StreamingIndicatorEngine indicators;
    private final String version;
    private final String identityPrefix;
    private final long maxAgeMs;
    private final List<WideRow> rows = new ArrayList<>();
    private final Map<Timeframe, Long> lastClosedMs = new EnumMap<>(Timeframe.class);

    private long seq;
    private Bar closedM5;
    private boolean prevM5Trend;
    private Double prevM5Close;

    BaseFeatureSampler(DefaultMultiTimeframeEngine engine, StreamingIndicatorEngine indicators,
                       String version, String rawAndSpec, String source, long maxAgeMs) {
        this.engine = engine;
        this.indicators = indicators;
        this.version = version;
        this.maxAgeMs = maxAgeMs;
        this.identityPrefix = rawAndSpec + "|" + source + "|" + engine.instrumentSpec().symbol()
                + "|M5|" + version + "|";
        engine.setClosedBarListener(b -> {
            lastClosedMs.put(b.timeframe(), b.closeTimeUtcMs());
            if (b.timeframe() == M5) {
                closedM5 = b;
            }
        });
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    void seed(Bar b) {
        engine.seedHistoricalBar(b);
        indicators.seedHistoricalBar(b);
        lastClosedMs.put(b.timeframe(), b.closeTimeUtcMs());
        if (b.timeframe() == M5) {
            prevM5Close = b.close();
        }
    }

    List<WideRow> rows() {
        return List.copyOf(rows);
    }

    void onTick(NormalizedTick tick) {
        ++seq;
        engine.onTick(tick);
        if (closedM5 == null) {
            return;
        }
        Bar b = closedM5;
        closedM5 = null;

        long time = tick.utcTimestampMs();
        var snap = engine.currentSnapshot();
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
        // Capture pre-close key levels strictly BEFORE updating indicators with this closed bar (zero future leakage).
        KeyLevelsSnapshot prevKl = indicators.latestKeyLevels(M5);
        IndicatorSnapshot ind = indicators.onClosedBar(b, halt ? MarketAlpharsix.HALT : m5.alpharsix(), m5.direction());
        OrderFlowBarSnapshot of = indicators.latestOrderFlow(M5);

        boolean isTrend = m5.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND;
        boolean firstHvt = isTrend && !prevM5Trend;
        prevM5Trend = isTrend;

        boolean ready = m5.warmupComplete() && h1.warmupComplete() && ind.warmedUp();
        int m5Dir = m5.direction().sign();
        int h1Dir = h1.direction().sign();
        long h1Close = lastClosedMs.getOrDefault(H1, Long.MIN_VALUE);
        double atr = Math.max(engine.currentBarAtr20(M5), engine.instrumentSpec().priceEpsilon());

        String alpha001Reason = h1Close == Long.MIN_VALUE || !h1.warmupComplete() ? "UNKNOWN_H1"
                : !ready ? "WARMUP"
                : halt ? "HALT"
                : m5Dir == 0 ? "NO_DIRECTION"
                : time - b.closeTimeUtcMs() > maxAgeMs || time - h1Close >= H1.durationMs() ? "STALE"
                : "";

        Double nearestSupport = null;
        Double nearestResistance = null;
        if (prevKl != null && prevKl.confluenceZones() != null) {
            double ref = b.close();
            for (KeyLevelZone zone : prevKl.confluenceZones()) {
                double c = zone.centerPrice();
                if (!Double.isFinite(c)) continue;
                if (c <= ref && (nearestSupport == null || c > nearestSupport)) {
                    nearestSupport = c;
                } else if (c >= ref && (nearestResistance == null || c < nearestResistance)) {
                    nearestResistance = c;
                }
            }
        }

        String rowId = HexFormat.of().formatHex(sha256(
                (identityPrefix + time + "|" + seq).getBytes(StandardCharsets.UTF_8)));

        rows.add(new WideRow(
                rowId,
                tick.symbol(),
                "M5",
                version,
                b.openTimeUtcMs(),
                b.closeTimeUtcMs(),
                time,
                time,
                seq,
                finiteOrZero(tick.spreadPips()),
                halt,
                halt ? nonNull(micro.reasonCode()) : "",
                ready,
                firstHvt,
                alpha001Reason,
                b.open(),
                b.high(),
                b.low(),
                b.close(),
                prevM5Close,
                b.tickCount(),
                atr,
                snap.microAlignmentScore(),
                snap.intradayAlignmentScore(),
                snap.macroAlignmentScore(),
                snap.overallAlignmentScore(),
                micro.alpharsix().name(),
                micro.direction().sign(),
                finiteOrZero(micro.atrRatio()),
                finiteOrZero(micro.volPercentile()),
                finiteOrZero(micro.efficiencyRatio()),
                finiteOrZero(micro.rangePosition()),
                m5.alpharsix().name(),
                m5Dir,
                finiteOrZero(m5.atrRatio()),
                finiteOrZero(m5.volPercentile()),
                finiteOrZero(m5.efficiencyRatio()),
                finiteOrZero(m5.rangePosition()),
                finiteOrZero(m5.adx()),
                finiteOrZero(m5.choppinessIndex()),
                m10.alpharsix().name(),
                m10.direction().sign(),
                ageMs(time, M10),
                m15.alpharsix().name(),
                m15.direction().sign(),
                ageMs(time, M15),
                m30.alpharsix().name(),
                m30.direction().sign(),
                ageMs(time, M30),
                h1.alpharsix().name(),
                h1Dir,
                h1Close,
                ageMs(time, H1),
                finiteOrZero(h1.atrRatio()),
                finiteOrZero(h1.adx()),
                finiteOrZero(h1.rangePosition()),
                h4.alpharsix().name(),
                h4.direction().sign(),
                ageMs(time, H4),
                d1.alpharsix().name(),
                d1.direction().sign(),
                ageMs(time, D1),
                finiteOrZero(ind.ema9()),
                finiteOrZero(ind.ema21()),
                finiteOrZero(ind.ema55()),
                finiteOrZero(ind.ema200()),
                nonNull(ind.emaAlignment()),
                finiteOrZero(ind.macdLine()),
                finiteOrZero(ind.macdSignal()),
                finiteOrZero(ind.macdHist()),
                finiteOrZero(ind.rsi14()),
                finiteOrZero(ind.kdjK()),
                finiteOrZero(ind.kdjD()),
                finiteOrZero(ind.kdjJ()),
                finiteOrZero(ind.bollUpper()),
                finiteOrZero(ind.bollMid()),
                finiteOrZero(ind.bollLower()),
                finiteOrZero(ind.bollWidthPct()),
                ind.bollSqueeze(),
                finiteOrZero(ind.vwap()),
                finiteOrZero(ind.volumeRatio()),
                finiteOrZero(ind.pocPrice()),
                finiteOrZero(ind.vahPrice()),
                finiteOrZero(ind.valPrice()),
                nearestSupport,
                nearestResistance,
                of == null ? null : finiteOrNull(of.barDelta()),
                of == null ? null : finiteOrNull(of.cvd()),
                of == null ? 0.5 : finiteOrZero(of.buyRatio()),
                of == null ? "QUOTE_COUNT" : nonNull(of.sourceMode()),
                m5Dir * h1Dir,
                (finiteOrZero(ind.vwap()) - b.close()) / atr
        ));
        prevM5Close = b.close();
    }

    private Long ageMs(long nowMs, Timeframe tf) {
        Long closed = lastClosedMs.get(tf);
        return closed == null ? null : nowMs - closed;
    }

    private static double finiteOrZero(double v) {
        return Double.isFinite(v) ? v : 0.0;
    }

    private static Double finiteOrNull(double v) {
        return Double.isFinite(v) ? v : null;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
