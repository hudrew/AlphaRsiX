package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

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

    private static final long MICRO_HORIZON_MS = 300_000L;
    private static final long MAX_QUOTE_GAP_MS = 30_000L;

    public record SymbolObservations(String symbol, List<Observation> observations) {
        public SymbolObservations { observations = List.copyOf(observations); }
    }

    public record Observation(String type, String category, boolean aligned,
                              double netForwardAtr, double mfeAtr, double maeAtr) {}

    public static AlertQualityReport evaluate(List<SymbolBacktestPipeline.SymbolRunResult> results) {
        return evaluate(results, SymbolBacktestPipeline.SymbolRunResult::alertQualityObservations);
    }

    public static AlertQualityReport evaluate(List<SymbolBacktestPipeline.SymbolRunResult> results,
            Function<SymbolBacktestPipeline.SymbolRunResult, SymbolObservations> observations) {
        Map<String, Bucket> byType = new LinkedHashMap<>();
        Map<String, Bucket> bySymType = new LinkedHashMap<>();
        Bucket global = new Bucket("GLOBAL", "ALL");
        if (results != null) for (var res : results) {
            if (res == null) continue;
            SymbolObservations symbol = observations.apply(res);
            if (symbol == null) continue;
            for (Observation obs : symbol.observations()) {
                boolean hit = obs.netForwardAtr() > 0.0;
                Bucket type = byType.computeIfAbsent(obs.type(), k -> new Bucket(obs.type(), obs.category()));
                Bucket symType = bySymType.computeIfAbsent(symbol.symbol() + "|" + obs.type(),
                        k -> new Bucket(symbol.symbol(), obs.type()));
                for (Bucket bucket : List.of(global, type, symType)) {
                    bucket.record(hit, obs.netForwardAtr(), obs.mfeAtr(), obs.maeAtr(), obs.aligned());
                }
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

    public static SymbolObservations evaluateSymbol(InstrumentSpec spec, List<AlertSignal> alerts,
            Map<Timeframe, Long> oosStart, Map<Timeframe, List<SymbolBacktestPipeline.BarWithFeatures>> barsByTf,
            CompactEvalSeries quotes) {
        List<Observation> results = new ArrayList<>();
        if (alerts == null || quotes == null || quotes.isEmpty() || oosStart == null) {
            return new SymbolObservations(spec.symbol(), results);
        }
        Map<Timeframe, Map<Long, Integer>> indices = new HashMap<>();
        for (AlertSignal sig : alerts) {
            if (sig == null || sig.direction() == null || sig.direction() == MarketDirection.NEUTRAL
                    || sig.timeframe() == null || !spec.symbol().equals(sig.symbol())) continue;
            Long start = oosStart.get(sig.timeframe());
            if (start == null || sig.utcTimestampMs() < start) continue;
            long entryTime = sig.utcTimestampMs();
            int successor = quotes.findFirstAtOrAfter(-1, entryTime + 1);
            int previous = successor < 0 ? quotes.size() - 1 : successor - 1;
            if (previous < 0 || entryTime - quotes.utcMs(previous) > MAX_QUOTE_GAP_MS) continue;
            double spread = quotes.spreadPips(previous), slip = spec.defaultSlippageNormalPips();
            if (!Double.isFinite(spread) || spread < 0.0 || !Double.isFinite(slip) || slip < 0.0) continue;
            double cost = (spread + 2.0 * slip) * spec.pipSize();
            Observation obs;
            if (sig.timeframe() == Timeframe.MICRO) {
                obs = micro(sig, spec, quotes, previous, cost);
            } else {
                List<SymbolBacktestPipeline.BarWithFeatures> bars = barsByTf == null
                        ? null : barsByTf.get(sig.timeframe());
                if (bars == null || bars.isEmpty()) continue;
                Integer idx = indices.computeIfAbsent(sig.timeframe(), key -> closeIndices(bars)).get(entryTime);
                obs = idx == null ? null : closedBars(sig, spec, bars, idx, cost);
            }
            if (obs != null) results.add(obs);
        }
        return new SymbolObservations(spec.symbol(), results);
    }

    private static Map<Long, Integer> closeIndices(List<SymbolBacktestPipeline.BarWithFeatures> bars) {
        Map<Long, Integer> indices = new HashMap<>();
        for (int i = 0; i < bars.size(); i++) indices.put(bars.get(i).bar().closeTimeUtcMs(), i);
        return indices;
    }

    private static Observation micro(AlertSignal sig, InstrumentSpec spec, CompactEvalSeries s, int entryIdx,
                                     double cost) {
        long maturity = sig.utcTimestampMs() + MICRO_HORIZON_MS;
        int end = s.findFirstAtOrAfter(entryIdx, maturity);
        if (end < 0 || s.utcMs(end) - maturity > MAX_QUOTE_GAP_MS) return null;
        double atr = s.atrBase(entryIdx);
        Excursions path = new Excursions(entryPrice(sig, s.mid(entryIdx)), sig.direction().sign());
        for (int i = entryIdx + 1; i <= end; i++) {
            long gap = s.utcMs(i) - s.utcMs(i - 1);
            if (gap < 0 || gap > MAX_QUOTE_GAP_MS) return null;
            path.record(s.high(i), s.low(i));
        }
        double scale = Double.isFinite(atr) ? Math.max(spec.pipSize(), atr) : spec.pipSize();
        return path.finish(sig, s.mid(end), scale, cost);
    }

    private static Observation closedBars(AlertSignal sig, InstrumentSpec spec,
            List<SymbolBacktestPipeline.BarWithFeatures> bars, int idx, double cost) {
        int end = idx + forwardHorizonBars(sig.timeframe());
        if (end >= bars.size()) return null;
        Excursions path = new Excursions(entryPrice(sig, bars.get(idx).bar().close()), sig.direction().sign());
        for (int i = idx + 1; i <= end; i++) {
            var bar = bars.get(i).bar();
            if (!bar.closed() || bar.openTimeUtcMs() != bars.get(i - 1).bar().closeTimeUtcMs()) return null;
            path.record(bar.high(), bar.low());
        }
        double atr = estimateLocalAtr(bars, idx, 14, spec.pipSize());
        return path.finish(sig, bars.get(end).bar().close(), atr, cost);
    }

    private static double entryPrice(AlertSignal sig, double fallback) {
        return Double.isFinite(sig.triggerPrice()) && sig.triggerPrice() > 0.0 ? sig.triggerPrice() : fallback;
    }

    private static final class Excursions {
        private final double entry;
        private final int direction;
        private double favorable;
        private double adverse;

        Excursions(double entry, int direction) {
            this.entry = entry;
            this.direction = direction;
        }

        void record(double high, double low) {
            favorable = Math.max(favorable, direction > 0 ? high - entry : entry - low);
            adverse = Math.max(adverse, direction > 0 ? entry - low : high - entry);
        }

        Observation finish(AlertSignal signal, double exit, double atr, double cost) {
            if (!Double.isFinite(exit) || !Double.isFinite(entry) || exit <= 0.0 || entry <= 0.0
                    || !Double.isFinite(favorable) || !Double.isFinite(adverse)) return null;
            return new Observation(signal.alertType(), signal.category(), signal.alpharsixAligned(),
                    ((exit - entry) * direction - cost) / atr, favorable / atr, adverse / atr);
        }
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
        if (count < 20) return "N/A";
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
