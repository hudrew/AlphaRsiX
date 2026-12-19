package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.ai.service.MarketFeatureTools.CopilotFacts;
import com.quant.alpharsix.ai.service.MarketFeatureTools.Mt5BacktestFacts;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.server.dto.ControlPlaneDtos.CopilotPageContext;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/** Local-only lookup and safe projection; IDs and user-supplied text never enter model context. */
final class CopilotEvidence {
    private static final Set<String> MARKET_PAGES = Set.of("chart", "matrix");

    private CopilotEvidence() {}

    record Context(String page, String intent, String jobId) {}
    record Readout(CopilotFacts facts, List<String> hints, boolean available) {}

    static Context validate(CopilotPageContext request) {
        if (request.page() == null || request.intent() == null) throw invalid();
        if (MARKET_PAGES.contains(request.page()) && "EXPLAIN_MARKET".equals(request.intent())
                && request.jobId() == null) {
            return new Context(request.page(), request.intent(), null);
        }
        if ("mt5-backtest".equals(request.page()) && "DIAGNOSE_DRAWDOWN".equals(request.intent())
                && request.jobId() != null
                && request.jobId().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,95}")) {
            return new Context(request.page(), request.intent(), request.jobId());
        }
        throw invalid();
    }

    static Readout load(Context page, String symbol, String timeframe,
                        Mt5BacktestService backtests) throws IOException {
        if (page.jobId() != null) {
            var m = backtests.copilotArchiveFacts(page.jobId(), symbol, timeframe);
            if (m == null) return unavailable();
            var facts = new Mt5BacktestFacts(m.trades(), m.winRate(), m.profitFactor(), m.drawdownPct());
            return new Readout(new CopilotFacts(facts), List.of(
                    "先比较亏损集中在少数交易还是多个交易日。",
                    "用回测归因分别排除时段、星期和行情态，再比较扣费后回撤；这里没有证据直接判定主因。"), true);
        }
        return new Readout(null, List.of("结合当前已闭合周期和量化状态核对，AI 不可解除 HALT。"), true);
    }

    private static Readout unavailable() {
        return new Readout(null, List.of("没有可用于这次诊断的已授权归档统计。"), false);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Copilot 页面和所选资料不匹配");
    }
}
