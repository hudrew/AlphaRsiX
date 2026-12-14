package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.ai.rag.HistoricalPatternMemoryStore;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Strictly zero-leakage In-Sample (IS) empirical RAG archetype builder (F5).
 * Reads ONLY bars whose forward evaluation window completes strictly BEFORE oosStartUtcMs,
 * computes dimensionless feature centroids & empirical continuation/reversion win rates,
 * and persists them to output/rag_archetypes_is.json for HistoricalPatternMemoryStore.
 */
public final class EmpiricalRagBuilder {
    private static final int MIN_BUCKET_SAMPLES = 4;

    private EmpiricalRagBuilder() {}

    public static List<HistoricalPatternMemoryStore.PatternArchetype> buildFromInSample(
            List<SymbolBacktestPipeline.SymbolRunResult> results
    ) {
        if (results == null || results.isEmpty()) {
            return List.of();
        }
        Map<String, CentroidAccum> buckets = new LinkedHashMap<>();

        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            if (res == null || res.barsByTf() == null) continue;
            Map<Timeframe, Long> oosStarts = res.oosStartUtcMs() != null ? res.oosStartUtcMs() : Map.of();

            for (Timeframe tf : List.of(Timeframe.M5, Timeframe.M15, Timeframe.M30, Timeframe.H1)) {
                List<SymbolBacktestPipeline.BarWithFeatures> bars = res.barsByTf().get(tf);
                if (bars == null || bars.size() < 12) continue;
                long oosStart = oosStarts.getOrDefault(tf, Long.MAX_VALUE);
                if (oosStart == Long.MAX_VALUE) {
                    // Fallback: strictly restrict to first 66% of bars if oosStart wasn't recorded
                    int cutoffIdx = (int) Math.floor(bars.size() * 0.66);
                    if (cutoffIdx <= 4 || cutoffIdx >= bars.size()) continue;
                    oosStart = bars.get(cutoffIdx).bar().closeTimeUtcMs();
                }

                int horizon = (tf == Timeframe.M5) ? 3 : 4;
                for (int i = 0; i + horizon < bars.size(); i++) {
                    SymbolBacktestPipeline.BarWithFeatures cur = bars.get(i);
                    SymbolBacktestPipeline.BarWithFeatures fut = bars.get(i + horizon);
                    // Zero future leakage guard: both current bar and forward horizon bar MUST stay strictly inside IS
                    if (fut.bar().closeTimeUtcMs() >= oosStart) {
                        break;
                    }
                    if (cur.alpharsix() == MarketAlpharsix.HALT) continue;

                    double entry = cur.bar().close();
                    double exit = fut.bar().close();
                    if (!Double.isFinite(entry) || !Double.isFinite(exit) || entry <= 0.0) continue;

                    int dirSign = effectiveDirectionSign(cur);
                    boolean contWin = dirSign != 0
                            ? ((exit - entry) * dirSign > 0.0)
                            : Math.abs(exit - entry) > cur.bar().range() * 0.5;

                    String session = utcSessionBucket(cur.bar().closeTimeUtcMs());
                    String bucketKey = cur.alpharsix().name() + "_" + session;
                    CentroidAccum acc = buckets.computeIfAbsent(bucketKey, k -> new CentroidAccum(cur.alpharsix(), session));
                    acc.add(toFeatureVector(cur), contWin);
                }
            }
        }

        List<HistoricalPatternMemoryStore.PatternArchetype> out = new ArrayList<>();
        for (Map.Entry<String, CentroidAccum> e : buckets.entrySet()) {
            CentroidAccum acc = e.getValue();
            if (acc.count < MIN_BUCKET_SAMPLES) continue;
            double contRate = round3((double) acc.contWins / acc.count);
            double revRate = round3(1.0 - contRate);
            String id = "EMP_IS_" + e.getKey();
            String label = alpharsixCn(acc.alpharsix) + "·" + sessionCn(acc.session) + "实证原型 (IS n=" + acc.count + ")";
            out.add(new HistoricalPatternMemoryStore.PatternArchetype(
                    id,
                    label,
                    acc.alpharsix,
                    contRate,
                    revRate,
                    acc.meanVector(),
                    acc.count,
                    "EMPIRICAL_IS"
            ));
        }
        out.sort(Comparator.comparingInt(HistoricalPatternMemoryStore.PatternArchetype::sampleCount).reversed());
        return out;
    }

    public static List<HistoricalPatternMemoryStore.PatternArchetype> buildAndPersist(
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            Path targetJsonPath
    ) throws IOException {
        List<HistoricalPatternMemoryStore.PatternArchetype> built = buildFromInSample(results);
        if (!built.isEmpty() && targetJsonPath != null) {
            HistoricalPatternMemoryStore.saveEmpiricalToJson(targetJsonPath, built);
        }
        return built;
    }

    private static int effectiveDirectionSign(SymbolBacktestPipeline.BarWithFeatures b) {
        if (b.alpharsix() == MarketAlpharsix.HIGH_VOL_CHOP) {
            // Respect AGENTS.md CHOP direction discipline (range position reversion)
            if (b.rangePosition() > 0.75) return -1;
            if (b.rangePosition() < 0.25) return 1;
            return 0;
        }
        return b.direction() != null ? b.direction().sign() : 0;
    }

    private static double[] toFeatureVector(SymbolBacktestPipeline.BarWithFeatures b) {
        double adxNorm = Double.isNaN(b.adx()) ? 0.25 : Math.min(1.0, b.adx() / 100.0);
        double chopNorm = Double.isNaN(b.choppinessIndex()) ? 0.50 : Math.min(1.0, b.choppinessIndex() / 100.0);
        double posExtreme = Math.max(b.rangePosition(), 1.0 - b.rangePosition());
        return new double[]{
                Math.min(3.0, Double.isFinite(b.atrRatio()) ? b.atrRatio() : 1.0),
                Double.isFinite(b.volPercentile()) ? b.volPercentile() : 0.5,
                Double.isFinite(b.efficiencyRatio()) ? b.efficiencyRatio() : 0.3,
                Double.isFinite(posExtreme) ? posExtreme : 0.5,
                adxNorm,
                chopNorm
        };
    }

    private static String utcSessionBucket(long utcMs) {
        int h = Instant.ofEpochMilli(utcMs).atZone(ZoneOffset.UTC).getHour();
        if (h < 7) return "ASIA";
        if (h < 12) return "LONDON";
        if (h < 16) return "OVERLAP";
        return "NEW_YORK";
    }

    private static String sessionCn(String s) {
        return switch (s) {
            case "ASIA" -> "亚盘";
            case "LONDON" -> "欧盘";
            case "OVERLAP" -> "欧美重叠";
            default -> "美盘";
        };
    }

    private static String alpharsixCn(MarketAlpharsix r) {
        return switch (r) {
            case HIGH_VOL_TREND -> "高波单边";
            case HIGH_VOL_CHOP -> "高波洗盘";
            case NORMAL_MOMENTUM -> "常规动量";
            case LOW_VOL_RANGE -> "低波盘整";
            case HALT -> "执行熔断";
        };
    }

    private static double round3(double v) {
        return Double.isFinite(v) ? Math.round(v * 1000.0) / 1000.0 : 0.0;
    }

    private static final class CentroidAccum {
        final MarketAlpharsix alpharsix;
        final String session;
        int count = 0;
        int contWins = 0;
        final double[] sums = new double[6];

        CentroidAccum(MarketAlpharsix alpharsix, String session) {
            this.alpharsix = alpharsix;
            this.session = session;
        }

        void add(double[] vec, boolean contWin) {
            count++;
            if (contWin) contWins++;
            for (int i = 0; i < 6; i++) {
                sums[i] += vec[i];
            }
        }

        double[] meanVector() {
            double[] mean = new double[6];
            if (count <= 0) return mean;
            for (int i = 0; i < 6; i++) {
                mean[i] = round3(sums[i] / count);
            }
            return mean;
        }
    }
}
