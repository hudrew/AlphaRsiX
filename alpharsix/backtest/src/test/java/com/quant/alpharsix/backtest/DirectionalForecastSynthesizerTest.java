package com.quant.alpharsix.backtest;

import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService.CalendarItem;
import com.quant.alpharsix.backtest.loader.MacroFactorService.SymbolMacroBias;
import com.quant.alpharsix.backtest.metrics.DirectionalForecastSynthesizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DirectionalForecastSynthesizerTest {
    private static final long TIME = 1_800_000_000_000L;
    private static final String SYMBOL = "XAUUSD";
    private static final List<String> TFS = List.of("D1", "H4", "H1", "M30", "M15", "M10", "M5", "MICRO");
    @TempDir Path dir;

    @Test
    void normalizesAndCapsOnlyRelevantEventRisk() throws Exception {
        publish(true, false, TIME, 2.0, "r1");
        var unrelated = forecast(List.of(event("EURUSD")));
        var risky = forecast(List.of(event(SYMBOL)));
        assertEquals("READY", risky.status());
        assertEquals("r1", risky.runId());
        assertEquals(TIME, risky.asOfUtcMs());
        assertEquals("BULLISH", risky.bias());
        assertEquals(4.0, risky.macroContribution());
        assertEquals(1.0, risky.keyLevelRoomAtr());
        assertEquals(1, risky.probBull() + risky.probBear() + risky.probChop(), 1e-12);
        assertEquals(unrelated.score(), risky.score());
        assertEquals("NORMAL", unrelated.calendarRiskLevel());
        assertEquals("HIGH", risky.calendarRiskLevel());
        assertEquals(0.45, risky.confidence());
        assertTrue(unrelated.confidence() > risky.confidence());
    }

    @Test
    void matchesSingleSymbolAndBatchedConsumersForSamePublication() throws Exception {
        publish(true, false, TIME, 2.0, "r1");
        var events = List.of(event(SYMBOL));
        var single = DirectionalForecastSynthesizer.fromDashboardContext(dir, SYMBOL, TIME, null, Map.of(), events);
        var batch = DirectionalForecastSynthesizer.fromDashboardContexts(dir, List.of(SYMBOL, "EURUSD"),
                TIME, null, Map.of(), events);
        assertEquals(single, batch.get(SYMBOL));
        assertEquals("NO_COHERENT_FRESH_SNAPSHOT", batch.get("EURUSD").status());
        assertEquals(98.0, single.keySupport());
        assertEquals(102.0, single.keyResistance());
    }

    @Test
    void excludesFutureEvidenceRejectsMixedRunsAndPreservesHalt() throws Exception {
        publish(false, false, TIME + 1, 0.0, "r1");
        var insufficient = forecast(List.of());
        assertEquals("INSUFFICIENT_DATA", insufficient.status());
        assertEquals(0, insufficient.score());
        assertEquals(0, insufficient.macroContribution());
        assertNull(insufficient.keyLevelRoomAtr());
        publish(true, false, TIME, 0.0, "r0");
        assertEquals("NO_COHERENT_FRESH_SNAPSHOT", forecast(List.of()).status());
        publish(true, false, TIME, 0.0, "r1");
        var stale = DirectionalForecastSynthesizer.fromDashboard(dir, SYMBOL, TIME + 900_001, null, List.of());
        assertEquals("NO_COHERENT_FRESH_SNAPSHOT", stale.status());
        assertEquals(96.0, forecast(List.of()).score(), 1e-9); // No ATR or future flow bonus.
        publish(true, true, TIME, 2.0, "r1");
        var stopped = forecast(List.of());
        assertEquals("HALT", stopped.status());
        assertEquals("NEUTRAL", stopped.bias());
        assertEquals(0, stopped.score());
        assertEquals(0, stopped.confidence());
    }

    private DirectionalForecastSynthesizer.Forecast forecast(List<CalendarItem> events) {
        var macro = new SymbolMacroBias("BULLISH", 0.5, List.of("DXY"), List.of("VIX"));
        return DirectionalForecastSynthesizer.fromDashboard(dir, SYMBOL, TIME + 30_000, macro, events);
    }

    private void publish(boolean warmed, boolean halt, long indicatorAt, double atr, String radarRun) throws Exception {
        var json = JsonYamlMappers.json();
        var states = new LinkedHashMap<String, Object>();
        var indicators = new LinkedHashMap<String, Object>();
        for (var tf : TFS) {
            states.put(tf, Map.of("dir", "BULLISH", "warmup", warmed, "alpharsix", "HIGH_VOL_TREND", "sinceMs", TIME));
            indicators.put(tf, Map.of("utcMs", indicatorAt, "warmedUp", true, "emaAlignment", "BULL_ALIGNED",
                    "macdHist", 0.5, "rsi14", 60, "flowUtcMs", TIME + 1, "flowBuyRatio", 1, "flowSourceMode", "EXCHANGE_VOL"));
        }
        var matrix = Map.of("utcMs", TIME, "mid", 100.0, "states", states, "executionHaltActive", halt,
                "tickProvenance", "REAL_MT5_TICKS");
        var levels = Map.of("utcMs", TIME, "atrEstimate", atr, "confluenceZones",
                List.of(Map.of("centerPrice", 98.0), Map.of("centerPrice", 102.0)));
        json.writeValue(dir.resolve("manifest.json").toFile(), Map.of("runId", "r1"));
        json.writeValue(dir.resolve("matrix_snapshots.json").toFile(), Map.of("runId", "r1", "latestBySymbol", Map.of(SYMBOL, matrix)));
        json.writeValue(dir.resolve("indicators_radar.json").toFile(), Map.of("runId", radarRun,
                "symbols", Map.of(SYMBOL, indicators), "keyLevelsBySymbol", Map.of(SYMBOL, levels)));
    }

    private static CalendarItem event(String symbol) {
        return new CalendarItem("example", TIME + 1, "", "USD", "", "HIGH", "example", "", "", "", "", "",
                "", "", TIME - 1000, TIME + 1000, List.of(symbol), "MANUAL", "");
    }
}
