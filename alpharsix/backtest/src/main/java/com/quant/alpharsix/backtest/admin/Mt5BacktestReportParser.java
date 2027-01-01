package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Multi-format facade for MetaTrader 5 Strategy Tester artifacts:
 * <ul>
 *   <li>MT5 HTML reports (UTF-16LE / UTF-8, English & Simplified Chinese labels) — via {@link Mt5ReportHtmlXmlParser}</li>
 *   <li>MT5 Optimization XML reports (SpreadsheetML Row/Cell) — via {@link Mt5ReportHtmlXmlParser}</li>
 *   <li>MT5 .set parameter files (UTF-16LE / UTF-8, with optimization Start/Step/Stop/Flag)</li>
 *   <li>Standardized MQL5 JSON exports produced by {@code AlpharsixBacktestExporter.mqh} — via {@link Mt5ReportJsonParser}</li>
 * </ul>
 */
public final class Mt5BacktestReportParser {

    private static final DateTimeFormatter MT5_TIME_SEC = DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm:ss");
    private static final DateTimeFormatter MT5_TIME_MIN = DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm");
    private static final DateTimeFormatter ISO_TIME_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private Mt5BacktestReportParser() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SetParamItem(
            String name,
            String value,
            String start,
            String step,
            String stop,
            boolean optimize
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TradeRecord(
            long ticket,
            String symbol,
            String side,          // BUY | SELL
            double volume,
            long openTimeUtcMs,
            long closeTimeUtcMs,
            double openPrice,
            double closePrice,
            double commission,
            double swap,
            double profit,
            double netProfit,
            double balanceAfter,
            String comment
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EquityPoint(
            long utcMs,
            int tradeIndex,
            double balance,
            double equity,
            double drawdownPct
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OptimizationPass(
            int pass,
            double result,
            double profit,
            double expectedPayoff,
            double profitFactor,
            double recoveryFactor,
            double sharpeRatio,
            double equityDdPct,
            int trades,
            Map<String, String> params
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BacktestMetrics(
            double initialDeposit,
            double netProfit,
            double grossProfit,
            double grossLoss,
            double profitFactor,
            double expectedPayoff,
            double recoveryFactor,
            double sharpeRatio,
            double maxBalanceDrawdown,
            double maxBalanceDrawdownPct,
            double maxEquityDrawdown,
            double maxEquityDrawdownPct,
            int totalTrades,
            int winningTrades,
            int losingTrades,
            double winRatePct,
            double avgWin,
            double avgLoss,
            double payoffRatio,
            double largestProfit,
            double largestLoss,
            int maxConsecutiveWins,
            int maxConsecutiveLosses,
            double zScore,
            double lrCorrelation
    ) {}

    public record ParsedReport(
            String eaName,
            String symbol,
            String timeframe,
            String periodRange,
            String modelingMode,
            String currency,
            BacktestMetrics metrics,
            List<SetParamItem> parameters,
            List<TradeRecord> trades,
            List<EquityPoint> equityCurve,
            List<OptimizationPass> optimizationPasses,
            boolean hasForward,
            double forwardNetProfit,
            double forwardProfitFactor,
            String formatDetected
    ) {}

    /**
     * Automatically detects UTF-16LE/UTF-16BE/UTF-8 BOM and decodes raw bytes into text.
     */
    public static String decodeSmartText(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (bytes.length >= 2) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if (b0 == 0xFF && b1 == 0xFE) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
            }
        }
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        int sample = Math.min(bytes.length, 400);
        int oddZeros = 0;
        for (int i = 1; i < sample; i += 2) {
            if (bytes[i] == 0) oddZeros++;
        }
        if (sample > 20 && oddZeros > (sample / 4)) {
            return new String(bytes, StandardCharsets.UTF_16LE);
        }
        return new String(bytes, Charset.forName("UTF-8"));
    }

    /**
     * Parses a MT5 .set file into structured parameter rows.
     */
    public static List<SetParamItem> parseSetContent(String content) {
        List<SetParamItem> result = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return result;
        }
        String[] lines = content.replace("\r\n", "\n").replace("\r", "\n").split("\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#") || line.startsWith("[")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = line.substring(0, eq).trim();
            String rhs = line.substring(eq + 1).trim();
            if (name.isEmpty()) continue;

            if (rhs.contains("||")) {
                String[] parts = rhs.split("\\|\\|", -1);
                String val = parts.length > 0 ? parts[0].trim() : "";
                String start = parts.length > 1 ? parts[1].trim() : "";
                String step = parts.length > 2 ? parts[2].trim() : "";
                String stop = parts.length > 3 ? parts[3].trim() : "";
                boolean opt = parts.length > 4 && ("Y".equalsIgnoreCase(parts[4].trim())
                        || "1".equals(parts[4].trim())
                        || "true".equalsIgnoreCase(parts[4].trim()));
                result.add(new SetParamItem(name, val, start, step, stop, opt));
            } else {
                result.add(new SetParamItem(name, rhs, "", "", "", false));
            }
        }
        return result;
    }

    /**
     * Serializes parameter rows back into MT5 Strategy Tester .set format.
     */
    public static String serializeSetContent(List<SetParamItem> params) {
        StringBuilder sb = new StringBuilder();
        sb.append("; Generated by Market Alpharsix Control Plane - MT5 Backtest Workbench\n");
        if (params != null) {
            for (SetParamItem p : params) {
                if (p == null || p.name() == null || p.name().isBlank()) continue;
                String val = p.value() == null ? "" : p.value().trim();
                boolean hasOptMeta = (p.start() != null && !p.start().isBlank())
                        || (p.stop() != null && !p.stop().isBlank())
                        || p.optimize();
                if (hasOptMeta) {
                    sb.append(p.name().trim()).append('=').append(val)
                            .append("||").append(p.start() == null ? "" : p.start().trim())
                            .append("||").append(p.step() == null ? "" : p.step().trim())
                            .append("||").append(p.stop() == null ? "" : p.stop().trim())
                            .append("||").append(p.optimize() ? "Y" : "N")
                            .append('\n');
                } else {
                    sb.append(p.name().trim()).append('=').append(val).append('\n');
                }
            }
        }
        return sb.toString();
    }

    @FunctionalInterface
    private interface ReportFormatParser {
        ParsedReport parse(String text, List<SetParamItem> explicitParams, String fallbackEa, String fallbackSymbol, String fallbackTf);
    }

    private record FormatStrategy(java.util.function.Predicate<String> detector, ReportFormatParser parser) {}

    private static final List<FormatStrategy> FORMAT_STRATEGIES = List.of(
            new FormatStrategy(t -> t.startsWith("{"), Mt5ReportJsonParser::parseJsonReport),
            new FormatStrategy(
                    t -> t.contains("<Workbook") || t.contains("<Worksheet") || (t.startsWith("<?xml") && t.contains("<Row")),
                    Mt5ReportHtmlXmlParser::parseOptimizationXml
            ),
            new FormatStrategy(t -> true, Mt5ReportHtmlXmlParser::parseHtmlReport)
    );

    /**
     * Auto-detects format (JSON / XML / HTML) via strategy table and parses into a normalized {@link ParsedReport}.
     */
    public static ParsedReport parseReport(String reportText, String setText, String fallbackEa, String fallbackSymbol, String fallbackTf) {
        String text = reportText == null ? "" : reportText.trim();
        List<SetParamItem> explicitParams = parseSetContent(setText);
        for (FormatStrategy strategy : FORMAT_STRATEGIES) {
            if (strategy.detector().test(text)) {
                return strategy.parser().parse(text, explicitParams, fallbackEa, fallbackSymbol, fallbackTf);
            }
        }
        return Mt5ReportHtmlXmlParser.parseHtmlReport(text, explicitParams, fallbackEa, fallbackSymbol, fallbackTf);
    }

    public static BacktestMetrics buildMetricsFromSummaryAndTrades(
            double deposit,
            Double netProfit,
            Double grossProfit,
            Double grossLoss,
            Double profitFactor,
            Double expectedPayoff,
            Double recoveryFactor,
            Double sharpeRatio,
            Double maxBalDd,
            Double maxBalDdPct,
            Double maxEqDd,
            Double maxEqDdPct,
            Integer totalTrades,
            Integer winningTrades,
            Double largestProfit,
            Double largestLoss,
            Integer maxConsecWins,
            Integer maxConsecLosses,
            Double zScore,
            Double lrCorr,
            List<TradeRecord> trades
    ) {
        int calcTotal = trades.size();
        int calcWins = 0;
        double calcGrossP = 0.0;
        double calcGrossL = 0.0;
        double calcLargestP = 0.0;
        double calcLargestL = 0.0;
        int curW = 0, curL = 0, bestW = 0, bestL = 0;
        double bal = deposit;
        double peak = deposit;
        double calcMaxDd = 0.0;
        double calcMaxDdPct = 0.0;
        List<Double> rets = new ArrayList<>();

        for (TradeRecord t : trades) {
            double p = t.netProfit();
            if (p >= 0) {
                calcWins++;
                calcGrossP += p;
                if (p > calcLargestP) calcLargestP = p;
                curW++;
                curL = 0;
                if (curW > bestW) bestW = curW;
            } else {
                calcGrossL += p;
                if (p < calcLargestL) calcLargestL = p;
                curL++;
                curW = 0;
                if (curL > bestL) bestL = curL;
            }
            if (bal > 0) rets.add(p / bal);
            bal += p;
            if (bal > peak) peak = bal;
            double dd = peak - bal;
            double ddPct = peak > 0 ? (dd / peak) * 100.0 : 0.0;
            if (dd > calcMaxDd) calcMaxDd = dd;
            if (ddPct > calcMaxDdPct) calcMaxDdPct = ddPct;
        }

        double gp = grossProfit != null ? Math.abs(grossProfit) : calcGrossP;
        double gl = grossLoss != null ? -Math.abs(grossLoss) : calcGrossL;
        double np = netProfit != null ? netProfit : (gp + gl);
        double pf = profitFactor != null ? profitFactor : (Math.abs(gl) > 1e-9 ? gp / Math.abs(gl) : (gp > 0 ? 99.0 : 0.0));
        int tt = totalTrades != null && totalTrades > 0 ? totalTrades : calcTotal;
        int wt = winningTrades != null ? winningTrades : calcWins;
        int lt = Math.max(0, tt - wt);
        double winRate = tt > 0 ? (wt * 100.0 / tt) : 0.0;
        double avgW = wt > 0 ? (gp / wt) : 0.0;
        double avgL = lt > 0 ? (Math.abs(gl) / lt) : 0.0;
        double payoffRatio = avgL > 1e-9 ? avgW / avgL : (avgW > 0 ? 10.0 : 0.0);
        double ep = expectedPayoff != null ? expectedPayoff : (tt > 0 ? np / tt : 0.0);

        double mBalDd = maxBalDd != null ? Math.abs(maxBalDd) : calcMaxDd;
        double mBalDdPct = maxBalDdPct != null ? Math.abs(maxBalDdPct) : calcMaxDdPct;
        double mEqDd = maxEqDd != null ? Math.abs(maxEqDd) : mBalDd;
        double mEqDdPct = maxEqDdPct != null ? Math.abs(maxEqDdPct) : mBalDdPct;
        double rf = recoveryFactor != null ? recoveryFactor : (mEqDd > 1e-9 ? np / mEqDd : 0.0);
        double sr = sharpeRatio != null ? sharpeRatio : computeSharpe(rets);

        return new BacktestMetrics(
                round2(deposit),
                round2(np),
                round2(gp),
                round2(gl),
                round2(pf),
                round2(ep),
                round2(rf),
                round2(sr),
                round2(mBalDd),
                round2(mBalDdPct),
                round2(mEqDd),
                round2(mEqDdPct),
                tt,
                wt,
                lt,
                round2(winRate),
                round2(avgW),
                round2(avgL),
                round2(payoffRatio),
                round2(largestProfit != null ? largestProfit : calcLargestP),
                round2(largestLoss != null ? largestLoss : calcLargestL),
                maxConsecWins != null ? maxConsecWins : bestW,
                maxConsecLosses != null ? maxConsecLosses : bestL,
                round2(zScore != null ? zScore : 0.0),
                round2(lrCorr != null ? lrCorr : 0.0)
        );
    }

    public static List<EquityPoint> buildEquityCurveFromTrades(double initialDeposit, List<TradeRecord> trades) {
        List<EquityPoint> raw = new ArrayList<>();
        long startTs = trades.isEmpty() ? Instant.now().toEpochMilli() : trades.get(0).openTimeUtcMs();
        raw.add(new EquityPoint(startTs, 0, round2(initialDeposit), round2(initialDeposit), 0.0));
        double bal = initialDeposit;
        double peak = initialDeposit;
        int idx = 1;
        for (TradeRecord t : trades) {
            bal = t.balanceAfter() > 0 ? t.balanceAfter() : (bal + t.netProfit());
            if (bal > peak) peak = bal;
            double ddPct = peak > 0 ? ((peak - bal) / peak) * 100.0 : 0.0;
            raw.add(new EquityPoint(t.closeTimeUtcMs(), idx++, round2(bal), round2(bal), round2(ddPct)));
        }
        if (raw.size() <= 600) {
            return raw;
        }
        List<EquityPoint> sampled = new ArrayList<>(601);
        double step = (double) (raw.size() - 1) / 599.0;
        for (int i = 0; i < 600; i++) {
            sampled.add(raw.get((int) Math.round(i * step)));
        }
        return sampled;
    }

    public static long parseMt5Timestamp(String raw) {
        if (raw == null || raw.isBlank()) return 0L;
        String s = raw.trim();
        try {
            if (s.matches("\\d{13}")) return Long.parseLong(s);
            if (s.matches("\\d{10}")) return Long.parseLong(s) * 1000L;
            if (s.length() >= 19 && s.charAt(4) == '.') {
                return LocalDateTime.parse(s.substring(0, 19), MT5_TIME_SEC).toInstant(ZoneOffset.UTC).toEpochMilli();
            }
            if (s.length() >= 16 && s.charAt(4) == '.') {
                return LocalDateTime.parse(s.substring(0, 16), MT5_TIME_MIN).toInstant(ZoneOffset.UTC).toEpochMilli();
            }
            if (s.length() >= 19 && s.charAt(4) == '-') {
                return LocalDateTime.parse(s.substring(0, 19), ISO_TIME_SEC).toInstant(ZoneOffset.UTC).toEpochMilli();
            }
            return Instant.parse(s).toEpochMilli();
        } catch (Exception ex) {
            return 0L;
        }
    }

    private static double computeSharpe(List<Double> rets) {
        if (rets.size() < 3) return 0.0;
        double mean = rets.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double var = 0.0;
        for (double r : rets) {
            double d = r - mean;
            var += d * d;
        }
        double std = Math.sqrt(var / (rets.size() - 1));
        if (std < 1e-9) return 0.0;
        return (mean / std) * Math.sqrt(Math.min(252.0, rets.size()));
    }

    static String firstNonBlank(String... vals) {
        return com.quant.alpharsix.common.util.SecretMasker.firstNonBlank(vals);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
