package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AI Decision Attribution & Gray-Zone Veto Audit Analyzer (F5).
 * Evaluates historical AiAlpharsixAssessments against forward bar outcomes to measure:
 * - True Veto vs False Veto (did AI save false signals or kill valid trends?)
 * - Agree-with-Quant accuracy
 * - Latency P50/P95, SHA-256 cache hit rate, and estimated Token usage
 */
public final class AiAttributionAnalyzer {

    private AiAttributionAnalyzer() {}

    public record AiAttributionReport(
            int totalAssessments,
            int evaluatedAssessments,
            int agreeCount,
            int agreeCorrectCount,
            double agreeAccuracy,
            int vetoCount,
            int trueVetoCount,
            int falseVetoCount,
            double vetoPrecision,
            int cacheHitCount,
            double cacheHitRate,
            double avgLatencyMs,
            long p95LatencyMs,
            long estimatedTokensUsed,
            Map<String, Integer> byProvider
    ) {}

    public static AiAttributionReport analyze(List<SymbolBacktestPipeline.SymbolRunResult> results) {
        if (results == null || results.isEmpty()) {
            return empty();
        }

        int total = 0;
        int evaluated = 0;
        int agreeCount = 0;
        int agreeCorrect = 0;
        int evalAgrees = 0;
        long uncachedNonMock = 0;
        int vetoCount = 0;
        int trueVeto = 0;
        int falseVeto = 0;
        int cacheHits = 0;
        long latencySum = 0L;
        List<Long> latencies = new ArrayList<>();
        Map<String, Integer> byProvider = new HashMap<>();

        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            if (res == null || res.aiAssessments() == null || res.aiAssessments().isEmpty()) {
                continue;
            }
            Map<Timeframe, List<SymbolBacktestPipeline.BarWithFeatures>> barsByTf = res.barsByTf();

            for (AiAlpharsixAssessment a : res.aiAssessments()) {
                if (a == null) continue;
                total++;
                if (a.fromCache()) cacheHits++;
                latencySum += Math.max(0L, a.latencyMs());
                latencies.add(Math.max(0L, a.latencyMs()));
                String prov = a.provider() == null || a.provider().isBlank() ? "UNKNOWN" : a.provider();
                byProvider.merge(prov, 1, Integer::sum);
                boolean mock = prov.toLowerCase(Locale.ROOT).startsWith("mock");
                if (!mock && !a.fromCache()) uncachedNonMock++;

                if (a.agreeWithQuant()) agreeCount++;
                if (a.vetoRecommended()) vetoCount++;

                // Operational counts above include all calls; outcome metrics require real OOS observations.
                if (mock || a.timeframe() == null || res.oosStartUtcMs() == null) continue;
                Long oosStart = res.oosStartUtcMs().get(a.timeframe());
                if (oosStart == null || a.utcTimestampMs() < oosStart) continue;
                Timeframe barTf = a.timeframe() == Timeframe.MICRO ? Timeframe.M1 : a.timeframe();
                List<SymbolBacktestPipeline.BarWithFeatures> bars = barsByTf != null ? barsByTf.get(barTf) : null;
                if (bars == null || bars.size() < 6) continue;

                int idx = findNearestBarIndex(bars, a.utcTimestampMs(), barTf.durationMs());
                int horizon = (a.timeframe() == Timeframe.MICRO || a.timeframe() == Timeframe.M5) ? 4 : 3;
                if (idx < 0 || idx + horizon >= bars.size()) continue;

                SymbolBacktestPipeline.BarWithFeatures cur = bars.get(idx);
                SymbolBacktestPipeline.BarWithFeatures fut = bars.get(idx + horizon);
                if (cur.bar().closeTimeUtcMs() < oosStart) continue;
                int quantDirSign = cur.direction() != null ? cur.direction().sign() : 0;
                if (quantDirSign == 0) continue;

                evaluated++;
                double fwdMove = (fut.bar().close() - cur.bar().close()) * quantDirSign;
                boolean quantSucceeded = fwdMove > 0.0;
                if (a.agreeWithQuant()) {
                    evalAgrees++;
                    if (quantSucceeded) agreeCorrect++;
                }
                if (a.vetoRecommended()) {
                    if (!quantSucceeded) trueVeto++;
                    else falseVeto++;
                }
            }
        }

        Collections.sort(latencies);
        long p95 = latencies.isEmpty() ? 0L : latencies.get((int) Math.min(latencies.size() - 1, Math.floor(latencies.size() * 0.95)));
        double avgLat = total > 0 ? Math.round(((double) latencySum / total) * 10.0) / 10.0 : 0.0;
        double cacheRate = total > 0 ? round4((double) cacheHits / total) : 0.0;
        int evalVetoes = trueVeto + falseVeto;
        double vetoPrec = evalVetoes > 0 ? round4((double) trueVeto / evalVetoes) : 0.0;
        double agreeAcc = evalAgrees > 0 ? round4((double) agreeCorrect / evalAgrees) : 0.0;
        // Live uncached assessments average ~850 prompt+completion tokens; cached & mock cost 0 remote tokens
        long estTokens = uncachedNonMock * 850L;

        return new AiAttributionReport(
                total, evaluated, agreeCount, agreeCorrect, agreeAcc,
                vetoCount, trueVeto, falseVeto, vetoPrec,
                cacheHits, cacheRate, avgLat, p95, estTokens, byProvider
        );
    }

    private static int findNearestBarIndex(List<SymbolBacktestPipeline.BarWithFeatures> bars, long targetTs, long maxAgeMs) {
        int lo = 0, hi = bars.size() - 1;
        int best = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            long ts = bars.get(mid).bar().closeTimeUtcMs();
            if (ts <= targetTs) {
                best = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best >= 0 && targetTs - bars.get(best).bar().closeTimeUtcMs() <= maxAgeMs ? best : -1;
    }

    private static AiAttributionReport empty() {
        return new AiAttributionReport(0, 0, 0, 0, 0.0, 0, 0, 0, 0.0, 0, 0.0, 0.0, 0L, 0L, Map.of());
    }

    private static double round4(double v) {
        return Double.isFinite(v) ? Math.round(v * 10000.0) / 10000.0 : 0.0;
    }
}
