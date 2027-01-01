package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.BacktestMetrics;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.EquityPoint;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.OptimizationPass;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.ParsedReport;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.SetParamItem;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.TradeRecord;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Package-private parser for MT5 Strategy Tester HTML reports (EN / ZH labels) and
 * SpreadsheetML Optimization XML files, extracted from {@link Mt5BacktestReportParser}.
 */
final class Mt5ReportHtmlXmlParser {

    private static final Pattern ROW_PATTERN =
            Pattern.compile("<tr[^>]*>(.*?)</tr>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CELL_PATTERN =
            Pattern.compile("<t[dh][^>]*>(.*?)</t[dh]>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("[-+]?\\d[\\d\\s,]*\\.?\\d*");
    private static final Pattern PCT_PATTERN = Pattern.compile("\\(([-+]?\\d[\\d\\s,]*\\.?\\d*)\\s*%\\)");
    private static final Pattern XML_ROW_PATTERN =
            Pattern.compile("<Row[^>]*>(.*?)</Row>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern XML_DATA_PATTERN =
            Pattern.compile("<Data[^>]*>(.*?)</Data>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Map<String, BiConsumer<HtmlReportAccumulator, String>> HTML_LABEL_HANDLERS =
            buildHtmlLabelHandlers();

    private Mt5ReportHtmlXmlParser() {}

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

    private record OpenDealState(
            String side,
            double volume,
            long openTimeUtcMs,
            double openPrice,
            double entryCommission
    ) {}

    private static Map<String, BiConsumer<HtmlReportAccumulator, String>> buildHtmlLabelHandlers() {
        Map<String, BiConsumer<HtmlReportAccumulator, String>> m = new LinkedHashMap<>();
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
        registerLabels(m, (a, val) -> a.netProfit = parseFirstNumber(val),
                "total net profit:", "总净利润:", "总净盈利:", "净利润:");
        registerLabels(m, (a, val) -> a.grossProfit = parseFirstNumber(val), "gross profit:", "毛利:", "总盈利:");
        registerLabels(m, (a, val) -> a.grossLoss = parseFirstNumber(val), "gross loss:", "毛损:", "总亏损:");
        registerLabels(m, (a, val) -> a.profitFactor = parseFirstNumber(val), "profit factor:", "盈利因子:", "利润因子:");
        registerLabels(m, (a, val) -> a.expectedPayoff = parseFirstNumber(val), "expected payoff:", "预期收益:", "期望收益:");
        registerLabels(m, (a, val) -> a.recoveryFactor = parseFirstNumber(val), "recovery factor:", "恢复因子:");
        registerLabels(m, (a, val) -> a.sharpeRatio = parseFirstNumber(val), "sharpe ratio:", "夏普比率:");
        registerLabels(m, (a, val) -> { a.maxBalDd = parseFirstNumber(val); a.maxBalDdPct = parseParenPct(val); },
                "balance drawdown maximal:", "最大余额回撤:", "余额最大回撤:", "最大结余亏损:");
        registerLabels(m, (a, val) -> { a.maxEqDd = parseFirstNumber(val); a.maxEqDdPct = parseParenPct(val); },
                "equity drawdown maximal:", "最大净值回撤:", "净值最大回撤:", "最大净值亏损:");
        registerLabels(m, (a, val) -> { Double n = parseFirstNumber(val); if (n != null) a.totalTrades = (int) Math.round(n); },
                "total trades:", "总交易:", "总交易数:", "交易总计:");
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
            Map<String, BiConsumer<HtmlReportAccumulator, String>> registry,
            BiConsumer<HtmlReportAccumulator, String> handler,
            String... labels
    ) {
        for (String key : labels) {
            registry.put(key, handler);
        }
    }

    static ParsedReport parseHtmlReport(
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
        BacktestMetrics metrics = Mt5BacktestReportParser.buildMetricsFromSummaryAndTrades(
                dep, acc.netProfit, acc.grossProfit, acc.grossLoss, acc.profitFactor, acc.expectedPayoff,
                acc.recoveryFactor, acc.sharpeRatio, acc.maxBalDd, acc.maxBalDdPct, acc.maxEqDd, acc.maxEqDdPct,
                acc.totalTrades, acc.winningTrades, acc.largestProfit, acc.largestLoss, acc.maxConsecWins, acc.maxConsecLosses,
                acc.zScore, acc.lrCorr, trades
        );
        List<EquityPoint> curve = Mt5BacktestReportParser.buildEquityCurveFromTrades(dep, trades);

        return new ParsedReport(
                Mt5BacktestReportParser.firstNonBlank(acc.eaName, fallbackEa, "MT5_EA"),
                Mt5BacktestReportParser.firstNonBlank(acc.symbol, fallbackSymbol, "XAUUSD").toUpperCase(Locale.ROOT),
                Mt5BacktestReportParser.firstNonBlank(acc.timeframe, fallbackTf, "H1").toUpperCase(Locale.ROOT),
                acc.periodRange,
                Mt5BacktestReportParser.firstNonBlank(acc.modeling, "MT5 Strategy Tester"),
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

    static ParsedReport parseOptimizationXml(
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
                Mt5BacktestReportParser.firstNonBlank(fallbackEa, "MT5_Optimization"),
                Mt5BacktestReportParser.firstNonBlank(fallbackSymbol, "XAUUSD").toUpperCase(Locale.ROOT),
                Mt5BacktestReportParser.firstNonBlank(fallbackTf, "H1").toUpperCase(Locale.ROOT),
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

    private static void parseHtmlKeyValueRow(
            List<String> cells,
            HtmlReportAccumulator acc,
            List<SetParamItem> parsedParams
    ) {
        for (int i = 0; i < cells.size(); i++) {
            String label = cells.get(i).trim();
            String low = label.toLowerCase(Locale.ROOT);
            String val = (i + 1 < cells.size()) ? cells.get(i + 1).trim() : "";

            if (low.equals("inputs:") || low.equals("inputs") || label.equals("输入参数:") || label.equals("输入:")) {
                acc.inInputs = true;
                if (!val.isEmpty() && val.contains("=")) {
                    addInlineParam(parsedParams, val);
                    i++;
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

    private static void parseDealRow(
            List<String> cells,
            String fallbackSymbol,
            Map<String, OpenDealState> openPositions,
            List<TradeRecord> trades
    ) {
        long ts = Mt5BacktestReportParser.parseMt5Timestamp(cells.get(0));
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
            String posSide = entry != null ? entry.side() : (isBuy ? "SELL" : "BUY");
            long openTs = entry != null ? entry.openTimeUtcMs() : ts;
            double openPx = entry != null ? entry.openPrice() : price;
            double totalComm = comm + (entry != null ? entry.entryCommission() : 0.0);
            double net = profit + totalComm + swap;
            long ticket = (long) safeNum(cells.get(1));
            if (ticket <= 0) ticket = trades.size() + 1L;
            trades.add(new TradeRecord(
                    ticket,
                    Mt5BacktestReportParser.firstNonBlank(sym, fallbackSymbol, "XAUUSD").toUpperCase(Locale.ROOT),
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

    private static List<String> extractCells(String rowHtml) {
        List<String> cells = new ArrayList<>();
        Matcher cm = CELL_PATTERN.matcher(rowHtml);
        while (cm.find()) {
            String plain = unescapeHtml(TAG_PATTERN.matcher(cm.group(1)).replaceAll(" "))
                    .replaceAll("\\s+", " ")
                    .trim();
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

    private static String extractSymbolCode(String raw) {
        String s = raw.trim();
        int paren = s.indexOf('(');
        if (paren > 0) s = s.substring(0, paren).trim();
        int sp = s.indexOf(' ');
        if (sp > 0) s = s.substring(0, sp).trim();
        return s.toUpperCase(Locale.ROOT);
    }

    private static String[] parsePeriodCell(String val) {
        String tf;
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

    private static String unescapeHtml(String s) {
        return s.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'");
    }
}
