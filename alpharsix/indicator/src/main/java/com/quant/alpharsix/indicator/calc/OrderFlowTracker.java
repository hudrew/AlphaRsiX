package com.quant.alpharsix.indicator.calc;

import com.quant.alpharsix.common.model.TradingSession;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.OrderFlowBarSnapshot;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.util.Arrays;
import java.util.Locale;

/**
 * Strictly causal dual-mode approximate Order Flow (Delta / session CVD) and Capital Bomb detector.
 * Pure Java 25, zero external IO.
 *
 * Dual-mode adaptive design:
 *  - Mode 1 (EXCHANGE_VOL / TICK_PROXY): when bars carry real or varying tick volume, uses volume-weighted
 *    close-position buy/sell split and volume+range shock for capital bombs.
 *  - Mode 2 (BAR_PROXY): when free FX feeds synthesize flat tick counts (e.g. constant 10 ticks/min),
 *    automatically degrades to dimensionless ATR-normalized range pressure so CVD and Price-Impulse Bombs
 *    remain sensitive and informative in both live and historical replay modes.
 */
public final class OrderFlowTracker {
    private final TradingSession session;
    private static final int WIN = 20;

    private final String symbol;
    private final Timeframe timeframe;
    private final double priceEpsilon;
    private final boolean hasExchangeVol;
    private final IndicatorConfig.OrderFlowConfig cfg;

    private final double[] rangeBuf = new double[WIN];
    private final double[] rawVolBuf = new double[WIN];
    private int head = 0;
    private int size = 0;
    private double rawVolSum = 0.0;

    private long currDayIdx = Long.MIN_VALUE;
    private double sessionCvd = 0.0;
    private long barCount = 0L;

    private OrderFlowBarSnapshot latestSnapshot;

    public OrderFlowTracker(
            String symbol,
            Timeframe timeframe,
            double priceEpsilon,
            boolean hasExchangeVol,
            IndicatorConfig.OrderFlowConfig cfg
    ) {
        this(symbol, timeframe, priceEpsilon, hasExchangeVol, cfg, TradingSession.LEGACY_INDICATOR_V1);
    }

    public OrderFlowTracker(String symbol,
            Timeframe timeframe,
            double priceEpsilon,
            boolean hasExchangeVol,
            IndicatorConfig.OrderFlowConfig cfg, TradingSession session) {
        this.session = session;
        this.symbol = symbol;
        this.timeframe = timeframe;
        this.priceEpsilon = Math.max(priceEpsilon, 1e-9);
        this.hasExchangeVol = hasExchangeVol;
        this.cfg = cfg != null ? cfg : new IndicatorConfig.OrderFlowConfig();
    }

    public OrderFlowBarSnapshot onClosedBar(Bar bar) {
        if (!cfg.isEnabled() || bar == null) {
            return latestSnapshot;
        }
        double o = bar.open();
        double h = bar.high();
        double l = bar.low();
        double c = bar.close();
        boolean flatBar = h - l < priceEpsilon;
        double range = Math.max(h - l, priceEpsilon);
        double body = Math.abs(c - o);
        double bodyRatio = Math.min(1.0, body / range);
        double upperWickRatio = Math.max(0.0, h - Math.max(o, c)) / range;
        double lowerWickRatio = Math.max(0.0, Math.min(o, c) - l) / range;
        double rawVol = Math.max(0.0, (double) bar.tickCount());

        barCount++;

        // Reset session CVD on session change
        long dayIdx = session.barDay(bar.closeTimeUtcMs());
        if (currDayIdx != dayIdx) {
            currDayIdx = dayIdx;
            sessionCvd = 0.0;
        }

        // Compute causal baselines BEFORE pushing current bar (or inclusive on initial bars)
        double medianRange = size >= 5 ? medianOf(rangeBuf, size) : range;
        medianRange = Math.max(medianRange, priceEpsilon);
        double avgRawVol = size >= 5 ? (rawVolSum / size) : Math.max(rawVol, 1.0);
        boolean flatVolume = isVolumeFlat(rawVolBuf, size, rawVol);

        // Update rolling buffers
        if (size == WIN) {
            rawVolSum -= rawVolBuf[head];
        } else {
            size++;
        }
        rangeBuf[head] = range;
        rawVolBuf[head] = rawVol;
        rawVolSum += rawVol;
        head = (head + 1) % WIN;

        // Dual-mode source determination
        String sourceMode;
        double effectiveVol;
        if (flatVolume || rawVol <= 0.0) {
            sourceMode = "BAR_PROXY";
            // Dimensionless impulse activity proxy (1.0 = typical bar, >2.0 = high energy bar)
            effectiveVol = (range / medianRange) * 100.0;
        } else {
            sourceMode = hasExchangeVol ? "EXCHANGE_VOL" : "TICK_PROXY";
            effectiveVol = rawVol;
        }

        // Causal intrabar buy/sell ratio combining close location + directional body + wick rejection
        double closePos = flatBar ? 0.5 : Math.max(0.0, Math.min(1.0, (c - l) / range));
        double bodyDir = c >= o ? (0.5 + 0.5 * bodyRatio) : (0.5 - 0.5 * bodyRatio);
        double buyRatio = flatBar ? 0.5 : Math.max(0.02, Math.min(0.98, 0.55 * closePos + 0.45 * bodyDir));

        double buyVol = effectiveVol * buyRatio;
        double sellVol = effectiveVol * (1.0 - buyRatio);
        double barDelta = buyVol - sellVol;
        sessionCvd += barDelta;

        // Capital Bomb / Liquidity Absorption anomaly detection (warmed up after 15 bars)
        String bombDir = "NONE";
        double bombIntensity = 0.0;
        String bombReason = "";

        if (!flatBar && barCount >= 15) {
            double rangeRatio = range / medianRange;
            double volRatio = flatVolume ? rangeRatio : (rawVol / Math.max(avgRawVol, 1e-6));

            boolean volTriggered = flatVolume
                    ? (rangeRatio >= cfg.getBombRangeAtrRatio())
                    : (volRatio >= cfg.getBombVolumeRatio() && rangeRatio >= cfg.getBombRangeAtrRatio() * 0.85)
                      || (rangeRatio >= cfg.getBombRangeAtrRatio() * 1.25 && volRatio >= cfg.getBombVolumeRatio() * 0.75);

            if (volTriggered) {
                if (lowerWickRatio >= cfg.getAbsorptionWickRatio() && closePos >= 0.55) {
                    bombDir = "BULLISH";
                    bombIntensity = Math.min(5.0, Math.max(rangeRatio, volRatio));
                    bombReason = String.format(Locale.US, "下影扫损强吸收 (波幅%.1fx, 下影%.0f%%)", rangeRatio, lowerWickRatio * 100.0);
                } else if (upperWickRatio >= cfg.getAbsorptionWickRatio() && closePos <= 0.45) {
                    bombDir = "BEARISH";
                    bombIntensity = Math.min(5.0, Math.max(rangeRatio, volRatio));
                    bombReason = String.format(Locale.US, "上影扫损强派发 (波幅%.1fx, 上影%.0f%%)", rangeRatio, upperWickRatio * 100.0);
                } else if (bodyRatio >= cfg.getBombMinBodyRatio()) {
                    bombDir = c >= o ? "BULLISH" : "BEARISH";
                    bombIntensity = Math.min(5.0, Math.max(rangeRatio, volRatio));
                    bombReason = flatVolume
                            ? String.format(Locale.US, "价格动能炸弹 (波幅%.1fx中位ATR, 实体%.0f%%)", rangeRatio, bodyRatio * 100.0)
                            : String.format(Locale.US, "资金放量炸弹 (量比%.1fx, 波幅%.1fx, 买占比%.0f%%)", volRatio, rangeRatio, buyRatio * 100.0);
                }
            }
        }

        this.latestSnapshot = new OrderFlowBarSnapshot(
                symbol,
                timeframe,
                bar.closeTimeUtcMs(),
                sourceMode,
                buyVol,
                sellVol,
                barDelta,
                sessionCvd,
                buyRatio,
                bombDir,
                bombIntensity,
                bombReason
        );
        return this.latestSnapshot;
    }

    public OrderFlowBarSnapshot latestSnapshot() {
        return latestSnapshot;
    }

    private static boolean isVolumeFlat(double[] buf, int count, double currVol) {
        if (count < 5) {
            return currVol <= 0.0;
        }
        double min = currVol;
        double max = currVol;
        for (int i = 0; i < count; i++) {
            double v = buf[i];
            if (v < min) min = v;
            if (v > max) max = v;
        }
        return (max - min) <= Math.max(1e-6, max * 0.02);
    }

    private static double medianOf(double[] buf, int count) {
        if (count <= 0) {
            return 1e-6;
        }
        double[] copy = Arrays.copyOf(buf, count);
        Arrays.sort(copy);
        int mid = count / 2;
        return (count % 2 == 1) ? copy[mid] : 0.5 * (copy[mid - 1] + copy[mid]);
    }
}
