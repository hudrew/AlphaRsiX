package com.quant.alpharsix.ai.service;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.Collections;
import java.util.Map;
import java.util.Locale;

/**
 * Thread-safe LangChain4j @Tool provider using ThreadLocal scoped context so concurrent
 * multi-symbol threads NEVER overwrite or read another symbol's masked indicators.
 */
public class MarketFeatureTools {

    /** Only pre-masked numeric and allowlisted context; never pass raw provider payloads. */
    public record PublishedFeatures(String provenance, String indicators, String keyLevels,
                                    String macroWind, String upcomingEvents) {
        public String maskedPromptSuffix() {
            return "\n[Published market context]\n" + provenance + "\nIndicators: " + indicators
                    + "\nKey levels: " + keyLevels + "\nMacro wind: " + macroWind
                    + "\nAffected events in next 24h: " + upcomingEvents + "\n";
        }
    }

    private record ToolContext(Map<String, String> timeframeSummaries, String macroRiskSummary,
                               PublishedFeatures features) {}

    private static final PublishedFeatures UNAVAILABLE = new PublishedFeatures(
            "Unavailable", "Unavailable", "Unavailable", "Unavailable", "Unavailable");
    private static final ToolContext EMPTY = new ToolContext(Collections.emptyMap(), "Unknown macro risk.", UNAVAILABLE);
    private final ThreadLocal<ToolContext> currentContext = ThreadLocal.withInitial(() -> EMPTY);

    public void setThreadContext(Map<String, String> tfSummaries, String macroSummary) {
        setThreadContext(tfSummaries, macroSummary, null);
    }

    public void setThreadContext(Map<String, String> tfSummaries, String macroSummary, PublishedFeatures features) {
        Map<String, String> copy = tfSummaries == null ? Collections.emptyMap() : Map.copyOf(tfSummaries);
        String macro = macroSummary != null ? macroSummary : EMPTY.macroRiskSummary();
        currentContext.set(new ToolContext(copy, macro, features == null ? UNAVAILABLE : features));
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
        return ctx.timeframeSummaries().getOrDefault(timeframe.toUpperCase(Locale.ROOT), "No data for requested timeframe");
    }

    @Tool("Query current masked macroeconomic event risk and execution halt status")
    public String getMacroRiskStatus() {
        ToolContext ctx = currentContext.get();
        return ctx.macroRiskSummary() + " | " + ctx.features().macroWind();
    }

    @Tool("Query masked latest closed-bar technical indicators for the current symbol and target timeframe")
    public String getPublishedTechnicalIndicators() {
        return currentContext.get().features().indicators();
    }

    @Tool("Query key price levels as relative ATR offsets only, for the current symbol")
    public String getMaskedKeyLevels() {
        return currentContext.get().features().keyLevels();
    }

    @Tool("Query scheduled events affecting the current symbol within the next 24 hours, in relative minutes")
    public String getUpcomingAffectedCalendarEvents() {
        return currentContext.get().features().upcomingEvents();
    }
}
