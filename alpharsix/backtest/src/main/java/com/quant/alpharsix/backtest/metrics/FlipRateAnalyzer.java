package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;

/**
 * Computes non-HALT alpharsix flip rate:
 * - MICRO: flips per active hour
 * - M5 ~ D1: flips per 10 bars
 */
public final class FlipRateAnalyzer {
    private FlipRateAnalyzer() {}

    public static double computeFlipRate(CompactEvalSeries s, Timeframe tf) {
        int n = s.size();
        if (n < 2) {
            return 0.0;
        }
        int nonHaltFlips = 0;
        MarketAlpharsix prev = null;
        long activeSpanMs = 0L;
        long maxStepMs = Math.max(300_000L, tf.durationMs() * 2L);
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                long dt = s.utcMs(i) - s.utcMs(i - 1);
                if (dt > 0 && dt <= maxStepMs) {
                    activeSpanMs += dt;
                }
            }
            MarketAlpharsix pred = s.predictedAlpharsix(i);
            if (pred == null || pred == MarketAlpharsix.HALT) {
                continue;
            }
            if (prev != null && prev != pred) {
                nonHaltFlips++;
            }
            prev = pred;
        }
        if (tf == Timeframe.MICRO) {
            double hours = Math.max(activeSpanMs / 3_600_000.0, 1.0 / 60.0);
            return nonHaltFlips / hours;
        }
        return (nonHaltFlips * 10.0) / Math.max(1, n);
    }
}
