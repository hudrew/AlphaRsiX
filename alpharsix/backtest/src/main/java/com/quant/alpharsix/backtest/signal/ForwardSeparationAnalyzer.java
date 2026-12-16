package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.metrics.StatSignificanceCalc;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Dimension 2: Conditional Forward Feature Separation Analyzer (operates on CompactEvalSeries).
 */
public final class ForwardSeparationAnalyzer {
    private ForwardSeparationAnalyzer() {}

    public record SeparationResult(
            Map<MarketAlpharsix, Double> meanForwardVolAtr,
            double volHighVsRangePValue,
            double volHighVsRangeCohenD,
            boolean volHierarchyOrdered,
            double trendMeanFwdReturnAtr,
            double chopMeanFwdReturnAtr,
            double deltaTcAtr,
            double deltaTcPValue,
            double deltaTcCohenD,
            double trendMfeMaeRatio,
            double trendVarianceRatio,
            double chopVarianceRatio,
            double alignedWithH1ReturnAtr,
            double alignedWithH1WinRate,
            double conflictWithH1ReturnAtr,
            double conflictWithH1WinRate,
            int alignedWithH1Samples,
            int conflictWithH1Samples,
            int trendReturnSamples,
            int chopReturnSamples
    ) {}

    public static SeparationResult analyze(CompactEvalSeries s, Timeframe tf, double priceEpsilon) {
        int n = s.size();
        Map<MarketAlpharsix, List<Double>> volByAlpharsix = new EnumMap<>(MarketAlpharsix.class);
        for (MarketAlpharsix r : MarketAlpharsix.values()) volByAlpharsix.put(r, new ArrayList<>());

        List<Double> trendFwd = new ArrayList<>();
        List<Double> chopFwd = new ArrayList<>();
        List<Double> trendMfe = new ArrayList<>();
        List<Double> trendMae = new ArrayList<>();
        List<Double> trendVrNum = new ArrayList<>();
        List<Double> trendVrDen = new ArrayList<>();
        List<Double> chopVrNum = new ArrayList<>();
        List<Double> chopVrDen = new ArrayList<>();

        List<Double> alignedRet = new ArrayList<>();
        List<Double> conflictRet = new ArrayList<>();

        boolean isMicro = (tf == Timeframe.MICRO);
        int barH = tf.evalHorizonUnits();

        for (int i = 0; i < n; i++) {
            if (!s.isValidHorizon(i)) continue;

            int endIdx = isMicro ? s.findFirstAtOrAfter(i, s.utcMs(i) + 180_000L) : i + barH;
            if (endIdx <= i || endIdx >= n) continue;

            double atr = Math.max(s.atrBase(i), priceEpsilon);
            double startMid = s.mid(i);
            double endMid = s.mid(endIdx);

            double hi = startMid;
            double lo = startMid;
            double sumStepSq = 0.0;
            int stepCount = 0;
            for (int k = i + 1; k <= endIdx; k++) {
                if (s.high(k) > hi) hi = s.high(k);
                if (s.low(k) < lo) lo = s.low(k);
                double step = s.mid(k) - s.mid(k - 1);
                sumStepSq += step * step;
                stepCount++;
            }
            double volAtr = (hi - lo) / atr;
            MarketAlpharsix pred = s.predictedAlpharsix(i);
            if (pred != null) {
                volByAlpharsix.get(pred).add(volAtr);
            }

            double netSigned = endMid - startMid;
            MarketDirection predDir = s.predictedDirection(i);
            if (pred == MarketAlpharsix.HIGH_VOL_TREND && predDir != MarketDirection.NEUTRAL) {
                int dEval = predDir.sign();
                double rFwd = dEval * (netSigned / atr);
                trendFwd.add(rFwd);
                double mfe = dEval > 0 ? Math.max(0.0, hi - startMid) : Math.max(0.0, startMid - lo);
                double mae = dEval > 0 ? Math.max(0.0, startMid - lo) : Math.max(0.0, hi - startMid);
                trendMfe.add(mfe / atr);
                trendMae.add(mae / atr);
                if (stepCount > 1 && sumStepSq > 1e-12) {
                    trendVrNum.add(netSigned * netSigned);
                    trendVrDen.add(sumStepSq);
                }
                MarketDirection h1Dir = s.h1Direction(i);
                if (h1Dir != MarketDirection.NEUTRAL) {
                    if (h1Dir == predDir) alignedRet.add(rFwd);
                    else conflictRet.add(rFwd);
                }
            } else if (pred == MarketAlpharsix.HIGH_VOL_CHOP) {
                double pos = s.rangePosition(i);
                int dExt = 0;
                if (pos > 0.75) dExt = 1;
                else if (pos < 0.25) dExt = -1;
                if (dExt != 0) {
                    double rFwd = dExt * (netSigned / atr);
                    chopFwd.add(rFwd);
                    if (stepCount > 1 && sumStepSq > 1e-12) {
                        chopVrNum.add(netSigned * netSigned);
                        chopVrDen.add(sumStepSq);
                    }
                }
            }
        }

        Map<MarketAlpharsix, Double> meanVol = new EnumMap<>(MarketAlpharsix.class);
        for (MarketAlpharsix r : MarketAlpharsix.values()) {
            meanVol.put(r, StatSignificanceCalc.mean(toArray(volByAlpharsix.get(r))));
        }

        List<Double> highVolCombined = new ArrayList<>();
        highVolCombined.addAll(volByAlpharsix.get(MarketAlpharsix.HIGH_VOL_TREND));
        highVolCombined.addAll(volByAlpharsix.get(MarketAlpharsix.HIGH_VOL_CHOP));
        StatSignificanceCalc.TwoSampleTest volTest = StatSignificanceCalc.welchTTest(
                toArray(highVolCombined), toArray(volByAlpharsix.get(MarketAlpharsix.LOW_VOL_RANGE))
        );
        boolean ordered = orderedVolatility(meanVol, volByAlpharsix);

        StatSignificanceCalc.TwoSampleTest tcTest = StatSignificanceCalc.welchTTest(toArray(trendFwd), toArray(chopFwd));
        double meanMfe = StatSignificanceCalc.mean(toArray(trendMfe));
        double meanMae = StatSignificanceCalc.mean(toArray(trendMae));
        double mfeMaeRatio = meanMae > 1e-9 ? meanMfe / meanMae : 0.0;

        return new SeparationResult(
                meanVol,
                volTest.pValue(),
                volTest.cohenD(),
                ordered,
                tcTest.meanA(),
                tcTest.meanB(),
                tcTest.diff(),
                tcTest.pValue(),
                tcTest.cohenD(),
                mfeMaeRatio,
                ratioOfSums(trendVrNum, trendVrDen),
                ratioOfSums(chopVrNum, chopVrDen),
                StatSignificanceCalc.mean(toArray(alignedRet)),
                winRate(alignedRet),
                StatSignificanceCalc.mean(toArray(conflictRet)),
                winRate(conflictRet),
                alignedRet.size(),
                conflictRet.size(),
                trendFwd.size(),
                chopFwd.size()
        );
    }

    static boolean orderedVolatility(Map<MarketAlpharsix, Double> means,
                                     Map<MarketAlpharsix, List<Double>> buckets) {
        return notBelow(means, buckets, MarketAlpharsix.HIGH_VOL_TREND, MarketAlpharsix.NORMAL_MOMENTUM)
                && notBelow(means, buckets, MarketAlpharsix.HIGH_VOL_CHOP, MarketAlpharsix.NORMAL_MOMENTUM)
                && notBelow(means, buckets, MarketAlpharsix.NORMAL_MOMENTUM, MarketAlpharsix.LOW_VOL_RANGE)
                && notBelow(means, buckets, MarketAlpharsix.HIGH_VOL_TREND, MarketAlpharsix.LOW_VOL_RANGE)
                && notBelow(means, buckets, MarketAlpharsix.HIGH_VOL_CHOP, MarketAlpharsix.LOW_VOL_RANGE);
    }

    private static boolean notBelow(Map<MarketAlpharsix, Double> means, Map<MarketAlpharsix, List<Double>> buckets,
                                    MarketAlpharsix higher, MarketAlpharsix lower) {
        return buckets.get(higher).isEmpty() || buckets.get(lower).isEmpty() || means.get(higher) >= means.get(lower);
    }

    private static double[] toArray(List<Double> list) {
        double[] arr = new double[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private static double ratioOfSums(List<Double> num, List<Double> den) {
        if (num.isEmpty()) return 1.0;
        double sn = 0.0, sd = 0.0;
        for (int i = 0; i < num.size(); i++) { sn += num.get(i); sd += den.get(i); }
        return sd > 1e-12 ? sn / sd : 1.0;
    }

    private static double winRate(List<Double> rets) {
        if (rets.isEmpty()) return 0.0;
        long w = rets.stream().filter(r -> r > 0.0).count();
        return (double) w / rets.size();
    }
}
