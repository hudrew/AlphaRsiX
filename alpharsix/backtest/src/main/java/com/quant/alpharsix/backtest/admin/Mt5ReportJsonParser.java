package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

/**
 * Package-private parser for standardized MQL5 JSON backtest exports
 * ({@code AlpharsixBacktestExporter.mqh}), extracted from {@link Mt5BacktestReportParser}.
 */
final class Mt5ReportJsonParser {

    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();

    private Mt5ReportJsonParser() {}

    static ParsedReport parseJsonReport(
            String jsonText,
            List<SetParamItem> explicitParams,
            String fallbackEa,
            String fallbackSymbol,
            String fallbackTf
    ) {
        try {
            JsonNode root = JSON.readTree(jsonText);
            String eaName = Mt5BacktestReportParser.firstNonBlank(
                    root.path("eaName").asText(""), root.path("expert").asText(""), fallbackEa, "MT5_EA");
            String symbol = Mt5BacktestReportParser.firstNonBlank(
                    root.path("symbol").asText(""), fallbackSymbol, "XAUUSD").toUpperCase(Locale.ROOT);
            String tf = Mt5BacktestReportParser.firstNonBlank(
                    root.path("timeframe").asText(""), root.path("period").asText(""), fallbackTf, "H1")
                    .toUpperCase(Locale.ROOT);
            String periodRange = root.path("periodRange").asText(
                    (root.path("fromDate").asText("") + " - " + root.path("toDate").asText("")).trim()
            );
            String modeling = root.path("modelingMode").asText("Every tick based on real ticks");
            String currency = root.path("currency").asText("USD");

            List<SetParamItem> params = parseParams(root, explicitParams);
            List<TradeRecord> trades = parseTrades(root, symbol);

            JsonNode m = root.has("metrics") ? root.path("metrics") : root;
            double deposit = m.path("initialDeposit").asDouble(10000.0);
            BacktestMetrics metrics = Mt5BacktestReportParser.buildMetricsFromSummaryAndTrades(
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

            List<EquityPoint> curve = parseCurve(root, deposit, trades);
            List<OptimizationPass> passes = parsePasses(root);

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

    private static List<SetParamItem> parseParams(JsonNode root, List<SetParamItem> explicitParams) {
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
        return params;
    }

    private static List<TradeRecord> parseTrades(JsonNode root, String defaultSymbol) {
        List<TradeRecord> trades = new ArrayList<>();
        if (!root.path("trades").isArray()) {
            return trades;
        }
        long idx = 1;
        for (JsonNode t : root.path("trades")) {
            double profit = t.path("profit").asDouble(0.0);
            double comm = t.path("commission").asDouble(0.0);
            double swap = t.path("swap").asDouble(0.0);
            double net = t.has("netProfit")
                    ? t.path("netProfit").asDouble(profit + comm + swap)
                    : (profit + comm + swap);
            long openMs = t.has("openTimeUtcMs")
                    ? t.path("openTimeUtcMs").asLong(0L)
                    : Mt5BacktestReportParser.parseMt5Timestamp(t.path("openTime").asText(""));
            long closeMs = t.has("closeTimeUtcMs")
                    ? t.path("closeTimeUtcMs").asLong(0L)
                    : Mt5BacktestReportParser.parseMt5Timestamp(t.path("closeTime").asText(""));
            trades.add(new TradeRecord(
                    t.path("ticket").asLong(idx++),
                    Mt5BacktestReportParser.firstNonBlank(t.path("symbol").asText(""), defaultSymbol),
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
        return trades;
    }

    private static List<EquityPoint> parseCurve(JsonNode root, double deposit, List<TradeRecord> trades) {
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
        return curve.isEmpty() ? Mt5BacktestReportParser.buildEquityCurveFromTrades(deposit, trades) : curve;
    }

    private static List<OptimizationPass> parsePasses(JsonNode root) {
        List<OptimizationPass> passes = new ArrayList<>();
        if (!root.path("optimizationPasses").isArray()) {
            return passes;
        }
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
        return passes;
    }

    private static Double optDouble(JsonNode node, String field) {
        return node.has(field) && !node.path(field).isNull() ? node.path(field).asDouble() : null;
    }

    private static Integer optInt(JsonNode node, String field) {
        return node.has(field) && !node.path(field).isNull() ? node.path(field).asInt() : null;
    }
}
