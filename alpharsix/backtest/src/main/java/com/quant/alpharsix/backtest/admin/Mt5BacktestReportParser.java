package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-format parser for MetaTrader 5 Strategy Tester artifacts:
 * <ul>
 *   <li>MT5 HTML reports (UTF-16LE / UTF-8, English & Simplified Chinese labels)</li>
 *   <li>MT5 Optimization XML reports (SpreadsheetML Row/Cell)</li>
 *   <li>MT5 .set parameter files (UTF-16LE / UTF-8, with optimization Start/Step/Stop/Flag)</li>
 *   <li>Standardized MQL5 JSON exports produced by {@code AlpharsixBacktestExporter.mqh}</li>
 * </ul>
 */
public final class Mt5BacktestReportParser {
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();

    private static final Pattern ROW_PATTERN = Pattern.compile("<tr[^>]*>(.*?)</tr>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CELL_PATTERN = Pattern.compile("<t[dh][^>]*>(.*?)</t[dh]>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("[-+]?\\d[\\d\\s,]*\\.?\\d*");
    private static final Pattern PCT_PATTERN = Pattern.compile("\\(([-+]?\\d[\\d\\s,]*\\.?\\d*)\\s*%\\)");
    private static final Pattern XML_ROW_PATTERN = Pattern.compile("<Row[^>]*>(.*?)</Row>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern XML_DATA_PATTERN = Pattern.compile("<Data[^>]*>(.*?)</Data>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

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
        // Heuristic UTF-16LE detection (many zero bytes in odd positions)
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
                boolean opt = parts.length > 4 && ("Y".equalsIgnoreCase(parts[4].trim()) || "1".equals(parts[4].trim()) || "true".equalsIgnoreCase(parts[4].trim()));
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
            new FormatStrategy(t -> t.startsWith("{"), Mt5BacktestReportParser::parseJsonReport),
            new FormatStrategy(t -> t.contains("<Workbook") || t.contains("<Worksheet") || (t.startsWith("<?xml") && t.contains("<Row")),
                    Mt5BacktestReportParser::parseOptimizationXml),
            new FormatStrategy(t -> true, Mt5BacktestReportParser::parseHtmlReport)
    );

    private static final class HtmlReportAccumulator {
        String eaName;
        String symbol;
        String timeframe;
        String periodRange = "";
        String modeling = "";
        String currency = "USD";
        Double initialDeposit;
        Double netProfit;
        Double grossProfit;
        Double grossLoss;
        Double profitFactor;
        Double expectedPayoff;
        Double recoveryFactor;
        Double sharpeRatio;
        Double maxBalDd;
        Double maxBalDdPct;
        Double maxEqDd;
        Double maxEqDdPct;
        Integer totalTrades;
        Integer winningTrades;
        Double largestProfit;
        Double largestLoss;
        Integer maxConsecWins;
        Integer maxConsecLosses;
        Double zScore;
        Double lrCorr;
        boolean hasForward;
        double forwardNetProfit;
        double forwardPf;
        boolean inInputs;

        HtmlReportAccumulator(String fallbackEa, String fallbackSymbol, String fallbackTf) {
            this.eaName = fallbackEa == null ? "" : fallbackEa;
            this.symbol = fallbackSymbol == null ? "" : fallbackSymbol;
            this.timeframe = fallbackTf == null ? "" : fallbackTf;
        }
    }

    private static final Map<String, java.util.function.BiConsumer<HtmlReportAccumulator, String>> HTML_LABEL_HANDLERS =
            buildHtmlLabelHandlers();

    private static Map<String, java.util.function.BiConsumer<HtmlReportAccumulator, String>> buildHtmlLabelHandlers() {
        Map<String, java.util.function.BiConsumer<HtmlReportAccumulator, String>> m = new LinkedHashMap<>();
        registerLabels(m, (a, val) -> { if (!val.isBlank()) a.eaName = val; a.inInputs = false; },
                "expert:", "expert advisor:", "ea交易:", "智能交易:");
        registerLabels(m, (a, val) -> { if (!val.isBlank()) a.symbol = extractSymbolCode(val); a.inInputs = false; },
                "symbol:", "交易品种:", "品种:");
        registerLabels(m, (a, val) -> {
            if (!val.isBlank()) {
                String[] parsed = parsePeriodCell(val);
                if (!parsed[0].isBlank()) a.timeframe = parsed[0];
                if (!parsed[1].isBlank()) a.periodRange = parsed[1];
            }
            a.inInputs = false;
        }, "period:", "周期:", "时间周期:");
        registerLabels(m, (a, val) -> { if (!val.isBlank()) a.currency = val.toUpperCase(Locale.ROOT); },
                "currency:", "货币:", "存款货币:");
        registerLabels(m, (a, val) -> { a.initialDeposit = parseFirstNumber(val); a.inInputs = false; },
                "initial deposit:", "初始入金:", "初始存款:");
        registerLabels(m, (a, val) -> a.netProfit = parseFirstNumber(val), "total net profit:", "总净利润:", "净利润:");
        registerLabels(m, (a, val) -> a.grossProfit = parseFirstNumber(val), "gross profit:", "毛利:");
        registerLabels(m, (a, val) -> a.grossLoss = parseFirstNumber(val), "gross loss:", "毛损:");
        registerLabels(m, (a, val) -> a.profitFactor = parseFirstNumber(val), "profit factor:", "盈利因子:", "利润因子:");
        registerLabels(m, (a, val) -> a.expectedPayoff = parseFirstNumber(val), "expected payoff:", "预期收益:", "期望收益:");
        registerLabels(m, (a, val) -> a.recoveryFactor = parseFirstNumber(val), "recovery factor:", "恢复因子:");
        registerLabels(m, (a, val) -> a.sharpeRatio = parseFirstNumber(val), "sharpe ratio:", "夏普比率:");
        registerLabels(m, (a, val) -> { a.maxBalDd = parseFirstNumber(val); a.maxBalDdPct = parseParenPct(val); },
                "balance drawdown maximal:", "最大余额回撤:", "余额最大回撤:");
        registerLabels(m, (a, val) -> { a.maxEqDd = parseFirstNumber(val); a.maxEqDdPct = parseParenPct(val); },
                "equity drawdown maximal:", "最大净值回撤:", "净值最大回撤:");
        registerLabels(m, (a, val) -> { Double n = parseFirstNumber(val); if (n != null) a.totalTrades = (int) Math.round(n); },
                "total trades:", "总交易:", "总交易数:");
        registerLabels(m, (a, val) -> { Double n = parseFirstNumber(val); if (n != null) a.winningTrades = (int) Math.round(n); },
                "profit trades (% of total):", "盈利交易 (占总计的百分比):", "盈利交易:");
        registerLabels(m, (a, val) -> a.largestProfit = parseFirstNumber(val), "largest profit trade:", "最大盈利交易:");
        registerLabels(m, (a, val) -> a.largestLoss = parseFirstNumber(val), "largest loss trade:", "最大亏损交易:");
        registerLabels(m, (a, val) -> { Double n = parseFirstNumber(val); if (n != null) a.maxConsecWins = (int) Math.round(n); },
                "maximum consecutive wins ($):", "最大连续盈利 (金额):", "最大连续盈利:");
        registerLabels(m, (a, val) -> { Double n = parseFirstNumber(val); if (n != null) a.maxConsecLosses = (int) Math.round(n); },
                "maximum consecutive losses ($):", "最大连续亏损 (金额):", "最大连续亏损:");
        registerLabels(m, (a, val) -> a.zScore = parseFirstNumber(val), "z-score:", "z分数:");
        registerLabels(m, (a, val) -> a.lrCorr = parseFirstNumber(val), "lr correlation:", "线性回归相关性:");
        registerLabels(m, (a, val) -> { Double n = parseFirstNumber(val); if (n != null) { a.hasForward = true; a.forwardNetProfit = n; } },
                "forward result:", "前向结果:", "forward profit:");
        registerLabels(m, (a, val) -> { Double n = parseFirstNumber(val); if (n != null) { a.hasForward = true; a.forwardPf = n; } },
                "forward profit factor:", "前向盈利因子:");
        registerLabels(m, (a, val) -> { if (!val.isBlank()) a.modeling = val; }, "history quality:", "建模:", "model:");
        return Map.copyOf(m);
    }

    private static void registerLabels(
            Map<String, java.util.function.BiConsumer<HtmlReportAccumulator, String>> registry,
            java.util.function.BiConsumer<HtmlReportAccumulator, String> handler,
            String... labels
    ) {
        for (String key : labels) {
            registry.put(key, handler);
        }
    }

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
        return parseHtmlReport(text, explicitParams, fallbackEa, fallbackSymbol, fallbackTf);
    }

    private static ParsedReport parseJsonReport(
            String jsonText,
            List<SetParamItem> explicitParams,
            String fallbackEa,
            String fallbackSymbol,
            String fallbackTf
    ) {
        try {
            JsonNode root = JSON.readTree(jsonText);
            String eaName = firstNonBlank(root.path("eaName").asText(""), root.path("expert").asText(""), fallbackEa, "MT5_EA");
            String symbol = firstNonBlank(root.path("symbol").asText(""), fallbackSymbol, "XAUUSD").toUpperCase(Locale.ROOT);
            String tf = firstNonBlank(root.path("timeframe").asText(""), root.path("period").asText(""), fallbackTf, "H1").toUpperCase(Locale.ROOT);
            String periodRange = root.path("periodRange").asText(
                    (root.path("fromDate").asText("") + " - " + root.path("toDate").asText("")).trim()
            );
            String modeling = root.path("modelingMode").asText("Every tick based on real ticks");
            String currency = root.path("currency").asText("USD");

            List<SetParamItem> params = new ArrayList<>(explicitParams);
            if (params.isEmpty() && root.path("parameters").isArray()) {
                for (JsonNode p : root.path("parameters")) {
                    String n = p.path("name").asText("");
                    if (!n.isBlank()) {
                        params.add(new SetParamItem(
                                n,
                                p.path("value").asText(""),
                                p.path("start").asText(""),
                                p.path("step").asText(""),
                                p.path("stop").asText(""),
                                p.path("optimize").asBoolean(false)
                        ));
                    }
                }
            } else if (params.isEmpty() && root.path("parameters").isObject()) {
                var fields = root.path("parameters").fields();
                while (fields.hasNext()) {
                    var e = fields.next();
                    params.add(new SetParamItem(e.getKey(), e.getValue().asText(""), "", "", "", false));
                }
            }

            List<TradeRecord> trades = new ArrayList<>();
            if (root.path("trades").isArray()) {
                long idx = 1;
                for (JsonNode t : root.path("trades")) {
                    double profit = t.path("profit").asDouble(0.0);
                    double comm = t.path("commission").asDouble(0.0);
                    double swap = t.path("swap").asDouble(0.0);
                    double net = t.has("netProfit") ? t.path("netProfit").asDouble(profit + comm + swap) : (profit + comm + swap);
                    long openMs = t.has("openTimeUtcMs") ? t.path("openTimeUtcMs").asLong(0L) : parseMt5Timestamp(t.path("openTime").asText(""));
                    long closeMs = t.has("closeTimeUtcMs") ? t.path("closeTimeUtcMs").asLong(0L) : parseMt5Timestamp(t.path("closeTime").asText(""));
                    trades.add(new TradeRecord(
                            t.path("ticket").asLong(idx++),
                            firstNonBlank(t.path("symbol").asText(""), symbol),
                            t.path("side").asText("BUY").toUpperCase(Locale.ROOT),
                            t.path("volume").asDouble(0.1),
                            openMs,
                            closeMs > 0 ? closeMs : openMs,
                            t.path("openPrice").asDouble(0.0),
                            t.path("closePrice").asDouble(0.0),
                            comm,
                            swap,
                            profit,
                            net,
                            t.path("balanceAfter").asDouble(0.0),
                            t.path("comment").asText("")
                    ));
                }
            }

            JsonNode m = root.has("metrics") ? root.path("metrics") : root;
            double deposit = m.path("initialDeposit").asDouble(10000.0);
            BacktestMetrics metrics = buildMetricsFromSummaryAndTrades(
                    deposit,
                    optDouble(m, "netProfit"),
                    optDouble(m, "grossProfit"),
                    optDouble(m, "grossLoss"),
                    optDouble(m, "profitFactor"),
                    optDouble(m, "expectedPayoff"),
                    optDouble(m, "recoveryFactor"),
                    optDouble(m, "sharpeRatio"),
                    optDouble(m, "maxBalanceDrawdown"),
                    optDouble(m, "maxBalanceDrawdownPct"),
                    optDouble(m, "maxEquityDrawdown"),
                    optDouble(m, "maxEquityDrawdownPct"),
                    optInt(m, "totalTrades"),
                    optInt(m, "winningTrades"),
                    optDouble(m, "largestProfit"),
                    optDouble(m, "largestLoss"),
                    optInt(m, "maxConsecutiveWins"),
                    optInt(m, "maxConsecutiveLosses"),
                    optDouble(m, "zScore"),
                    optDouble(m, "lrCorrelation"),
                    trades
            );

            List<EquityPoint> curve = new ArrayList<>();
            if (root.path("equityCurve").isArray()) {
                int i = 0;
                for (JsonNode pt : root.path("equityCurve")) {
                    curve.add(new EquityPoint(
                            pt.path("utcMs").asLong(0L),
                            pt.path("tradeIndex").asInt(i++),
                            pt.path("balance").asDouble(deposit),
                            pt.path("equity").asDouble(pt.path("balance").asDouble(deposit)),
                            pt.path("drawdownPct").asDouble(0.0)
                    ));
                }
            }
            if (curve.isEmpty()) {
                curve = buildEquityCurveFromTrades(deposit, trades);
            }

            List<OptimizationPass> passes = new ArrayList<>();
            if (root.path("optimizationPasses").isArray()) {
                for (JsonNode p : root.path("optimizationPasses")) {
                    Map<String, String> pm = new LinkedHashMap<>();
                    if (p.path("params").isObject()) {
                        var it = p.path("params").fields();
                        while (it.hasNext()) {
                            var e = it.next();
                            pm.put(e.getKey(), e.getValue().asText(""));
                        }
                    }
                    passes.add(new OptimizationPass(
                            p.path("pass").asInt(passes.size() + 1),
                            p.path("result").asDouble(0.0),
                            p.path("profit").asDouble(0.0),
                            p.path("expectedPayoff").asDouble(0.0),
                            p.path("profitFactor").asDouble(0.0),
                            p.path("recoveryFactor").asDouble(0.0),
                            p.path("sharpeRatio").asDouble(0.0),
                            p.path("equityDdPct").asDouble(0.0),
                            p.path("trades").asInt(0),
                            pm
                    ));
                }
            }

            return new ParsedReport(
                    eaName, symbol, tf, periodRange, modeling, currency,
                    metrics, params, trades, curve, passes,
                    root.path("hasForward").asBoolean(false),
                    root.path("forwardNetProfit").asDouble(0.0),
                    root.path("forwardProfitFactor").asDouble(0.0),
                    "MQL5_JSON"
            );
        } catch (Exception ex) {
            throw new IllegalArgumentException("无法解析 JSON 回测报告: " + ex.getMessage(), ex);
        }
    }

    private static ParsedReport parseHtmlReport(
            String html,
            List<SetParamItem> explicitParams,
            String fallbackEa,
            String fallbackSymbol,
            String fallbackTf
    ) {
        HtmlReportAccumulator acc = new HtmlReportAccumulator(fallbackEa, fallbackSymbol, fallbackTf);
        List<SetParamItem> parsedParams = new ArrayList<>();
        List<TradeRecord> trades = new ArrayList<>();
        boolean inDeals = false;
        Map<String, OpenDealState> openPositions = new LinkedHashMap<>();

        Matcher rm = ROW_PATTERN.matcher(html);
        while (rm.find()) {
            List<String> cells = extractCells(rm.group(1));
            if (cells.isEmpty()) continue;

            String joined = String.join(" ", cells).trim();
            String joinedLower = joined.toLowerCase(Locale.ROOT);

            if (cells.size() <= 2 && (joinedLower.equals("deals") || joined.equals("成交"))) {
                inDeals = true;
                acc.inInputs = false;
                continue;
            }
            if (cells.size() <= 2 && (joinedLower.equals("orders") || joined.equals("订单"))) {
                inDeals = false;
                acc.inInputs = false;
                continue;
            }
            if (cells.size() >= 10 && ((joinedLower.contains("time") && joinedLower.contains("deal") && joinedLower.contains("profit"))
                    || (joined.contains("时间") && joined.contains("成交") && joined.contains("盈利")))) {
                inDeals = true;
                acc.inInputs = false;
                continue;
            }
            if (inDeals && cells.size() >= 11) {
                parseDealRow(cells, acc.symbol, openPositions, trades);
                continue;
            }
            parseHtmlKeyValueRow(cells, acc, parsedParams);
        }

        List<SetParamItem> finalParams = !explicitParams.isEmpty() ? explicitParams : parsedParams;
        double dep = (acc.initialDeposit != null && acc.initialDeposit > 0) ? acc.initialDeposit : 10000.0;
        BacktestMetrics metrics = buildMetricsFromSummaryAndTrades(
                dep, acc.netProfit, acc.grossProfit, acc.grossLoss, acc.profitFactor, acc.expectedPayoff,
                acc.recoveryFactor, acc.sharpeRatio, acc.maxBalDd, acc.maxBalDdPct, acc.maxEqDd, acc.maxEqDdPct,
                acc.totalTrades, acc.winningTrades, acc.largestProfit, acc.largestLoss, acc.maxConsecWins, acc.maxConsecLosses,
                acc.zScore, acc.lrCorr, trades
        );
        List<EquityPoint> curve = buildEquityCurveFromTrades(dep, trades);

        return new ParsedReport(
                firstNonBlank(acc.eaName, fallbackEa, "MT5_EA"),
                firstNonBlank(acc.symbol, fallbackSymbol, "XAUUSD").toUpperCase(Locale.ROOT),
                firstNonBlank(acc.timeframe, fallbackTf, "H1").toUpperCase(Locale.ROOT),
                acc.periodRange,
                firstNonBlank(acc.modeling, "MT5 Strategy Tester"),
                acc.currency,
                metrics,
                finalParams,
                trades,
                curve,
                List.of(),
                acc.hasForward,
                acc.forwardNetProfit,
                acc.forwardPf,
                "MT5_HTML"
        );
    }

    private static void parseHtmlKeyValueRow(List<String> cells, HtmlReportAccumulator acc, List<SetParamItem> parsedParams) {
        for (int i = 0; i < cells.size(); i++) {
            String label = cells.get(i).trim();
            String low = label.toLowerCase(Locale.ROOT);
            String val = (i + 1 < cells.size()) ? cells.get(i + 1).trim() : "";

            if (low.equals("inputs:") || low.equals("inputs") || label.equals("输入参数:") || label.equals("输入:")) {
                acc.inInputs = true;
                if (!val.isEmpty() && val.contains("=")) {
                    addInlineParam(parsedParams, val);
                }
                continue;
            }
            if (acc.inInputs && label.contains("=") && !label.contains(":") && cells.size() <= 3) {
                addInlineParam(parsedParams, label);
                continue;
            }
            var handler = HTML_LABEL_HANDLERS.getOrDefault(low, HTML_LABEL_HANDLERS.get(label));
            if (handler != null) {
                handler.accept(acc, val);
            }
        }
    }

    private static ParsedReport parseOptimizationXml(
            String xml,
            List<SetParamItem> explicitParams,
            String fallbackEa,
            String fallbackSymbol,
            String fallbackTf
    ) {
        List<List<String>> rows = new ArrayList<>();
        Matcher rm = XML_ROW_PATTERN.matcher(xml);
        while (rm.find()) {
            List<String> cells = new ArrayList<>();
            Matcher cm = XML_DATA_PATTERN.matcher(rm.group(1));
            while (cm.find()) {
                cells.add(unescapeHtml(cm.group(1)).trim());
            }
            if (!cells.isEmpty()) {
                rows.add(cells);
            }
        }
        List<OptimizationPass> passes = new ArrayList<>();
        if (rows.size() >= 2) {
            List<String> headers = rows.get(0);
            int passIdx = findHeader(headers, "pass", "周期", "序号");
            int resIdx = findHeader(headers, "result", "结果", "forward result");
            int profitIdx = findHeader(headers, "profit", "盈利", "利润");
            int payoffIdx = findHeader(headers, "expected payoff", "预期收益");
            int pfIdx = findHeader(headers, "profit factor", "盈利因子");
            int rfIdx = findHeader(headers, "recovery factor", "恢复因子");
            int sharpeIdx = findHeader(headers, "sharpe ratio", "夏普比率");
            int ddIdx = findHeader(headers, "equity dd %", "净值回撤", "drawdown");
            int tradesIdx = findHeader(headers, "trades", "交易");

            int paramStart = Math.max(Math.max(tradesIdx, ddIdx), Math.max(sharpeIdx, profitIdx)) + 1;
            for (int r = 1; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                if (row.size() < 3) continue;
                Map<String, String> pm = new LinkedHashMap<>();
                for (int c = paramStart; c < Math.min(headers.size(), row.size()); c++) {
                    String h = headers.get(c);
                    if (!h.isBlank()) pm.put(h, row.get(c));
                }
                passes.add(new OptimizationPass(
                        (int) Math.round(cellNum(row, passIdx, r)),
                        cellNum(row, resIdx, cellNum(row, profitIdx, 0.0)),
                        cellNum(row, profitIdx, 0.0),
                        cellNum(row, payoffIdx, 0.0),
                        cellNum(row, pfIdx, 0.0),
                        cellNum(row, rfIdx, 0.0),
                        cellNum(row, sharpeIdx, 0.0),
                        cellNum(row, ddIdx, 0.0),
                        (int) Math.round(cellNum(row, tradesIdx, 0.0)),
                        pm
                ));
            }
        }

        OptimizationPass best = passes.stream()
                .max((a, b) -> Double.compare(a.result(), b.result()))
                .orElse(null);

        List<SetParamItem> params = new ArrayList<>(explicitParams);
        if (params.isEmpty() && best != null) {
            best.params().forEach((k, v) -> params.add(new SetParamItem(k, v, "", "", "", true)));
        }
        double deposit = 10000.0;
        BacktestMetrics metrics = best != null
                ? new BacktestMetrics(
                        deposit, best.profit(), Math.max(0, best.profit()), 0,
                        best.profitFactor(), best.expectedPayoff(), best.recoveryFactor(), best.sharpeRatio(),
                        deposit * best.equityDdPct() / 100.0, best.equityDdPct(),
                        deposit * best.equityDdPct() / 100.0, best.equityDdPct(),
                        best.trades(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
                )
                : new BacktestMetrics(deposit, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        return new ParsedReport(
                firstNonBlank(fallbackEa, "MT5_Optimization"),
                firstNonBlank(fallbackSymbol, "XAUUSD").toUpperCase(Locale.ROOT),
                firstNonBlank(fallbackTf, "H1").toUpperCase(Locale.ROOT),
                "",
                "MT5 Optimizer XML (" + passes.size() + " passes)",
                "USD",
                metrics,
                params,
                List.of(),
                List.of(),
                passes,
                false,
                0.0,
                0.0,
                "MT5_OPT_XML"
        );
    }

    private record OpenDealState(String side, double volume, long openTimeUtcMs, double openPrice, double entryCommission) {}

    private static void parseDealRow(
            List<String> cells,
            String fallbackSymbol,
            Map<String, OpenDealState> openPositions,
            List<TradeRecord> trades
    ) {
        // MT5 Deals table standard columns:
        // 0:Time | 1:Deal | 2:Symbol | 3:Type(buy/sell/balance) | 4:Direction(in/out/in/out) |
        // 5:Volume | 6:Price | 7:Order | 8:Commission | 9:Swap | 10:Profit | 11:Balance | 12:Comment
        long ts = parseMt5Timestamp(cells.get(0));
        if (ts <= 0) return;

        String sym = cells.get(2).trim();
        String type = cells.get(3).trim().toLowerCase(Locale.ROOT);
        String dir = cells.get(4).trim().toLowerCase(Locale.ROOT);
        if (type.contains("balance") || type.contains("余额") || dir.isBlank()) {
            return;
        }

        double volume = safeNum(cells.get(5));
        double price = safeNum(cells.get(6));
        String orderKey = cells.size() > 7 ? cells.get(7).trim() : String.valueOf(ts);
        double comm = cells.size() > 8 ? safeNum(cells.get(8)) : 0.0;
        double swap = cells.size() > 9 ? safeNum(cells.get(9)) : 0.0;
        double profit = cells.size() > 10 ? safeNum(cells.get(10)) : 0.0;
        double balance = cells.size() > 11 ? safeNum(cells.get(11)) : 0.0;
        String comment = cells.size() > 12 ? cells.get(12).trim() : "";

        boolean isBuy = type.contains("buy") || type.contains("买");
        String side = isBuy ? "BUY" : "SELL";

        if (dir.equals("in") || dir.equals("入场") || dir.equals("进")) {
            openPositions.put(sym + "|" + orderKey, new OpenDealState(side, volume, ts, price, comm));
            openPositions.put(sym + "|LAST", new OpenDealState(side, volume, ts, price, comm));
            return;
        }

        if (dir.contains("out") || dir.contains("出场") || dir.contains("出")) {
            OpenDealState entry = openPositions.remove(sym + "|" + orderKey);
            if (entry == null) {
                entry = openPositions.remove(sym + "|LAST");
            }
            // Closing a BUY is recorded as a SELL out deal in MT5, so infer entry side inversely if entry unknown
            String posSide = entry != null ? entry.side() : (isBuy ? "SELL" : "BUY");
            long openTs = entry != null ? entry.openTimeUtcMs() : ts;
            double openPx = entry != null ? entry.openPrice() : price;
            double totalComm = comm + (entry != null ? entry.entryCommission() : 0.0);
            double net = profit + totalComm + swap;
            long ticket = (long) safeNum(cells.get(1));
            if (ticket <= 0) ticket = trades.size() + 1L;
            trades.add(new TradeRecord(
                    ticket,
                    firstNonBlank(sym, fallbackSymbol, "XAUUSD").toUpperCase(Locale.ROOT),
                    posSide,
                    volume,
                    openTs,
                    ts,
                    openPx,
                    price,
                    totalComm,
                    swap,
                    profit,
                    net,
                    balance,
                    comment
            ));
        }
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
        int calcLosses = 0;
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
                calcLosses++;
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
        // Downsample if huge (> 600 points) to keep UI snappy while preserving first & last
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

    private static List<String> extractCells(String rowHtml) {
        List<String> cells = new ArrayList<>();
        Matcher cm = CELL_PATTERN.matcher(rowHtml);
        while (cm.find()) {
            String plain = unescapeHtml(TAG_PATTERN.matcher(cm.group(1)).replaceAll(" ")).replaceAll("\\s+", " ").trim();
            cells.add(plain);
        }
        return cells;
    }

    private static void addInlineParam(List<SetParamItem> list, String expr) {
        int eq = expr.indexOf('=');
        if (eq <= 0) return;
        String k = expr.substring(0, eq).trim();
        String v = expr.substring(eq + 1).trim();
        if (!k.isEmpty()) {
            list.add(new SetParamItem(k, v, "", "", "", false));
        }
    }

    private static boolean matchesAny(String lower, String orig, String... keys) {
        for (String k : keys) {
            if (lower.equals(k) || orig.equals(k)) return true;
        }
        return false;
    }

    private static String extractSymbolCode(String raw) {
        String s = raw.trim();
        int paren = s.indexOf('(');
        if (paren > 0) s = s.substring(0, paren).trim();
        int sp = s.indexOf(' ');
        if (sp > 0) s = s.substring(0, sp).trim();
        return s.toUpperCase(Locale.ROOT);
    }

    private static String[] parsePeriodCell(String val) {
        // e.g., "H1 (2025.01.01 - 2025.12.31)" or "M15 (2025.06.01 - 2025.12.01)"
        String tf = "";
        String range = "";
        int paren = val.indexOf('(');
        if (paren > 0) {
            tf = val.substring(0, paren).trim().toUpperCase(Locale.ROOT);
            int close = val.indexOf(')', paren);
            range = close > paren ? val.substring(paren + 1, close).trim() : val.substring(paren + 1).trim();
        } else {
            tf = val.trim().toUpperCase(Locale.ROOT);
        }
        return new String[]{tf, range};
    }

    private static Double parseFirstNumber(String s) {
        if (s == null || s.isBlank()) return null;
        Matcher m = NUMBER_PATTERN.matcher(s.replace('\u00A0', ' '));
        if (!m.find()) return null;
        String cleaned = m.group().replace(" ", "").replace(",", "");
        try {
            return Double.parseDouble(cleaned);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Double parseParenPct(String s) {
        if (s == null || s.isBlank()) return null;
        Matcher m = PCT_PATTERN.matcher(s.replace('\u00A0', ' '));
        if (!m.find()) return null;
        try {
            return Double.parseDouble(m.group(1).replace(" ", "").replace(",", ""));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static double safeNum(String s) {
        Double v = parseFirstNumber(s);
        return v == null ? 0.0 : v;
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

    private static int findHeader(List<String> headers, String... candidates) {
        for (int i = 0; i < headers.size(); i++) {
            String h = headers.get(i).trim().toLowerCase(Locale.ROOT);
            for (String c : candidates) {
                if (h.equals(c) || h.contains(c)) return i;
            }
        }
        return -1;
    }

    private static double cellNum(List<String> row, int idx, double fallback) {
        if (idx < 0 || idx >= row.size()) return fallback;
        Double v = parseFirstNumber(row.get(idx));
        return v != null ? v : fallback;
    }

    private static Double optDouble(JsonNode node, String field) {
        return node.has(field) && !node.path(field).isNull() ? node.path(field).asDouble() : null;
    }

    private static Integer optInt(JsonNode node, String field) {
        return node.has(field) && !node.path(field).isNull() ? node.path(field).asInt() : null;
    }

    private static String unescapeHtml(String s) {
        return s.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'");
    }

    private static String firstNonBlank(String... vals) {
        return com.quant.alpharsix.common.util.SecretMasker.firstNonBlank(vals);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
