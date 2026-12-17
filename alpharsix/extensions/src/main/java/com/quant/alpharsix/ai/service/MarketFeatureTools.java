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

    public enum ResearchClassification { SYNTHETIC, TRAIN, HOLDOUT }

    public record Mt5BacktestFacts(int trades, Double winRate, Double profitFactor, Double drawdownPct) {
        public Mt5BacktestFacts {
            if (trades < 0 || !bounded(winRate, 0, 1) || !bounded(profitFactor, 0, 1e6)
                    || !bounded(drawdownPct, 0, 100)) {
                throw new IllegalArgumentException("Invalid archived backtest aggregates");
            }
        }

        String maskedSummary() {
            return "Trades: " + trades + "; win rate: " + metric(winRate)
                    + "; profit factor: " + metric(profitFactor) + "; drawdown percent: " + metric(drawdownPct);
        }
    }

    public record ResearchTrialFacts(ResearchClassification classification, int trades,
                                     Double deltaBps, Double coverage, Double rankIc) {
        public ResearchTrialFacts {
            if (classification != ResearchClassification.TRAIN && classification != ResearchClassification.SYNTHETIC) {
                throw new IllegalArgumentException("Only development research summaries may be queried");
            }
            if (trades < 0 || !bounded(deltaBps, -1e6, 1e6) || !bounded(coverage, 0, 1) || !bounded(rankIc, -1, 1)) {
                throw new IllegalArgumentException("Invalid research trial aggregates");
            }
        }

        String maskedSummary() {
            return classification.name() + "; trades: " + trades + "; incremental net bps: " + metric(deltaBps)
                    + "; coverage: " + metric(coverage) + "; rank IC: " + metric(rankIc);
        }
    }

    public record CopilotFacts(Mt5BacktestFacts mt5Backtest, ResearchTrialFacts researchTrial) {
        String maskedPromptSuffix() {
            String backtest = mt5Backtest == null ? "" : "Archived MT5 diagnostics: " + mt5Backtest.maskedSummary() + "\n";
            String trial = researchTrial == null ? "" : "Development trial: " + researchTrial.maskedSummary() + "\n";
            return "\n[Read-only aggregate context; human review only]\n" + backtest + trial;
        }
    }

    private static boolean bounded(Double value, double min, double max) {
        return value == null || Double.isFinite(value) && value >= min && value <= max;
    }

    private static String metric(Double value) {
        return value == null ? "Unavailable" : String.format(Locale.ROOT, "%.4f", value);
    }

    /** Only pre-masked numeric and allowlisted context; never pass raw provider payloads. */
    public record PublishedFeatures(String provenance, String indicators, String keyLevels,
                                    String macroWind, String upcomingEvents, CopilotFacts copilotFacts) {
        public PublishedFeatures(String provenance, String indicators, String keyLevels,
                                 String macroWind, String upcomingEvents) {
            this(provenance, indicators, keyLevels, macroWind, upcomingEvents, null);
        }

        public PublishedFeatures withCopilotFacts(CopilotFacts facts) {
            return new PublishedFeatures(provenance, indicators, keyLevels, macroWind, upcomingEvents, facts);
        }

        public String maskedPromptSuffix() {
            return "\n[Published market context]\n" + provenance + "\nIndicators: " + indicators
                    + "\nKey levels: " + keyLevels + "\nMacro wind: " + macroWind
                    + "\nAffected events in next 24h: " + upcomingEvents + "\n"
                    + (copilotFacts == null ? "" : copilotFacts.maskedPromptSuffix());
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
    @Tool("Read masked aggregate diagnostics for the selected archived MT5 backtest; no identifiers")
    public String getMt5BacktestDiagnostics() {
        CopilotFacts facts = currentContext.get().features().copilotFacts();
        return facts == null || facts.mt5Backtest() == null ? "Unavailable" : facts.mt5Backtest().maskedSummary();
    }

    @Tool("Read masked aggregate diagnostics for the selected development research trial; no identifiers")
    public String getResearchTrialSummary() {
        CopilotFacts facts = currentContext.get().features().copilotFacts();
        return facts == null || facts.researchTrial() == null ? "Unavailable" : facts.researchTrial().maskedSummary();
    }
}
