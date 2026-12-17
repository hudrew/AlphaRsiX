package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pure Java quantitative diagnostic extractor for MT5 EA backtest archives.
 * Computes:
 * <ul>
 *   <li>1,000-run seeded Bootstrap Monte Carlo 95% max drawdown</li>
 *   <li>Long vs Short asymmetry, tail loss concentration (Top-5 losses), disposition hold-time ratio</li>
 *   <li>UTC Session (Asia/London/NewYork/Rollover), Day-of-Week, and Monthly PnL breakdowns</li>
 *   <li>Read-only cross-engine Alpharsix Attribution (aligning trade open times to platform historical alpharsixs)</li>
 * </ul>
 */
public final class Mt5BacktestDiagnosticExtractor {
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();
    private static final DateTimeFormatter YM_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private Mt5BacktestDiagnosticExtractor() {}

    public static Map<String, Object> computeDiagnostics(
            Mt5BacktestReportParser.BacktestMetrics metrics,
            List<Mt5BacktestReportParser.TradeRecord> trades
    ) {
        Map<String, Object> diag = new LinkedHashMap<>();
        double deposit = metrics != null && metrics.initialDeposit() > 0 ? metrics.initialDeposit() : 10000.0;
        if (trades == null || trades.isEmpty()) {
            diag.put("monteCarloDd95Pct", metrics != null ? round2(metrics.maxEquityDrawdownPct() * 1.25) : 0.0);
            diag.put("monteCarloDd50Pct", metrics != null ? round2(metrics.maxEquityDrawdownPct()) : 0.0);
            diag.put("top5LossSharePct", 0.0);
            diag.put("avgWinHoldMinutes", 0.0);
            diag.put("avgLossHoldMinutes", 0.0);
            diag.put("holdTimeDispositionRatio", 1.0);
            diag.put("longTrades", 0);
            diag.put("longWinRatePct", 0.0);
            diag.put("longProfitFactor", 0.0);
            diag.put("longNetProfit", 0.0);
            diag.put("shortTrades", 0);
            diag.put("shortWinRatePct", 0.0);
            diag.put("shortProfitFactor", 0.0);
            diag.put("shortNetProfit", 0.0);
            diag.put("worstSession", "");
            diag.put("worstSessionPnl", 0.0);
            diag.put("bySession", List.of());
            diag.put("byWeekday", List.of());
            diag.put("byMonth", List.of());
            return diag;
        }

        // Long / Short breakdown & holding duration & loss magnitudes
        int longCnt = 0, longWins = 0, shortCnt = 0, shortWins = 0;
        double longGp = 0, longGl = 0, shortGp = 0, shortGl = 0;
        double winHoldSum = 0, lossHoldSum = 0;
        int winHoldCnt = 0, lossHoldCnt = 0;
        List<Double> lossesAbs = new ArrayList<>();
        double totalGrossLossAbs = 0.0;

        Map<String, BucketAcc> sessionAcc = new LinkedHashMap<>();
        for (String s : List.of("ASIA", "LONDON", "NEW_YORK", "ROLLOVER")) {
            sessionAcc.put(s, new BucketAcc(s, sessionLabelCn(s)));
        }
        Map<DayOfWeek, BucketAcc> weekdayAcc = new LinkedHashMap<>();
        for (DayOfWeek dow : List.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)) {
            weekdayAcc.put(dow, new BucketAcc(dow.name(), weekdayCn(dow)));
        }
        Map<String, BucketAcc> monthAcc = new TreeMap<>();

        double[] pnls = new double[trades.size()];
        for (int i = 0; i < trades.size(); i++) {
            Mt5BacktestReportParser.TradeRecord t = trades.get(i);
            double p = t.netProfit();
            pnls[i] = p;
            boolean win = p >= 0.0;

            if ("SELL".equalsIgnoreCase(t.side())) {
                shortCnt++;
                if (win) { shortWins++; shortGp += p; } else { shortGl += p; }
            } else {
                longCnt++;
                if (win) { longWins++; longGp += p; } else { longGl += p; }
            }

            if (!win) {
                double absL = Math.abs(p);
                lossesAbs.add(absL);
                totalGrossLossAbs += absL;
            }

            if (t.openTimeUtcMs() > 0 && t.closeTimeUtcMs() >= t.openTimeUtcMs()) {
                double mins = (t.closeTimeUtcMs() - t.openTimeUtcMs()) / 60_000.0;
                if (win) { winHoldSum += mins; winHoldCnt++; }
                else { lossHoldSum += mins; lossHoldCnt++; }
            }

            long refTs = t.openTimeUtcMs() > 0 ? t.openTimeUtcMs() : t.closeTimeUtcMs();
            if (refTs > 0) {
                ZonedDateTime zdt = Instant.ofEpochMilli(refTs).atZone(ZoneOffset.UTC);
                String sess = classifyUtcSession(zdt.getHour());
                sessionAcc.get(sess).add(p);
                BucketAcc dw = weekdayAcc.get(zdt.getDayOfWeek());
                if (dw != null) dw.add(p);
                String ym = zdt.format(YM_FMT);
                monthAcc.computeIfAbsent(ym, k -> new BucketAcc(k, k)).add(p);
            }
        }

        // Top-5 tail loss concentration
        lossesAbs.sort(Comparator.reverseOrder());
        double top5Loss = 0.0;
        for (int i = 0; i < Math.min(5, lossesAbs.size()); i++) {
            top5Loss += lossesAbs.get(i);
        }
        double top5Share = totalGrossLossAbs > 1e-9 ? (top5Loss / totalGrossLossAbs) * 100.0 : 0.0;

        // Deterministic Bootstrap Monte Carlo (1000 resamples)
        double[] mcDds = runMonteCarloMaxDdPct(deposit, pnls, 1000, 20260409L);
        double mc50 = percentile(mcDds, 0.50);
        double mc95 = percentile(mcDds, 0.95);

        double avgWinHold = winHoldCnt > 0 ? winHoldSum / winHoldCnt : 0.0;
        double avgLossHold = lossHoldCnt > 0 ? lossHoldSum / lossHoldCnt : 0.0;
        double dispRatio = avgWinHold > 1e-6 ? avgLossHold / avgWinHold : 1.0;

        String worstSess = "";
        double worstSessPnl = Double.POSITIVE_INFINITY;
        List<Map<String, Object>> sessionRows = new ArrayList<>();
        for (BucketAcc b : sessionAcc.values()) {
            sessionRows.add(b.toMap());
            if (b.trades > 0 && b.netProfit < worstSessPnl) {
                worstSessPnl = b.netProfit;
                worstSess = b.label;
            }
        }
        if (worstSessPnl == Double.POSITIVE_INFINITY) worstSessPnl = 0.0;

        diag.put("monteCarloDd50Pct", round2(mc50));
        diag.put("monteCarloDd95Pct", round2(mc95));
        diag.put("top5LossSharePct", round2(top5Share));
        diag.put("avgWinHoldMinutes", round2(avgWinHold));
        diag.put("avgLossHoldMinutes", round2(avgLossHold));
        diag.put("holdTimeDispositionRatio", round2(dispRatio));

        diag.put("longTrades", longCnt);
        diag.put("longWinRatePct", longCnt > 0 ? round2(longWins * 100.0 / longCnt) : 0.0);
        diag.put("longProfitFactor", Math.abs(longGl) > 1e-9 ? round2(longGp / Math.abs(longGl)) : (longGp > 0 ? 99.0 : 0.0));
        diag.put("longNetProfit", round2(longGp + longGl));

        diag.put("shortTrades", shortCnt);
        diag.put("shortWinRatePct", shortCnt > 0 ? round2(shortWins * 100.0 / shortCnt) : 0.0);
        diag.put("shortProfitFactor", Math.abs(shortGl) > 1e-9 ? round2(shortGp / Math.abs(shortGl)) : (shortGp > 0 ? 99.0 : 0.0));
        diag.put("shortNetProfit", round2(shortGp + shortGl));

        diag.put("worstSession", worstSess);
        diag.put("worstSessionPnl", round2(worstSessPnl));
        diag.put("bySession", sessionRows);
        diag.put("byWeekday", weekdayAcc.values().stream().map(BucketAcc::toMap).toList());
        diag.put("byMonth", monthAcc.values().stream().map(BucketAcc::toMap).toList());
        return diag;
    }

    /**
     * Strictly read-only attribution against existing platform alpharsix history in {@code outputDir/dashboard_data}.
     * Never writes to or alters any alpharsix-engine backtest runs.
     */
    public static Map<String, Object> computeAlpharsixAttribution(
            Path outputDir,
            String symbol,
            String preferredTimeframe,
            List<Mt5BacktestReportParser.TradeRecord> trades
    ) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("available", false);
        res.put("sourceTimeframe", "");
        res.put("matchedTrades", 0);
        res.put("totalTrades", trades == null ? 0 : trades.size());
        res.put("byAlpharsix", Map.of());

        if (outputDir == null || symbol == null || symbol.isBlank() || trades == null || trades.isEmpty()) {
            return res;
        }

        Path dashDir = outputDir.resolve("dashboard_data");
        if (!Files.isDirectory(dashDir)) {
            return res;
        }
        String sym = symbol.trim().toUpperCase(Locale.ROOT);
        List<String> tfCandidates = new ArrayList<>();
        if (preferredTimeframe != null && !preferredTimeframe.isBlank()) {
            tfCandidates.add(preferredTimeframe.trim().toUpperCase(Locale.ROOT));
        }
        for (String fallback : List.of("H1", "M15", "M30", "H4", "M5", "D1")) {
            if (!tfCandidates.contains(fallback)) tfCandidates.add(fallback);
        }

        List<AlpharsixPoint> timeline = List.of();
        String usedTf = "";
        for (String tf : tfCandidates) {
            Path file = dashDir.resolve("chart_data_" + sym + "_" + tf + ".json");
            if (Files.isRegularFile(file)) {
                timeline = loadAlpharsixTimeline(file);
                if (!timeline.isEmpty()) {
                    usedTf = tf;
                    break;
                }
            }
        }
        if (timeline.isEmpty()) {
            return res;
        }

        long[] tsArr = new long[timeline.size()];
        for (int i = 0; i < timeline.size(); i++) {
            tsArr[i] = timeline.get(i).utcMs();
        }
        long maxToleranceMs = 4L * 3_600_000L; // 4h nearest-preceding tolerance

        Map<String, BucketAcc> buckets = new LinkedHashMap<>();
        for (String r : List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM", "LOW_VOL_RANGE", "HIGH_VOL_CHOP", "HALT")) {
            buckets.put(r, new BucketAcc(r, alpharsixCn(r)));
        }

        int matched = 0;
        for (Mt5BacktestReportParser.TradeRecord t : trades) {
            long openTs = t.openTimeUtcMs();
            if (openTs <= 0) continue;
            int idx = Arrays.binarySearch(tsArr, openTs);
            if (idx < 0) idx = -idx - 2;
            if (idx >= 0 && idx < tsArr.length && (openTs - tsArr[idx]) <= maxToleranceMs) {
                String reg = timeline.get(idx).alpharsix();
                BucketAcc acc = buckets.get(reg);
                if (acc != null) {
                    acc.add(t.netProfit());
                    matched++;
                }
            }
        }

        Map<String, Object> byAlpharsix = new LinkedHashMap<>();
        for (Map.Entry<String, BucketAcc> e : buckets.entrySet()) {
            byAlpharsix.put(e.getKey(), e.getValue().toMap());
        }

        res.put("available", matched > 0);
        res.put("sourceTimeframe", usedTf);
        res.put("matchedTrades", matched);
        res.put("coveragePct", round2(matched * 100.0 / trades.size()));
        res.put("byAlpharsix", byAlpharsix);
        return res;
    }

    /**
     * Builds the compact quantitative JSON digest sent to {@code Mt5BacktestAiService}.
     */
    public static String buildAiDigestJson(
            String archiveId,
            String name,
            String eaName,
            String symbol,
            String timeframe,
            String periodRange,
            boolean hasForward,
            double forwardNetProfit,
            double forwardProfitFactor,
            Mt5BacktestReportParser.BacktestMetrics metrics,
            Map<String, Object> diagnostics,
            Map<String, Object> alpharsixAttribution,
            List<Mt5BacktestReportParser.SetParamItem> params,
            String eaSourceSnippet,
            Map<String, Object> parentDiffSummary
    ) {
        Map<String, Object> digest = new LinkedHashMap<>();
        digest.put("archiveId", archiveId);
        digest.put("archiveName", name);
        digest.put("eaName", eaName);
        digest.put("symbol", symbol);
        digest.put("timeframe", timeframe);
        digest.put("periodRange", periodRange);
        digest.put("hasForward", hasForward);
        digest.put("forwardNetProfit", forwardNetProfit);
        digest.put("forwardProfitFactor", forwardProfitFactor);
        digest.put("metrics", metrics);
        digest.put("diagnostics", diagnostics);
        digest.put("alpharsixAttribution", alpharsixAttribution);
        digest.put("parameters", params == null ? List.of() : params.stream().limit(40).toList());
        if (parentDiffSummary != null && !parentDiffSummary.isEmpty()) {
            digest.put("parentVersionDiff", parentDiffSummary);
        }
        if (eaSourceSnippet != null && !eaSourceSnippet.isBlank()) {
            String trimmed = eaSourceSnippet.length() > 3500
                    ? eaSourceSnippet.substring(0, 3500) + "\n// ... (truncated)"
                    : eaSourceSnippet;
            digest.put("eaSourceSnippet", trimmed);
        }
        try {
            return JSON.writeValueAsString(digest);
        } catch (Exception ex) {
            return "{}";
        }
    }

    public static Mt5ArchiveAnalytics.WhatIfResult simulateWhatIf(
            Mt5BacktestReportParser.BacktestMetrics metrics,
            List<Mt5BacktestReportParser.TradeRecord> trades,
            Map<Long, String> regimeMap, Mt5ArchiveAnalytics.WhatIfFilter filter) {
        if (metrics == null || trades == null || metrics.totalTrades() != trades.size()) {
            throw new IllegalArgumentException("完整的逐笔回测数据才可用于情景模拟");
        }
        return Mt5ArchiveAnalytics.simulateWhatIf(trades, regimeMap, filter);
    }

    public static Mt5ArchiveAnalytics.PortfolioResult analyzePortfolio(List<Mt5ArchiveAnalytics.ArchiveTrades> archives) {
        return Mt5ArchiveAnalytics.analyzePortfolio(archives);
    }

    /**
     * An old chart's generic 't' is not proof of when its regime became available.
     * This newer path uses only explicit closed-bar availability, strictly before entry.
     */
    static Map<Long, String> whatIfRegimes(Path root, String symbol, String timeframe,
                                           List<Mt5BacktestReportParser.TradeRecord> trades) throws java.io.IOException {
        if (root == null || symbol == null || timeframe == null
                || !symbol.matches("[A-Z0-9][A-Z0-9._-]{1,23}") || !timeframe.matches("(?:M|H|D)[0-9]{1,3}")) {
            throw new IllegalArgumentException("没有足够的入场前行情态证据");
        }
        var chartRoot = root.resolve("dashboard_data");
        var source = chartRoot.resolve("chart_data_" + symbol + "_" + timeframe + ".json");
        if (!Files.isDirectory(chartRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.size(source) > 16L * 1024 * 1024) {
            throw new IllegalArgumentException("缺少已封存的入场前行情态");
        }
        var timeline = verifiedRegimes(JSON.readTree(source.toFile()));
        Map<Long, String> out = new LinkedHashMap<>();
        long maxAgeMs = switch (timeframe.charAt(0)) {
            case 'D' -> 86_400_000L;
            case 'H' -> 3_600_000L * Integer.parseInt(timeframe.substring(1));
            default -> 60_000L * Integer.parseInt(timeframe.substring(1));
        };
        for (var trade : trades) {
            var prior = timeline.lowerEntry(trade.openTimeUtcMs());
            if (prior == null || trade.openTimeUtcMs() - prior.getKey() > maxAgeMs
                    || !symbol.equals(trade.symbol())) {
                throw new IllegalArgumentException("部分成交缺少入场前已收盘的行情态，未应用行情态过滤");
            }
            if (out.putIfAbsent(trade.ticket(), prior.getValue()) != null) {
                throw new IllegalArgumentException("存档成交编号重复");
            }
        }
        return Map.copyOf(out);
    }

    private static TreeMap<Long, String> verifiedRegimes(JsonNode doc) {
        var timeline = new TreeMap<Long, String>();
        if (doc == null || !doc.isObject() || doc.has("classification")
                || !(doc.path("bars").isArray())) return timeline;
        for (var bar : doc.path("bars")) {
            var close = bar.path("closeTimeUtcMs");
            var available = bar.path("signalAvailableMs");
            String regime = bar.path("alpharsix").asText("");
            if (!bar.path("closed").asBoolean(false) || !close.isIntegralNumber() || !available.isIntegralNumber()
                    || close.asLong() <= 0 || available.asLong() < close.asLong()
                    || !Set.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM", "LOW_VOL_RANGE", "HIGH_VOL_CHOP", "HALT").contains(regime)) {
                continue;
            }
            if (timeline.putIfAbsent(available.asLong(), regime) != null) {
                throw new IllegalArgumentException("行情态的可用时间重复，无法确认入场前状态");
            }
        }
        return timeline;
    }

    private record AlpharsixPoint(long utcMs, String alpharsix) {}

    private static List<AlpharsixPoint> loadAlpharsixTimeline(Path chartJsonFile) {
        List<AlpharsixPoint> out = new ArrayList<>();
        try {
            JsonNode root = JSON.readTree(chartJsonFile.toFile());
            JsonNode bars = root.path("bars");
            if (bars.isArray()) {
                for (JsonNode b : bars) {
                    long ts = b.path("t").asLong(b.path("closeTimeUtcMs").asLong(0L));
                    String reg = b.path("alpharsix").asText("");
                    if (ts > 0 && !reg.isBlank()) {
                        out.add(new AlpharsixPoint(ts, reg.toUpperCase(Locale.ROOT)));
                    }
                }
            }
            out.sort(Comparator.comparingLong(AlpharsixPoint::utcMs));
        } catch (Exception ignored) {
            return List.of();
        }
        return out;
    }

    private static double[] runMonteCarloMaxDdPct(double deposit, double[] pnls, int iterations, long seed) {
        double[] dds = new double[iterations];
        Random rng = new Random(seed);
        int n = pnls.length;
        for (int it = 0; it < iterations; it++) {
            double bal = deposit;
            double peak = deposit;
            double maxDdPct = 0.0;
            for (int k = 0; k < n; k++) {
                bal += pnls[rng.nextInt(n)];
                if (bal > peak) peak = bal;
                double ddPct = peak > 0 ? ((peak - bal) / peak) * 100.0 : 0.0;
                if (ddPct > maxDdPct) maxDdPct = ddPct;
            }
            dds[it] = Math.min(100.0, maxDdPct);
        }
        Arrays.sort(dds);
        return dds;
    }

    private static double percentile(double[] sorted, double p) {
        if (sorted.length == 0) return 0.0;
        int idx = Math.min(sorted.length - 1, Math.max(0, (int) Math.floor(p * (sorted.length - 1))));
        return sorted[idx];
    }

    static String classifyUtcSession(int utcHour) {
        if (utcHour >= 0 && utcHour < 7) return "ASIA";
        if (utcHour >= 7 && utcHour < 13) return "LONDON";
        if (utcHour >= 13 && utcHour < 21) return "NEW_YORK";
        return "ROLLOVER";
    }

    private static String sessionLabelCn(String code) {
        return switch (code) {
            case "ASIA" -> "亚盘 (00-07 UTC)";
            case "LONDON" -> "欧盘 (07-13 UTC)";
            case "NEW_YORK" -> "美盘 (13-21 UTC)";
            default -> "展期/尾盘 (21-24 UTC)";
        };
    }

    private static String weekdayCn(DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
    }

    private static String alpharsixCn(String r) {
        return switch (r) {
            case "HIGH_VOL_TREND" -> "单边爆发";
            case "NORMAL_MOMENTUM" -> "常规动量";
            case "LOW_VOL_RANGE" -> "低波盘整";
            case "HIGH_VOL_CHOP" -> "高波洗盘";
            case "HALT" -> "执行熔断";
            default -> r;
        };
    }

    private static final class BucketAcc {
        final String key;
        final String label;
        int trades = 0;
        int wins = 0;
        double grossProfit = 0.0;
        double grossLoss = 0.0;
        double netProfit = 0.0;

        BucketAcc(String key, String label) {
            this.key = key;
            this.label = label;
        }

        void add(double pnl) {
            trades++;
            netProfit += pnl;
            if (pnl >= 0) {
                wins++;
                grossProfit += pnl;
            } else {
                grossLoss += pnl;
            }
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key);
            m.put("label", label);
            m.put("trades", trades);
            m.put("winRatePct", trades > 0 ? round2(wins * 100.0 / trades) : 0.0);
            m.put("netProfit", round2(netProfit));
            m.put("profitFactor", Math.abs(grossLoss) > 1e-9 ? round2(grossProfit / Math.abs(grossLoss)) : (grossProfit > 0 ? 99.0 : 0.0));
            return m;
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
