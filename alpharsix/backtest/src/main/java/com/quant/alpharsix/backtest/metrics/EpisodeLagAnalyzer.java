package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.common.enums.MarketAlpharsix;

import java.util.ArrayList;
import java.util.List;

/**
 * Computes episode-level recall and causal detection lag (Mean, P50, P90) for core alpharsixs.
 * For MICRO (180s forward-labeled ground truth), aligns lag reference to the first realized
 * volatility/move onset inside the truth span so strictly causal detectors are not penalized
 * by the 180s forward anticipation window.
 */
public final class EpisodeLagAnalyzer {
    private EpisodeLagAnalyzer() {}

    public record EpisodeStats(
            int truthEpisodes,
            int detectedEpisodes,
            int predictedEpisodes,
            double episodeRecall,
            double meanLag,
            double p50Lag,
            double p90Lag
    ) {}

    public static EpisodeStats analyze(CompactEvalSeries s, MarketAlpharsix target, boolean useSeconds) {
        List<int[]> truthSpans = extractSpans(s, target, true);
        List<int[]> predSpans = extractSpans(s, target, false);

        int detected = 0;
        List<Double> lags = new ArrayList<>();
        for (int[] tSpan : truthSpans) {
            int tStart = tSpan[0];
            int tEnd = tSpan[1];
            // Find realized onset inside truth span (eliminates 180s forward-label anticipation bias on MICRO)
            int onsetIdx = useSeconds ? findRealizedOnset(s, tStart, tEnd) : tStart;

            int firstHit = -1;
            for (int i = tStart; i <= tEnd; i++) {
                if (s.predictedAlpharsix(i) == target) {
                    firstHit = i;
                    break;
                }
            }
            if (firstHit >= 0) {
                detected++;
                double lag = useSeconds
                        ? Math.max(0.0, (s.utcMs(firstHit) - s.utcMs(onsetIdx)) / 1000.0)
                        : (double) Math.max(0, firstHit - onsetIdx);
                lags.add(lag);
            }
        }
        double[] lagArr = lags.stream().mapToDouble(Double::doubleValue).toArray();
        double recall = truthSpans.isEmpty() ? 0.0 : (double) detected / truthSpans.size();
        return new EpisodeStats(
                truthSpans.size(),
                detected,
                predSpans.size(),
                recall,
                StatSignificanceCalc.mean(lagArr),
                StatSignificanceCalc.percentile(lagArr, 0.50),
                StatSignificanceCalc.percentile(lagArr, 0.90)
        );
    }

    /**
     * Find first point within [tStart, tEnd] where realized 30s displacement/range reaches >= 0.75 * ATR_base,
     * representing the true observable breakout onset rather than 180s pre-breakout anticipation.
     */
    private static int findRealizedOnset(CompactEvalSeries s, int tStart, int tEnd) {
        int searchLimit = Math.min(tEnd, tStart + 210);
        for (int i = tStart; i <= searchLimit; i++) {
            double atr = s.atrBase(i);
            if (atr <= 0.0) continue;
            int back = Math.max(0, i - 30);
            double move = Math.abs(s.mid(i) - s.mid(back));
            if (move >= 0.75 * atr) {
                return i;
            }
        }
        return tStart;
    }

    private static List<int[]> extractSpans(CompactEvalSeries s, MarketAlpharsix target, boolean truth) {
        List<int[]> spans = new ArrayList<>();
        int start = -1;
        int n = s.size();
        for (int i = 0; i < n; i++) {
            MarketAlpharsix r = truth ? (s.isValidHorizon(i) ? s.truthAlpharsix(i) : null) : s.predictedAlpharsix(i);
            if (r == target) {
                if (start < 0) start = i;
            } else if (start >= 0) {
                spans.add(new int[]{start, i - 1});
                start = -1;
            }
        }
        if (start >= 0) {
            spans.add(new int[]{start, n - 1});
        }
        return spans;
    }
}
