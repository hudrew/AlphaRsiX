package com.quant.alpharsix.backtest.labeler;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;

/**
 * Post-hoc objective ground-truth labeler for L1 MICRO (180s forward horizon, excluding market-gap boundaries).
 * Operates directly on CompactEvalSeries primitive arrays (zero per-sample allocation).
 */
public final class MicroGroundTruthLabeler {
    private static final int HORIZON_SEC = 180;
    private static final long MAX_BOUNDARY_GAP_MS = 300_000L;

    private MicroGroundTruthLabeler() {}

    public static void label(CompactEvalSeries s, double priceEpsilon) {
        int n = s.size();
        for (int i = 0; i < n; i++) {
            long t0 = s.utcMs(i);
            int targetIdx = s.findFirstAtOrAfter(i, t0 + HORIZON_SEC * 1000L);
            if (targetIdx <= i || targetIdx >= n) {
                s.setTruth(i, null, false);
                continue;
            }
            boolean hasGap = false;
            for (int k = i + 1; k <= targetIdx; k++) {
                if (s.utcMs(k) - s.utcMs(k - 1) > MAX_BOUNDARY_GAP_MS) {
                    hasGap = true;
                    break;
                }
            }
            if (hasGap) {
                s.setTruth(i, null, false);
                continue;
            }

            double atr = Math.max(s.atrBase(i), priceEpsilon);
            double startMid = s.mid(i);
            double endMid = s.mid(targetIdx);
            double netSigned = endMid - startMid;
            double netAbs = Math.abs(netSigned);

            double hi = startMid;
            double lo = startMid;
            double path = 0.0;
            for (int k = i + 1; k <= targetIdx; k++) {
                double m = s.mid(k);
                double h = s.high(k);
                double l = s.low(k);
                if (h > hi) hi = h;
                if (l < lo) lo = l;
                path += Math.abs(m - s.mid(k - 1));
            }
            double totalRange = hi - lo;
            double erFwd = netAbs / Math.max(path, priceEpsilon);

            double mae = netSigned >= 0.0 ? Math.max(0.0, startMid - lo) : Math.max(0.0, hi - startMid);
            double maxFavorable = netSigned >= 0.0 ? Math.max(0.0, hi - startMid) : Math.max(0.0, startMid - lo);
            double retrace = maxFavorable > priceEpsilon ? (maxFavorable - netAbs) / maxFavorable : 0.0;

            MarketAlpharsix truth;
            if (netAbs >= 1.5 * atr && erFwd >= 0.50 && mae < 0.50 * netAbs) {
                truth = MarketAlpharsix.HIGH_VOL_TREND;
            } else if (totalRange >= 1.5 * atr && (netAbs < 0.35 * totalRange || retrace >= 0.70)) {
                truth = MarketAlpharsix.HIGH_VOL_CHOP;
            } else if (totalRange < 0.7 * atr) {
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
