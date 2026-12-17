package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.ai.service.MarketFeatureTools.CopilotFacts;
import com.quant.alpharsix.ai.service.MarketFeatureTools.Mt5BacktestFacts;
import com.quant.alpharsix.ai.service.MarketFeatureTools.ResearchClassification;
import com.quant.alpharsix.ai.service.MarketFeatureTools.ResearchTrialFacts;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.server.service.AlpharsixPortalContext.CopilotPageContext;
import com.quant.alpharsix.server.service.ResearchTaskService;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Local-only lookup and safe projection; IDs and user-supplied text never enter model context. */
final class CopilotEvidence {
    private static final Set<String> MARKET_PAGES = Set.of("chart", "matrix");

    private CopilotEvidence() {}

    record Context(String page, String intent, String jobId, UUID trialId) {}
    record Readout(CopilotFacts facts, List<String> hints, boolean available) {}

    static Context validate(CopilotPageContext request) {
        if (request.page() == null || request.intent() == null) throw invalid();
        if (MARKET_PAGES.contains(request.page()) && "EXPLAIN_MARKET".equals(request.intent())
                && request.jobId() == null && request.trialId() == null) {
            return new Context(request.page(), request.intent(), null, null);
        }
        if ("mt5-backtest".equals(request.page()) && "DIAGNOSE_DRAWDOWN".equals(request.intent())
                && request.trialId() == null && request.jobId() != null
                && request.jobId().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,95}")) {
            return new Context(request.page(), request.intent(), request.jobId(), null);
        }
        if ("research".equals(request.page()) && "SUGGEST_FACTORS".equals(request.intent())
                && request.jobId() == null && request.trialId() != null) {
            try {
                var uuid = UUID.fromString(request.trialId());
                if (uuid.toString().equals(request.trialId())) return new Context(request.page(), request.intent(), null, uuid);
            } catch (IllegalArgumentException ignored) {
                // The caller receives one generic validation failure, not raw inputs.
            }
        }
        throw invalid();
    }

    static Readout load(Context page, String symbol, String timeframe, String actor,
                        Mt5BacktestService backtests, ResearchTaskService research) throws IOException {
        if (page.jobId() != null) {
            var m = backtests.copilotArchiveFacts(page.jobId(), symbol, timeframe);
            if (m == null) return unavailable();
            var facts = new Mt5BacktestFacts(m.trades(), m.winRate(), m.profitFactor(), m.drawdownPct());
            return new Readout(new CopilotFacts(facts, null), List.of(
                    "先比较亏损集中在少数交易还是多个交易日。",
                    "用回测归因分别排除时段、星期和行情态，再比较扣费后回撤；这里没有证据直接判定主因。"), true);
        }
        if (page.trialId() != null) {
            if (actor == null || !research.isEnabled()) return unavailable();
            // factor_list is authorized by the DB and SELECTs approved DEV TRAIN only.
            var trials = research.execute(actor, "factor_list", Map.of());
            var facts = approvedTrial(trials, page.trialId(), symbol);
            if (facts == null) return unavailable();
            return new Readout(new CopilotFacts(null, facts), List.of(
                    "假设一：在同一触发集合上加不同观察窗口的方向一致性过滤，对照不加过滤。",
                    "假设二：只按当时可见的波动分位分组，看改进是否集中在少数状态。",
                    "假设三：加跨品种同步方向后，在相同成本和机会集合下比较增量。以上仅供离线验证。"), true);
        }
        return new Readout(null, List.of("结合当前已闭合周期和量化状态核对，AI 不可解除 HALT。"), true);
    }

    static ResearchTrialFacts approvedTrial(JsonNode response, UUID trialId, String symbol) {
        if (response == null || response.has("error") || !response.path("tasks").isArray()) return null;
        for (var task : response.path("tasks")) {
            if (!trialId.toString().equals(task.path("id").asText())) continue;
            var summary = task.path("summary");
            if (!"TRAIN".equals(summary.path("classification").asText())) return null;
            var row = summary.path("results").path(symbol);
            var trades = row.path("A");
            if (!trades.isIntegralNumber() || !trades.canConvertToInt() || trades.asInt() <= 0) return null;
            return new ResearchTrialFacts(ResearchClassification.TRAIN, trades.asInt(),
                    bounded(row.path("delta"), -100_000, 100_000),
                    bounded(row.path("coverage"), 0, 1), bounded(row.path("rankIC"), -1, 1));
        }
        return null;
    }

    private static Double bounded(JsonNode node, double min, double max) {
        double value = node.isNumber() ? node.asDouble() : Double.NaN;
        return Double.isFinite(value) && min <= value && value <= max ? value : null;
    }

    private static Readout unavailable() {
        return new Readout(null, List.of("没有可用于这次诊断的已授权归档或开发区统计。"), false);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Copilot 页面和所选资料不匹配");
    }
}
