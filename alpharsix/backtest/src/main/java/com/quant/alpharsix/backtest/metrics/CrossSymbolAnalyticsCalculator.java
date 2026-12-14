package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.IndicatorSnapshot;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.KeyLevelZone;
import com.quant.alpharsix.common.model.KeyLevelsSnapshot;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.OrderFlowBarSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cross-symbol analytics computed across all instruments in a run:
 * 1. Multi-timeframe Currency Relative Strength Meter (USD/EUR/GBP/JPY/AUD/CAD/CHF/NZD/XAU/XAG)
 * 2. Rolling Cross-Symbol Return Correlation Matrix (detects crowded/duplicated exposure)
 * 3. Strategy-agnostic Structural Clarity Opportunity Radar (Top-N setups ranked 0..100)
 */
public final class CrossSymbolAnalyticsCalculator {

    private CrossSymbolAnalyticsCalculator() {}

    public record CurrencyStrengthItem(
            String currency,
            double score,          // Normalized [-100, +100]
            double rawAtrDelta,
            int pairCount,
            String bias            // STRONG | WEAK | NEUTRAL
    ) {}

    public record CorrelationPairWarning(
            String symbolA,
            String symbolB,
            double correlation,
            int overlappingBars,
            String relation        // POSITIVE_CROWDED | NEGATIVE_HEDGE
    ) {}

    public record CorrelationMatrixReport(
            String timeframe,
            List<String> symbols,
            List<List<Double>> matrix,
            List<CorrelationPairWarning> highCorrelationPairs
    ) {}

    public record OpportunityItem(
            String symbol,
            String assetClass,
            int clarityScore,      // 0..100 strategy-agnostic structural clarity score
            String bias,           // BULLISH | BEARISH | NEUTRAL
            String setupType,      // Concise Chinese setup label
            String recommendedTf,
            double referencePrice,
            int overallAlignmentScore,
            String h1Alpharsix,
            String m15Alpharsix,
            boolean executionHaltActive,
            Double nearestSupport,
            Double nearestResistance,
            Double roomToTargetAtr,
            List<String> reasons
    ) {}

    public record CrossSymbolAnalyticsReport(
            long updatedAtUtcMs,
            int symbolCount,
            Map<String, List<CurrencyStrengthItem>> currencyStrengthByTf,
            String strongestPairHint,
            CorrelationMatrixReport correlationMatrix,
            List<OpportunityItem> opportunities
    ) {}

    public static CrossSymbolAnalyticsReport compute(List<SymbolBacktestPipeline.SymbolRunResult> results) {
        long nowMs = System.currentTimeMillis();
        if (results == null || results.isEmpty()) {
            return new CrossSymbolAnalyticsReport(
                    nowMs, 0, Map.of(), "",
                    new CorrelationMatrixReport("H1", List.of(), List.of(), List.of()),
                    List.of()
            );
        }

        // 1. Currency Relative Strength across M15, H1, H4
        Map<String, List<CurrencyStrengthItem>> strengthByTf = new LinkedHashMap<>();
        for (Timeframe tf : List.of(Timeframe.M15, Timeframe.H1, Timeframe.H4)) {
            strengthByTf.put(tf.name(), computeCurrencyStrength(results, tf));
        }

        String pairHint = buildStrongestPairHint(strengthByTf.getOrDefault("H1", List.of()));

        // 2. Cross-Symbol Rolling Correlation Matrix (prefer H1, fallback M15/M5)
        CorrelationMatrixReport corrReport = computeCorrelationMatrix(results);

        // 3. Structural Clarity Opportunity Radar
        List<OpportunityItem> opportunities = computeOpportunities(results);

        return new CrossSymbolAnalyticsReport(
                nowMs,
                results.size(),
                strengthByTf,
                pairHint,
                corrReport,
                opportunities
        );
    }

    private static List<CurrencyStrengthItem> computeCurrencyStrength(
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            Timeframe tf
    ) {
        Map<String, double[]> accum = new LinkedHashMap<>(); // [sumScore, sumRaw, count]
        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            InstrumentSpec spec = res.spec();
            if (spec == null) continue;
            String base = spec.baseCurrency();
            String quote = spec.quoteCurrency();
            if (base == null || base.isBlank() || quote == null || quote.isBlank()) continue;

            double signal = estimateNormalizedMomentum(res, tf);
            if (!Double.isFinite(signal)) continue;

            accum.computeIfAbsent(base.toUpperCase(Locale.ROOT), k -> new double[3]);
            accum.computeIfAbsent(quote.toUpperCase(Locale.ROOT), k -> new double[3]);

            double[] b = accum.get(base.toUpperCase(Locale.ROOT));
            b[0] += signal;
            b[1] += signal;
            b[2] += 1.0;

            double[] q = accum.get(quote.toUpperCase(Locale.ROOT));
            q[0] -= signal;
            q[1] -= signal;
            q[2] += 1.0;
        }

        if (accum.isEmpty()) return List.of();

        double maxAbs = 0.0;
        Map<String, Double> avgByCcy = new LinkedHashMap<>();
        for (Map.Entry<String, double[]> e : accum.entrySet()) {
            double avg = e.getValue()[2] > 0 ? e.getValue()[0] / e.getValue()[2] : 0.0;
            avgByCcy.put(e.getKey(), avg);
            maxAbs = Math.max(maxAbs, Math.abs(avg));
        }
        double scale = Math.max(maxAbs, 0.5);

        List<CurrencyStrengthItem> items = new ArrayList<>();
        for (Map.Entry<String, double[]> e : accum.entrySet()) {
            double avg = avgByCcy.get(e.getKey());
            double norm = Math.max(-100.0, Math.min(100.0, (avg / scale) * 100.0));
            String bias = norm >= 25.0 ? "STRONG" : (norm <= -25.0 ? "WEAK" : "NEUTRAL");
            items.add(new CurrencyStrengthItem(
                    e.getKey(),
                    round1(norm),
                    round3(avg),
                    (int) Math.round(e.getValue()[2]),
                    bias
            ));
        }
        items.sort(Comparator.comparingDouble(CurrencyStrengthItem::score).reversed());
        return items;
    }

    private static double estimateNormalizedMomentum(SymbolBacktestPipeline.SymbolRunResult res, Timeframe tf) {
        List<SymbolBacktestPipeline.BarWithFeatures> bars = res.barsByTf() != null
                ? res.barsByTf().getOrDefault(tf, List.of()) : List.of();
        if (bars.size() < 3 && tf != Timeframe.M5) {
            bars = res.barsByTf() != null ? res.barsByTf().getOrDefault(Timeframe.M5, List.of()) : List.of();
        }
        double barMom = 0.0;
        if (bars.size() >= 3) {
            int lookback = Math.min(6, bars.size() - 1);
            var latest = bars.get(bars.size() - 1).bar();
            var prev = bars.get(bars.size() - 1 - lookback).bar();
            double atr = estimateAvgRange(bars, Math.min(14, bars.size()), Math.max(res.spec().pipSize(), 1e-8));
            barMom = Math.max(-3.0, Math.min(3.0, (latest.close() - prev.close()) / atr));
        }

        double alpharsixMom = 0.0;
        MultiTimeframeSnapshot snap = res.latestProvisionalSnapshot();
        if (snap != null && snap.states() != null) {
            TimeframeAlpharsixState st = snap.states().get(tf);
            if (st != null) {
                double dirSign = st.direction() != null ? st.direction().sign() : 0.0;
                double weight = st.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND ? 1.5
                        : (st.alpharsix() == MarketAlpharsix.NORMAL_MOMENTUM ? 1.0 : 0.4);
                alpharsixMom = dirSign * st.confidence() * weight;
            }
        }
        return 0.65 * barMom + 0.35 * alpharsixMom;
    }

    private static String buildStrongestPairHint(List<CurrencyStrengthItem> h1List) {
        if (h1List == null || h1List.size() < 2) return "";
        CurrencyStrengthItem top = h1List.get(0);
        CurrencyStrengthItem bot = h1List.get(h1List.size() - 1);
        if (top.score() - bot.score() < 35.0) {
            return "各币种强弱分化偏弱，优先关注区间回归或等待催化";
        }
        return String.format(Locale.US, "H1 最强 %s (%+.0f) vs 最弱 %s (%+.0f) → 强弱剪刀差明显",
                top.currency(), top.score(), bot.currency(), bot.score());
    }

    private static CorrelationMatrixReport computeCorrelationMatrix(
            List<SymbolBacktestPipeline.SymbolRunResult> results
    ) {
        // Choose best timeframe with >= 10 bars across at least 2 symbols
        Timeframe chosen = Timeframe.H1;
        for (Timeframe candidate : List.of(Timeframe.H1, Timeframe.M15, Timeframe.M5, Timeframe.M1)) {
            long okCount = results.stream()
                    .filter(r -> r.barsByTf() != null && r.barsByTf().getOrDefault(candidate, List.of()).size() >= 8)
                    .count();
            if (okCount >= 2) {
                chosen = candidate;
                break;
            }
        }

        List<String> symbols = new ArrayList<>();
        List<Map<Long, Double>> returnsBySym = new ArrayList<>();

        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            symbols.add(res.spec().symbol());
            List<SymbolBacktestPipeline.BarWithFeatures> bars = res.barsByTf() != null
                    ? res.barsByTf().getOrDefault(chosen, List.of()) : List.of();
            Map<Long, Double> retMap = new HashMap<>();
            int start = Math.max(1, bars.size() - 72);
            for (int i = start; i < bars.size(); i++) {
                double c0 = bars.get(i - 1).bar().close();
                double c1 = bars.get(i).bar().close();
                if (c0 > 0 && c1 > 0) {
                    long bucket = (bars.get(i).bar().closeTimeUtcMs() / chosen.durationMs()) * chosen.durationMs();
                    retMap.put(bucket, Math.log(c1 / c0));
                }
            }
            returnsBySym.add(retMap);
        }

        int n = symbols.size();
        List<List<Double>> matrix = new ArrayList<>(n);
        List<CorrelationPairWarning> warnings = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            List<Double> row = new ArrayList<>(n);
            for (int j = 0; j < n; j++) {
                if (i == j) {
                    row.add(1.0);
                    continue;
                }
                double[] corrAndN = pearsonCorrelation(returnsBySym.get(i), returnsBySym.get(j));
                double r = round3(corrAndN[0]);
                int overlap = (int) corrAndN[1];
                row.add(r);
                if (j > i && overlap >= 6 && Math.abs(r) >= 0.70) {
                    warnings.add(new CorrelationPairWarning(
                            symbols.get(i),
                            symbols.get(j),
                            r,
                            overlap,
                            r > 0 ? "POSITIVE_CROWDED" : "NEGATIVE_HEDGE"
                    ));
                }
            }
            matrix.add(row);
        }
        warnings.sort(Comparator.comparingDouble((CorrelationPairWarning w) -> Math.abs(w.correlation())).reversed());
        return new CorrelationMatrixReport(chosen.name(), symbols, matrix, warnings);
    }

    private static double[] pearsonCorrelation(Map<Long, Double> a, Map<Long, Double> b) {
        if (a.isEmpty() || b.isEmpty()) return new double[]{0.0, 0};
        List<Double> xs = new ArrayList<>();
        List<Double> ys = new ArrayList<>();
        for (Map.Entry<Long, Double> e : a.entrySet()) {
            Double y = b.get(e.getKey());
            if (y != null && Double.isFinite(e.getValue()) && Double.isFinite(y)) {
                xs.add(e.getValue());
                ys.add(y);
            }
        }
        int n = xs.size();
        if (n < 5) return new double[]{0.0, n};
        double mx = 0.0, my = 0.0;
        for (int i = 0; i < n; i++) {
            mx += xs.get(i);
            my += ys.get(i);
        }
        mx /= n;
        my /= n;
        double num = 0.0, dx2 = 0.0, dy2 = 0.0;
        for (int i = 0; i < n; i++) {
            double dx = xs.get(i) - mx;
            double dy = ys.get(i) - my;
            num += dx * dy;
            dx2 += dx * dx;
            dy2 += dy * dy;
        }
        double denom = Math.sqrt(dx2 * dy2);
        double r = denom < 1e-12 ? 0.0 : Math.max(-1.0, Math.min(1.0, num / denom));
        return new double[]{r, n};
    }

    private static List<OpportunityItem> computeOpportunities(List<SymbolBacktestPipeline.SymbolRunResult> results) {
        List<OpportunityItem> out = new ArrayList<>();
        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            MultiTimeframeSnapshot snap = res.latestProvisionalSnapshot();
            if (snap == null || snap.states() == null) continue;
            InstrumentSpec spec = res.spec();

            TimeframeAlpharsixState h1 = snap.states().get(Timeframe.H1);
            TimeframeAlpharsixState m15 = snap.states().get(Timeframe.M15);
            TimeframeAlpharsixState micro = snap.states().get(Timeframe.MICRO);
            int align = snap.overallAlignmentScore();
            boolean halt = snap.executionHaltActive() || (micro != null && micro.alpharsix() == MarketAlpharsix.HALT);

            List<String> reasons = new ArrayList<>();
            double score = 0.0;

            // 1. Multi-timeframe alignment clarity (0..35 pts)
            double alignPts = Math.min(35.0, Math.abs(align) * 0.38);
            score += alignPts;
            if (Math.abs(align) >= 60) {
                reasons.add(align > 0 ? "8周期强多头共振(" + align + ")" : "8周期强空头共振(" + align + ")");
            } else if (Math.abs(align) >= 35) {
                reasons.add("多周期温和同向(" + (align > 0 ? "+" : "") + align + ")");
            }

            // Determine structural bias
            String bias = "NEUTRAL";
            if (align >= 20) bias = "BULLISH";
            else if (align <= -20) bias = "BEARISH";
            else if (h1 != null && h1.direction() != null && h1.direction() != MarketDirection.NEUTRAL) {
                bias = h1.direction().name();
            }

            // 2. Primary alpharsix clarity on H1 / M15 (0..25 pts)
            String setupType = "常规观望整理";
            String recommendedTf = "H1";
            if (h1 != null && h1.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND) {
                score += 18.0 + 7.0 * h1.confidence();
                setupType = "BULLISH".equals(bias) ? "多周期单边趋势(多)" : "多周期单边趋势(空)";
                reasons.add("H1 单边爆发(" + Math.round(h1.confidence() * 100) + "%)");
            } else if (m15 != null && m15.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND) {
                score += 14.0 + 6.0 * m15.confidence();
                setupType = "日内波段启动";
                recommendedTf = "M15";
                reasons.add("M15 单边趋势启动");
            } else if (h1 != null && h1.alpharsix() == MarketAlpharsix.NORMAL_MOMENTUM) {
                score += 10.0 + 5.0 * h1.confidence();
                setupType = "有序动量推进";
            } else if (m15 != null && m15.alpharsix() == MarketAlpharsix.HIGH_VOL_CHOP) {
                score += 9.0;
                setupType = "高波洗盘·边界回归";
                recommendedTf = "M15";
                reasons.add("M15 高波洗盘(防追单)");
            } else if (h1 != null && h1.alpharsix() == MarketAlpharsix.LOW_VOL_RANGE) {
                score += 6.0;
                setupType = "低波压缩蓄势";
            }

            // 3. Key-level room-to-run / confluence support & resistance (0..20 pts)
            KeyLevelsSnapshot kl = res.keyLevels() != null
                    ? res.keyLevels().getOrDefault(Timeframe.H1, res.keyLevels().get(Timeframe.M15)) : null;
            Double nearestSup = null;
            Double nearestRes = null;
            Double roomAtr = null;
            double refPrice = Double.isFinite(snap.latestMid()) ? snap.latestMid()
                    : (kl != null ? kl.referencePrice() : 0.0);

            if (kl != null && kl.confluenceZones() != null && refPrice > 0) {
                double atr = Math.max(kl.atrEstimate(), spec.pipSize());
                for (KeyLevelZone z : kl.confluenceZones()) {
                    if (z.centerPrice() < refPrice && (nearestSup == null || z.centerPrice() > nearestSup)) {
                        nearestSup = z.centerPrice();
                    }
                    if (z.centerPrice() > refPrice && (nearestRes == null || z.centerPrice() < nearestRes)) {
                        nearestRes = z.centerPrice();
                    }
                }
                if ("BULLISH".equals(bias) && nearestRes != null) {
                    roomAtr = (nearestRes - refPrice) / atr;
                } else if ("BEARISH".equals(bias) && nearestSup != null) {
                    roomAtr = (refPrice - nearestSup) / atr;
                }
                if (roomAtr != null) {
                    if (roomAtr >= 1.5) {
                        score += 18.0;
                        reasons.add(String.format(Locale.US, "顺势空间充足(%.1f ATR)", roomAtr));
                    } else if (roomAtr >= 0.7) {
                        score += 11.0;
                    } else {
                        score += 4.0;
                        reasons.add(String.format(Locale.US, "临近关键阻力/支撑(%.1f ATR)", roomAtr));
                    }
                } else {
                    score += 12.0; // Open air / breakout zone
                }
            }

            // 4. Indicator + OrderFlow confluence (0..20 pts)
            IndicatorSnapshot indH1 = res.latestIndicators() != null ? res.latestIndicators().get(Timeframe.H1) : null;
            IndicatorSnapshot indM15 = res.latestIndicators() != null ? res.latestIndicators().get(Timeframe.M15) : null;
            IndicatorSnapshot ind = indH1 != null ? indH1 : indM15;
            if (ind != null && ind.warmedUp()) {
                boolean emaMatch = ("BULLISH".equals(bias) && "BULL_ALIGNED".equals(ind.emaAlignment()))
                        || ("BEARISH".equals(bias) && "BEAR_ALIGNED".equals(ind.emaAlignment()));
                if (emaMatch) {
                    score += 10.0;
                    reasons.add("EMA 均线多空排列共振");
                }
                if (ind.bollSqueeze()) {
                    score += 6.0;
                    reasons.add("布林极度收口蓄势");
                }
                // Avoid chasing extreme RSI
                boolean rsiExtremeCounter = ("BULLISH".equals(bias) && ind.rsi14() >= 76.0)
                        || ("BEARISH".equals(bias) && ind.rsi14() <= 24.0);
                if (rsiExtremeCounter) {
                    score -= 6.0;
                    reasons.add(String.format(Locale.US, "RSI(%.0f)偏极端防追高杀跌", ind.rsi14()));
                } else {
                    score += 4.0;
                }
            }

            // Check recent capital bomb on M15/H1
            List<SymbolBacktestPipeline.BarWithFeatures> m15Bars = res.barsByTf() != null
                    ? res.barsByTf().getOrDefault(Timeframe.M15, List.of()) : List.of();
            if (!m15Bars.isEmpty()) {
                OrderFlowBarSnapshot latestOf = m15Bars.get(m15Bars.size() - 1).orderFlow();
                if (latestOf != null && latestOf.hasBomb() && bias.equals(latestOf.bombDirection())) {
                    score += 6.0;
                    reasons.add("M15 顺向资金炸弹确认");
                }
            }

            // 5. Hard HALT penalty
            if (halt) {
                score -= 45.0;
                setupType = "执行熔断·强制观望";
                reasons.add(0, "⚠ MICRO HALT 熔断激活");
            }

            int finalScore = (int) Math.max(0, Math.min(100, Math.round(score)));
            if (reasons.size() > 4) {
                reasons = new ArrayList<>(reasons.subList(0, 4));
            }
            out.add(new OpportunityItem(
                    spec.symbol(),
                    spec.assetClass().name(),
                    finalScore,
                    bias,
                    setupType,
                    recommendedTf,
                    round5(refPrice),
                    align,
                    h1 != null ? h1.alpharsix().name() : "UNKNOWN",
                    m15 != null ? m15.alpharsix().name() : "UNKNOWN",
                    halt,
                    nearestSup != null ? round5(nearestSup) : null,
                    nearestRes != null ? round5(nearestRes) : null,
                    roomAtr != null ? round2(roomAtr) : null,
                    reasons
            ));
        }

        out.sort(Comparator.comparingInt(OpportunityItem::clarityScore).reversed());
        return out;
    }

    private static double estimateAvgRange(List<SymbolBacktestPipeline.BarWithFeatures> bars, int count, double floor) {
        int start = Math.max(0, bars.size() - count);
        double sum = 0.0;
        int n = 0;
        for (int i = start; i < bars.size(); i++) {
            double r = bars.get(i).bar().range();
            if (Double.isFinite(r) && r > 0) {
                sum += r;
                n++;
            }
        }
        return n > 0 ? Math.max(sum / n, floor) : floor;
    }

    private static double round1(double v) { return Double.isFinite(v) ? Math.round(v * 10.0) / 10.0 : 0.0; }
    private static double round2(double v) { return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0; }
    private static double round3(double v) { return Double.isFinite(v) ? Math.round(v * 1000.0) / 1000.0 : 0.0; }
    private static double round5(double v) { return Double.isFinite(v) ? Math.round(v * 100000.0) / 100000.0 : 0.0; }
}
