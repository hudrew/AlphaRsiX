package com.quant.alpharsix.engine.feature;

import com.quant.alpharsix.engine.buffer.RollingMedianWindow;

/**
 * Robust volatility expansion ratio calculator for MICRO (L1):
 * - ATR_base = max(Median_60(TR_M1), alphaFloor * ATR_H1(20) / sqrt(60), priceEpsilon)
 * - R_ATR = live ATR_M1(5) / ATR_base
 * - R_micro = Range_30s / max(Median_30m(Range_30s), 0.5 * ATR_base / sqrt(2), priceEpsilon)
 * - volPercentile: percentile rank of live ATR_M1(5) over 24h (1440 M1 bars)
 */
public final class VolatilityRatioCalc {
    private static final double SQRT_60 = Math.sqrt(60.0);
    private static final double SQRT_2 = Math.sqrt(2.0);

    private final double priceEpsilon;
    private final double h1AtrFloorAlpha;

    // 60 closed M1 TR median (preserved across short-window reset)
    private final RollingMedianWindow m1TrMedian60 = new RollingMedianWindow(60);
    // Last 5 closed M1 TR ring for live ATR_M1(5)
    private final double[] lastClosedM1Tr = new double[5];
    private int tr5Head = 0;
    private int tr5Size = 0;

    // 24h (1440 M1 bars) rolling window of ATR_M1(5) for volPercentile
    private final RollingMedianWindow m1Atr5Window30m = new RollingMedianWindow(30);
    private final RollingMedianWindow m1Atr5Window24h = new RollingMedianWindow(1440);

    private double prevClosedM1Close = Double.NaN;
    private long closedM1BarsCount = 0L;

    public VolatilityRatioCalc(double priceEpsilon, double h1AtrFloorAlpha) {
        this.priceEpsilon = priceEpsilon;
        this.h1AtrFloorAlpha = h1AtrFloorAlpha;
    }

    public void onClosedM1Bar(double high, double low, double close) {
        double tr;
        if (Double.isNaN(prevClosedM1Close) || prevClosedM1Close <= 0.0) {
            tr = high - low;
        } else {
            double hl = high - low;
            double hc = Math.abs(high - prevClosedM1Close);
            double lc = Math.abs(low - prevClosedM1Close);
            tr = Math.max(hl, Math.max(hc, lc));
        }
        prevClosedM1Close = close;
        closedM1BarsCount++;

        m1TrMedian60.add(tr);
        lastClosedM1Tr[tr5Head] = tr;
        tr5Head = (tr5Head + 1) % 5;
        if (tr5Size < 5) {
            tr5Size++;
        }

        double atr5Closed = meanClosedLast5();
        m1Atr5Window30m.add(atr5Closed);
        m1Atr5Window24h.add(atr5Closed);
    }

    private double meanClosedLast5() {
        if (tr5Size == 0) {
            return priceEpsilon;
        }
        double sum = 0.0;
        for (int i = 0; i < tr5Size; i++) {
            sum += lastClosedM1Tr[i];
        }
        return sum / tr5Size;
    }

    /**
     * Live ATR_M1(5) blending last 4 closed M1 TRs and current provisional M1 TR.
     */
    public double computeLiveAtrM1_5(double provisionalM1Tr) {
        if (tr5Size == 0) {
            return Math.max(provisionalM1Tr, priceEpsilon);
        }
        int takeClosed = Math.min(4, tr5Size);
        double sum = Math.max(provisionalM1Tr, 0.0);
        for (int i = 0; i < takeClosed; i++) {
            int idx = (tr5Head - 1 - i + 5) % 5;
            sum += lastClosedM1Tr[idx];
        }
        return sum / (takeClosed + 1);
    }

    /** Blend continuously from completed ATR to the provisional ATR over the minute. */
    public double computeLiveAtrM1_5(double provisionalM1Tr, long utcMs) {
        double weight = Math.floorMod(utcMs, 60_000L) / 60_000.0;
        double closed = meanClosedLast5();
        return closed + weight * (computeLiveAtrM1_5(provisionalM1Tr) - closed);
    }

    /**
     * Robust baseline ATR_base with H1 scaled floor.
     */
    public double computeAtrBase(double h1Atr20, boolean h1WarmedUp) {
        double med60 = m1TrMedian60.size() > 0 ? m1TrMedian60.median() : 0.0;
        double h1Floor = (h1WarmedUp && Double.isFinite(h1Atr20) && h1Atr20 > 0.0)
                ? h1AtrFloorAlpha * (h1Atr20 / SQRT_60)
                : 0.0;
        return Math.max(Math.max(med60, h1Floor), priceEpsilon);
    }

    public double computeAtrRatio(double provisionalM1Tr, double h1Atr20, boolean h1WarmedUp) {
        double atrBase = computeAtrBase(h1Atr20, h1WarmedUp);
        double liveAtr5 = computeLiveAtrM1_5(provisionalM1Tr);
        return liveAtr5 / atrBase;
    }

    public double computeMicroRatio(double range30s, double medianRange30s30m, double atrBase) {
        double floor = 0.5 * atrBase / SQRT_2;
        double denom = Math.max(Math.max(medianRange30s30m, floor), priceEpsilon);
        return range30s / denom;
    }

    public double computeVolPercentile(double liveAtr5) {
        // Use the immediately preceding session conditions when the local window is complete.
        if (m1Atr5Window30m.size() == 30) return m1Atr5Window30m.percentileRank(liveAtr5);
        if (m1Atr5Window24h.size() < 10) {
            return 0.5;
        }
        return m1Atr5Window24h.percentileRank(liveAtr5);
    }

    public double prevClosedM1Close() {
        return prevClosedM1Close;
    }

    public long closedM1BarsCount() {
        return closedM1BarsCount;
    }
}
