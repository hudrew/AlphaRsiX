package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Post-hoc backtest quality evaluator for technical indicator & order-flow alert rules.
 * Strictly resides in alpharsix-backtest (never in alpharsix-indicator / alpharsix-engine).
 * Measures forward H-bar directional hit rate, MFE/MAE in ATR units, and MarketAlpharsix alignment lift.
 */
public final class AlertQualityEvaluator {

    private AlertQualityEvaluator() {}

    public record AlertTypeStats(
            String alertType,
            String category,
            int evaluatedCount,
            double winRate,
            double avgForwardRetAtr,
            double avgMfeAtr,
            double avgMaeAtr,
            int alignedCount,
            double alignedWinRate,
            int unalignedCount,
            double unalignedWinRate,
            double alpharsixFilterLift,
            String qualityGrade
    ) {}

    public record SymbolAlertStats(
            String symbol,
            String alertType,
            int evaluatedCount,
            double winRate,
            double avgForwardRetAtr,
            double alignedWinRate
    ) {}

    public record AlertQualityReport(
            int totalAlertsEvaluated,
            double overallWinRate,
            double overallAlignedWinRate,
            double overallUnalignedWinRate,
            List<AlertTypeStats> byAlertType,
            List<SymbolAlertStats> bySymbolAndType
    ) {}

    public static AlertQualityReport evaluate(List<SymbolBacktestPipeline.SymbolRunResult> results) {
        if (results == null || results.isEmpty()) {
            return new AlertQualityReport(0, 0.0, 0.0, 0.0, List.of(), List.of());
        }

        Map<String, Bucket> byType = new LinkedHashMap<>();
        Map<String, Bucket> bySymType = new LinkedHashMap<>();
        Bucket global = new Bucket("GLOBAL", "ALL");

        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            if (res == null || res.indicatorAlerts() == null || res.indicatorAlerts().isEmpty()) {
                continue;
            }
            String symbol = res.spec().symbol();
            double minAtrFloor = Math.max(res.spec().pipSize(), 1e-8);

            // Build timestamp -> index lookup per bar timeframe for O(1) alert matching
            Map<Timeframe, List<SymbolBacktestPipeline.BarWithFeatures>> barsByTf = res.barsByTf();
            Map<Timeframe, Map<Long, Integer>> tsIndexByTf = new HashMap<>();
            if (barsByTf != null) {
                for (Map.Entry<Timeframe, List<SymbolBacktestPipeline.BarWithFeatures>> e : barsByTf.entrySet()) {
                    List<SymbolBacktestPipeline.BarWithFeatures> list = e.getValue();
                    if (list == null || list.isEmpty()) continue;
                    Map<Long, Integer> idxMap = new HashMap<>(list.size() * 2);
                    for (int i = 0; i < list.size(); i++) {
                        idxMap.put(list.get(i).bar().closeTimeUtcMs(), i);
                    }
                    tsIndexByTf.put(e.getKey(), idxMap);
                }
            }

            for (AlertSignal sig : res.indicatorAlerts()) {
                if (sig == null || sig.direction() == null || sig.direction() == MarketDirection.NEUTRAL) {
                    continue;
                }
                Long oosStart = res.oosStartUtcMs().get(sig.timeframe());
                if (oosStart == null || sig.utcTimestampMs() < oosStart) continue;
                int dirSign = sig.direction().sign();
                if (dirSign == 0) continue;

                Timeframe barTf = sig.timeframe() == Timeframe.MICRO ? Timeframe.M1 : sig.timeframe();
                List<SymbolBacktestPipeline.BarWithFeatures> bars = barsByTf != null ? barsByTf.get(barTf) : null;
                Map<Long, Integer> idxMap = tsIndexByTf.get(barTf);
                if (bars == null || idxMap == null) continue;

                Integer idxObj = idxMap.get(sig.utcTimestampMs());
                if (idxObj == null) continue;
                int idx = idxObj;
                int horizon = forwardHorizonBars(sig.timeframe());
                if (idx + horizon >= bars.size()) continue;

                double entryPrice = sig.triggerPrice();
                if (!Double.isFinite(entryPrice) || entryPrice <= 0.0) {
                    entryPrice = bars.get(idx).bar().close();
                }

                // Causal local ATR reference from bars [idx-13 .. idx]
                double atrRef = estimateLocalAtr(bars, idx, 14, minAtrFloor);

                double maxFav = 0.0;
                double maxAdv = 0.0;
                for (int k = 1; k <= horizon; k++) {
                    var fb = bars.get(idx + k).bar();
                    double fav = dirSign > 0 ? (fb.high() - entryPrice) : (entryPrice - fb.low());
                    double adv = dirSign > 0 ? (entryPrice - fb.low()) : (fb.high() - entryPrice);
                    if (fav > maxFav) maxFav = fav;
                    if (adv > maxAdv) maxAdv = adv;
                }
                double futureClose = bars.get(idx + horizon).bar().close();
                double fwdRetAtr = ((futureClose - entryPrice) * dirSign) / atrRef;
                double mfeAtr = maxFav / atrRef;
                double maeAtr = maxAdv / atrRef;
                boolean hit = fwdRetAtr > 0.0;

                global.record(hit, fwdRetAtr, mfeAtr, maeAtr, sig.alpharsixAligned());
                byType.computeIfAbsent(sig.alertType(), k -> new Bucket(sig.alertType(), sig.category()))
                        .record(hit, fwdRetAtr, mfeAtr, maeAtr, sig.alpharsixAligned());
                String symKey = symbol + "|" + sig.alertType();
                bySymType.computeIfAbsent(symKey, k -> new Bucket(symbol, sig.alertType()))
                        .record(hit, fwdRetAtr, mfeAtr, maeAtr, sig.alpharsixAligned());
            }
        }

        List<AlertTypeStats> typeStats = new ArrayList<>();
        for (Bucket b : byType.values()) {
            double wr = b.winRate();
            double alWr = b.alignedWinRate();
            double unWr = b.unalignedWinRate();
            double lift = (b.alignedCount > 0 && b.unalignedCount > 0) ? (alWr - unWr) : 0.0;
            typeStats.add(new AlertTypeStats(
                    b.key1,
                    b.key2,
                    b.count,
                    round4(wr),
                    round3(b.avgFwdAtr()),
                    round3(b.avgMfeAtr()),
                    round3(b.avgMaeAtr()),
                    b.alignedCount,
                    round4(alWr),
                    b.unalignedCount,
                    round4(unWr),
                    round4(lift),
                    grade(b.count, wr, b.avgFwdAtr())
            ));
        }
        typeStats.sort(Comparator.comparingDouble(AlertTypeStats::avgForwardRetAtr).reversed()
                .thenComparingDouble(AlertTypeStats::winRate).reversed());

        List<SymbolAlertStats> symStats = new ArrayList<>();
        for (Bucket b : bySymType.values()) {
            if (b.count < 2) continue;
            symStats.add(new SymbolAlertStats(
                    b.key1,
                    b.key2,
                    b.count,
                    round4(b.winRate()),
                    round3(b.avgFwdAtr()),
                    round4(b.alignedWinRate())
            ));
        }
        symStats.sort(Comparator.comparingDouble(SymbolAlertStats::avgForwardRetAtr).reversed()
                .thenComparingInt(SymbolAlertStats::evaluatedCount).reversed());
        if (symStats.size() > 60) {
            symStats = new ArrayList<>(symStats.subList(0, 60));
        }

        return new AlertQualityReport(
                global.count,
                round4(global.winRate()),
                round4(global.alignedWinRate()),
                round4(global.unalignedWinRate()),
                typeStats,
                symStats
        );
    }

    private static int forwardHorizonBars(Timeframe tf) {
        if (tf == null) return 4;
        return switch (tf) {
            case MICRO, M1 -> 5;
            case M5, M10 -> 4;
            case M15, M30, H1 -> 4;
            case H4, D1 -> 3;
        };
    }

    private static double estimateLocalAtr(
            List<SymbolBacktestPipeline.BarWithFeatures> bars,
            int idx,
            int period,
            double floor
    ) {
        int start = Math.max(0, idx - period + 1);
        double sum = 0.0;
        int n = 0;
        for (int i = start; i <= idx; i++) {
            var b = bars.get(i).bar();
            double tr = b.high() - b.low();
            if (i > 0) {
                double prevC = bars.get(i - 1).bar().close();
                tr = Math.max(tr, Math.max(Math.abs(b.high() - prevC), Math.abs(b.low() - prevC)));
            }
            if (Double.isFinite(tr) && tr > 0.0) {
                sum += tr;
                n++;
            }
        }
        return n > 0 ? Math.max(sum / n, floor) : floor;
    }

    private static String grade(int count, double winRate, double avgFwdAtr) {
        if (count < 3) return "N/A";
        if (winRate >= 0.58 && avgFwdAtr >= 0.20) return "A";
        if (winRate >= 0.52 && avgFwdAtr >= 0.05) return "B";
        if (winRate >= 0.45 && avgFwdAtr >= -0.05) return "C";
        return "D";
    }

    private static double round3(double v) {
        return Double.isFinite(v) ? Math.round(v * 1000.0) / 1000.0 : 0.0;
    }

    private static double round4(double v) {
        return Double.isFinite(v) ? Math.round(v * 10000.0) / 10000.0 : 0.0;
    }

    private static final class Bucket {
        final String key1;
        final String key2;
        int count = 0;
        int hits = 0;
        double sumFwd = 0.0;
        double sumMfe = 0.0;
        double sumMae = 0.0;
        int alignedCount = 0;
        int alignedHits = 0;
        int unalignedCount = 0;
        int unalignedHits = 0;

        Bucket(String key1, String key2) {
            this.key1 = key1;
            this.key2 = key2;
        }

        void record(boolean hit, double fwdAtr, double mfeAtr, double maeAtr, boolean aligned) {
            count++;
            if (hit) hits++;
            sumFwd += fwdAtr;
            sumMfe += mfeAtr;
            sumMae += maeAtr;
            if (aligned) {
                alignedCount++;
                if (hit) alignedHits++;
            } else {
                unalignedCount++;
                if (hit) unalignedHits++;
            }
        }

        double winRate() { return count > 0 ? (double) hits / count : 0.0; }
        double avgFwdAtr() { return count > 0 ? sumFwd / count : 0.0; }
        double avgMfeAtr() { return count > 0 ? sumMfe / count : 0.0; }
        double avgMaeAtr() { return count > 0 ? sumMae / count : 0.0; }
        double alignedWinRate() { return alignedCount > 0 ? (double) alignedHits / alignedCount : 0.0; }
        double unalignedWinRate() { return unalignedCount > 0 ? (double) unalignedHits / unalignedCount : 0.0; }
    }
}
