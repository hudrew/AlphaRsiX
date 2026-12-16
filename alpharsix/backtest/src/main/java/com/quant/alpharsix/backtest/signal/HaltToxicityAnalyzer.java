package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.util.TreeMap;

/**
 * Evaluates MICRO HALT toxicity avoidance efficiency on CompactEvalSeries.
 */
public final class HaltToxicityAnalyzer {
    private HaltToxicityAnalyzer() {}

    public record HaltToxicityResult(
            double haltTimeShare,
            long totalToxicMoments,
            long capturedToxicMoments,
            double toxicityCaptureRate
    ) {}

    public static HaltToxicityResult analyze(CompactEvalSeries s, InstrumentSpec spec) {
        int n = s.size();
        if (n == 0) return new HaltToxicityResult(0.0, 0, 0, 0.0);
        RollingSpread baseline = new RollingSpread();
        long haltCount = 0, totalToxic = 0, captured = 0;
        int left = 0;
        for (int i = 0; i < n;) {
            long time = s.utcMs(i);
            while (left < i && s.utcMs(left) < time - 3_600_000L) {
                baseline.adjust(s.spreadPips(left++), -1);
            }
            int next = i + 1;
            while (next < n && s.utcMs(next) == time) next++;
            boolean prior = i > 0 && time - s.utcMs(i - 1) <= 2000L;
            boolean alreadyHalted = prior && s.predictedAlpharsix(i - 1) == MarketAlpharsix.HALT;
            boolean toxicAtTime = false;
            for (int k = i; k < next; k++) {
                if (s.predictedAlpharsix(k) == MarketAlpharsix.HALT) haltCount++;
                if (i == 0) continue;
                double spread = s.spreadPips(k);
                boolean spreadToxic = Double.isFinite(spread) && spread > 0.0
                        && spread >= spec.maxAbsoluteSpreadPips() * 0.90 && baseline.atLeastP95(spread);
                double priorAtr = s.atrBase(i - 1);
                boolean jumpToxic = prior && priorAtr > 0.0
                        && Math.abs(s.mid(k) - s.mid(i - 1)) >= 1.2 * priorAtr;
                toxicAtTime |= spreadToxic || jumpToxic;
            }
            if (toxicAtTime) {
                totalToxic++;
                if (alreadyHalted) captured++;
            }
            for (; i < next; i++) baseline.adjust(s.spreadPips(i), 1);
        }
        return new HaltToxicityResult((double) haltCount / n, totalToxic, captured,
                totalToxic == 0 ? 0.0 : (double) captured / totalToxic);
    }

    private static final class RollingSpread {
        private final TreeMap<Double, Integer> counts = new TreeMap<>();
        private int size;

        void adjust(double spread, int change) {
            if (!Double.isFinite(spread) || spread < 0) return;
            counts.compute(spread, (key, count) -> {
                int next = (count == null ? 0 : count) + change;
                return next == 0 ? null : next;
            });
            size += change;
        }

        boolean atLeastP95(double spread) {
            // At least the nearest-rank p95 iff at most n - ceil(.95*n) samples exceed the quote.
            if (size == 0) return false;
            int allowedAbove = size / 20;
            int above = 0;
            for (int count : counts.tailMap(spread, false).values()) {
                above += count;
                if (above > allowedAbove) return false;
            }
            return true;
        }
    }
}
