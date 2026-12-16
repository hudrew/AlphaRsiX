package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.metrics.SessionSlicer;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Dimension 3: Parameter-free standard directional signal probe on CompactEvalSeries.
 */
public final class StandardHorizonSignalProbe {
    private StandardHorizonSignalProbe() {}

    public record SlippageTierStats(
            int trades,
            double winRate,
            double netExpectancyUsd,
            double profitFactor,
            double totalPnlUsd
    ) {}

    public record SignalProbeResult(
            SlippageTierStats fixedZero,
            SlippageTierStats fixedNormal,
            SlippageTierStats fixedStress,
            SlippageTierStats barrierNormal,
            Map<SessionSlicer.UtcSession, SlippageTierStats> sessionNormalStats
    ) {}

    public static SignalProbeResult evaluate(
            CompactEvalSeries s,
            Timeframe tf,
            InstrumentSpec spec,
            boolean applyAiVeto
    ) {
        List<Double> fixedZeroPnls = new ArrayList<>();
        List<Double> fixedNormPnls = new ArrayList<>();
        List<Double> fixedStressPnls = new ArrayList<>();
        List<Double> barrierNormPnls = new ArrayList<>();
        Map<SessionSlicer.UtcSession, List<Double>> sessionPnls = new EnumMap<>(SessionSlicer.UtcSession.class);
        for (SessionSlicer.UtcSession sess : SessionSlicer.UtcSession.values()) sessionPnls.put(sess, new ArrayList<>());

        boolean isMicro = (tf == Timeframe.MICRO);
        int barH = tf.evalHorizonUnits();
        int n = s.size();
        int nextAllowedIdx = 0;

        for (int i = 0; i < n; i++) {
            if (i < nextAllowedIdx) continue;
            if (!s.isValidHorizon(i)) continue;
            if (s.predictedAlpharsix(i) == MarketAlpharsix.HALT || (applyAiVeto && s.isAiVetoed(i))) continue;

            MarketAlpharsix reg = applyAiVeto && s.aiEffectiveAlpharsix(i) != null
                    ? s.aiEffectiveAlpharsix(i)
                    : s.predictedAlpharsix(i);
            MarketDirection predDir = s.predictedDirection(i);
            int tradeDir = 0;
            if (reg == MarketAlpharsix.HIGH_VOL_TREND && predDir != MarketDirection.NEUTRAL) {
                tradeDir = predDir.sign();
            } else if (reg == MarketAlpharsix.HIGH_VOL_CHOP) {
                double pos = s.rangePosition(i);
                if (pos > 0.75) tradeDir = -1;
                else if (pos < 0.25) tradeDir = 1;
            }
            if (tradeDir == 0) continue;

            int endIdx = isMicro ? s.findFirstAtOrAfter(i, s.utcMs(i) + 180_000L) : i + barH;
            if (endIdx <= i || endIdx >= n) continue;

            double curMid = s.mid(i);
            double curSp = s.spreadPips(i);
            double fixedDelta = tradeDir * (s.mid(endIdx) - curMid);

            fixedZeroPnls.add(PnlConverter.netPnlUsd(spec, fixedDelta, curSp, 0.0, curMid));
            double pnlNorm = PnlConverter.netPnlUsd(spec, fixedDelta, curSp, spec.defaultSlippageNormalPips(), curMid);
            fixedNormPnls.add(pnlNorm);
            fixedStressPnls.add(PnlConverter.netPnlUsd(spec, fixedDelta, curSp, spec.defaultSlippageStressPips(), curMid));
            sessionPnls.get(SessionSlicer.classify(s.utcMs(i))).add(pnlNorm);

            double barrierDist = Math.max(1.5 * s.atrBase(i), spec.pipSize());
            double barrierDelta = fixedDelta;
            for (int k = i + 1; k <= endIdx; k++) {
                double fav = tradeDir > 0 ? (s.high(k) - curMid) : (curMid - s.low(k));
                double adv = tradeDir > 0 ? (curMid - s.low(k)) : (s.high(k) - curMid);
                if (adv >= barrierDist) {
                    barrierDelta = -barrierDist;
                    break;
                }
                if (fav >= barrierDist) {
                    barrierDelta = barrierDist;
                    break;
                }
            }
            barrierNormPnls.add(PnlConverter.netPnlUsd(spec, barrierDelta, curSp, spec.defaultSlippageNormalPips(), curMid));
            nextAllowedIdx = endIdx;
        }

        Map<SessionSlicer.UtcSession, SlippageTierStats> sessionStats = new EnumMap<>(SessionSlicer.UtcSession.class);
        for (Map.Entry<SessionSlicer.UtcSession, List<Double>> e : sessionPnls.entrySet()) {
            sessionStats.put(e.getKey(), summarize(e.getValue()));
        }
        return new SignalProbeResult(
                summarize(fixedZeroPnls),
                summarize(fixedNormPnls),
                summarize(fixedStressPnls),
                summarize(barrierNormPnls),
                sessionStats
        );
    }

    public static SlippageTierStats summarize(List<Double> pnls) {
        if (pnls == null || pnls.isEmpty()) {
            return new SlippageTierStats(0, 0.0, 0.0, 0.0, 0.0);
        }
        double total = 0.0, grossWin = 0.0, grossLoss = 0.0;
        int wins = 0;
        for (double p : pnls) {
            total += p;
            if (p > 0.0) { wins++; grossWin += p; }
            else grossLoss += Math.abs(p);
        }
        double pf = grossLoss < 1e-9 ? (grossWin > 0 ? 9.99 : 0.0) : Math.min(9.99, grossWin / grossLoss);
        return new SlippageTierStats(pnls.size(), (double) wins / pnls.size(), total / pnls.size(), pf, total);
    }
}
