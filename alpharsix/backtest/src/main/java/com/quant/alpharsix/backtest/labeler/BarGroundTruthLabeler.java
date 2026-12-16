package com.quant.alpharsix.backtest.labeler;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;

/**
 * Post-hoc objective ground-truth labeler for L2/L3 Bar timeframes (M5 ~ D1, forward H bars).
 */
public final class BarGroundTruthLabeler {
    private BarGroundTruthLabeler() {}

    public static void label(CompactEvalSeries s, Timeframe tf, double priceEpsilon) {
        int h = tf.evalHorizonUnits();
        long maxBarGapMs = Math.max(tf.durationMs() * 6L, 24L * 3600_000L);
        int n = s.size();

        for (int i = 0; i < n; i++) {
            if (i + h >= n) {
                s.setTruth(i, null, false);
                continue;
            }
            boolean hasWeekendGap = false;
            for (int k = i + 1; k <= i + h; k++) {
                if (s.utcMs(k) - s.utcMs(k - 1) > maxBarGapMs) {
                    hasWeekendGap = true;
                    break;
                }
            }
            if (hasWeekendGap) {
                s.setTruth(i, null, false);
                continue;
            }

            double atr = Math.max(s.atrBase(i), priceEpsilon);
            double startClose = s.mid(i);
            double endClose = s.mid(i + h);
            double netSigned = endClose - startClose;
            double netAbs = Math.abs(netSigned);

            double hi = startClose;
            double lo = startClose;
            double path = 0.0;
            for (int k = i + 1; k <= i + h; k++) {
                if (s.high(k) > hi) hi = s.high(k);
                if (s.low(k) < lo) lo = s.low(k);
                path += Math.abs(s.mid(k) - s.mid(k - 1));
            }
            double totalRange = hi - lo;
            double erFwd = netAbs / Math.max(path, priceEpsilon);
            double mae = netSigned >= 0.0 ? Math.max(0.0, startClose - lo) : Math.max(0.0, hi - startClose);
            double mfe = netSigned >= 0.0 ? Math.max(0.0, hi - startClose) : Math.max(0.0, startClose - lo);
            double retrace = mfe > priceEpsilon ? (mfe - netAbs) / mfe : 0.0;

            MarketAlpharsix truth;
            if (netAbs >= 1.5 * atr && erFwd >= 0.55 && mae < 0.50 * netAbs) {
                truth = MarketAlpharsix.HIGH_VOL_TREND;
            } else if (totalRange >= 1.8 * atr && (netAbs < 0.35 * totalRange || retrace >= 0.70)) {
                truth = MarketAlpharsix.HIGH_VOL_CHOP;
            } else if (totalRange < 0.9 * atr) {
                truth = MarketAlpharsix.LOW_VOL_RANGE;
            } else {
                truth = MarketAlpharsix.NORMAL_MOMENTUM;
            }
            MarketDirection direction = truth != MarketAlpharsix.HIGH_VOL_TREND ? MarketDirection.NEUTRAL
                    : netSigned > 0 ? MarketDirection.BULLISH : MarketDirection.BEARISH;
            s.setTruth(i, truth, direction, true);
        }
    }
}
