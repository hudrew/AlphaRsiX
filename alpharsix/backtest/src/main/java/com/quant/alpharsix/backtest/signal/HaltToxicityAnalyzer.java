package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.metrics.StatSignificanceCalc;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.model.InstrumentSpec;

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
        if (n < 10) {
            return new HaltToxicityResult(0.0, 0, 0, 0.0);
        }
        double[] spreads = new double[n];
        long haltCount = 0;
        for (int i = 0; i < n; i++) {
            spreads[i] = s.spreadPips(i);
            if (s.predictedAlpharsix(i) == MarketAlpharsix.HALT) {
                haltCount++;
            }
        }
        double p95Spread = StatSignificanceCalc.percentile(spreads, 0.95);
        double toxicSpreadThreshold = Math.max(p95Spread, spec.maxAbsoluteSpreadPips() * 0.90);

        long totalToxic = 0;
        long captured = 0;
        for (int i = 1; i < n; i++) {
            double jump = Math.abs(s.mid(i) - s.mid(i - 1));
            boolean extremeSpread = s.spreadPips(i) >= toxicSpreadThreshold && s.spreadPips(i) > 0.0;
            boolean extremeJump = (s.utcMs(i) - s.utcMs(i - 1) <= 2000L)
                    && s.atrBase(i) > 0.0 && jump >= 1.2 * s.atrBase(i);
            if (extremeSpread || extremeJump) {
                totalToxic++;
                if (s.predictedAlpharsix(i) == MarketAlpharsix.HALT) {
                    captured++;
                }
            }
        }
        double haltShare = (double) haltCount / n;
        double captureRate = totalToxic == 0 ? 0.0 : (double) captured / totalToxic;
        return new HaltToxicityResult(haltShare, totalToxic, captured, captureRate);
    }
}
