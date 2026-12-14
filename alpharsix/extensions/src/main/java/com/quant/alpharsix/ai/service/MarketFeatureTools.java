package com.quant.alpharsix.ai.service;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.Collections;
import java.util.Map;

/**
 * Thread-safe LangChain4j @Tool provider using ThreadLocal scoped context so concurrent
 * multi-symbol threads NEVER overwrite or read another symbol's masked indicators.
 */
public class MarketFeatureTools {

    public record ToolContext(Map<String, String> timeframeSummaries, String macroRiskSummary) {}

    private static final ToolContext EMPTY = new ToolContext(Collections.emptyMap(), "No active high-impact macro blackout.");
    private final ThreadLocal<ToolContext> currentContext = ThreadLocal.withInitial(() -> EMPTY);

    public void setThreadContext(Map<String, String> tfSummaries, String macroSummary) {
        Map<String, String> copy = tfSummaries == null ? Collections.emptyMap() : Map.copyOf(tfSummaries);
        String macro = macroSummary != null ? macroSummary : EMPTY.macroRiskSummary();
        currentContext.set(new ToolContext(copy, macro));
    }

    public void clearThreadContext() {
        currentContext.remove();
    }

    @Tool("Query masked dimensionless alpharsix indicators for a specific timeframe (e.g. MICRO, M5, M15, H1, H4, D1)")
    public String getMaskedTimeframeIndicators(@P("Timeframe code such as MICRO, M5, M15, H1, H4, D1") String timeframe) {
        if (timeframe == null) {
            return "Unknown timeframe";
        }
        ToolContext ctx = currentContext.get();
        return ctx.timeframeSummaries().getOrDefault(timeframe.toUpperCase(), "No data for timeframe " + timeframe);
    }

    @Tool("Query current masked macroeconomic event risk and execution halt status")
    public String getMacroRiskStatus() {
        return currentContext.get().macroRiskSummary();
    }
}
