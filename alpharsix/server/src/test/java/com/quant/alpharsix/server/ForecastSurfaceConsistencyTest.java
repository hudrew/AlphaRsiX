package com.quant.alpharsix.server;

import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.backtest.admin.SessionBriefingService;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.metrics.DirectionalForecastSynthesizer.Forecast;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.server.controller.TaskAndRunController;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ForecastSurfaceConsistencyTest {
    @TempDir Path root;

    @Test
    void researchForecastHasSameDirectionKeysAndTimeAcrossActualSurfaces() throws Exception {
        var output = root.resolve("output");
        var dashboard = Files.createDirectories(output.resolve("dashboard_data"));
        var now = System.currentTimeMillis();
        var registry = InstrumentRegistry.builtInDefaults();
        var calendar = new EconomicCalendarService(root.resolve("ticks"), 300, 300);
        var ctx = mock(AlpharsixPortalContext.class);
        when(ctx.getOutputDir()).thenReturn(output);
        when(ctx.createCalendarService()).thenReturn(calendar);
        when(ctx.loadRegistrySafe()).thenReturn(registry);
        publish(dashboard, now);

        var outlook = calendar.buildIndicatorLinkageOutlook("XAUUSD", "", dashboard, registry, now);
        var calendarForecast = assertInstanceOf(Forecast.class, outlook.get("forecastSynthesis"));
        assertFalse(Files.exists(calendar.calendarCsvPath()), "Calendar GET must not seed the source");

        var briefing = new SessionBriefingService(output, null).generateOrGet(
                "ASIA", "XAUUSD", true, false, AiAdvisorConfig.defaults(), null, calendar, registry);
        var briefingForecast = assertInstanceOf(Forecast.class, briefing.get("forecastSynthesis"));

        var response = new TaskAndRunController(ctx).getCrossSymbolAnalytics();
        var analytics = assertInstanceOf(Map.class, response.get("analytics"));
        var opportunities = assertInstanceOf(List.class, analytics.get("opportunities"));
        var firstRow = assertInstanceOf(Map.class, opportunities.getFirst());
        var opportunityForecast = assertInstanceOf(Forecast.class, firstRow.get("forecastSynthesis"));

        assertEquals("READY", calendarForecast.status());
        assertEquals("BULLISH", calendarForecast.bias());
        assertEquals(now, calendarForecast.asOfUtcMs());
        assertEquals(98.0, calendarForecast.keySupport(), 1e-9);
        assertEquals(102.0, calendarForecast.keyResistance(), 1e-9);
        assertEquals(calendarForecast, briefingForecast);
        assertEquals(calendarForecast, opportunityForecast);
    }

    private static void publish(Path dir, long now) throws Exception {
        var json = JsonYamlMappers.json();
        var tf = Map.of("warmup", true, "dir", "BULLISH", "sinceMs", now, "alpharsix", "HIGH_VOL_TREND");
        var indicator = Map.of("utcMs", now, "warmedUp", true, "close", 100.0,
                "emaAlignment", "BULL_ALIGNED", "macdHist", 0.5, "rsi14", 60, "dir", "BULLISH");
        var snapshot = Map.of("utcMs", now, "mid", 100.0, "executionHaltActive", false,
                "tickProvenance", "REAL_MT5_TICKS", "states", Map.of("H1", tf, "H4", tf));
        var key = Map.of("utcMs", now, "atrEstimate", 2.0, "confluenceZones",
                List.of(Map.of("centerPrice", 98.0), Map.of("centerPrice", 102.0)));
        json.writeValue(dir.resolve("manifest.json").toFile(), Map.of("runId", "live-consistency"));
        json.writeValue(dir.resolve("matrix_snapshots.json").toFile(),
                Map.of("runId", "live-consistency", "latestBySymbol", Map.of("XAUUSD", snapshot)));
        json.writeValue(dir.resolve("indicators_radar.json").toFile(), Map.of("runId", "live-consistency",
                "symbols", Map.of("XAUUSD", Map.of("H1", indicator, "H4", indicator)), "keyLevelsBySymbol", Map.of("XAUUSD", key)));
        json.writeValue(dir.resolve("cross_symbol_analytics.json").toFile(), Map.of("runId", "live-consistency",
                "analytics", Map.of("opportunities", List.of(Map.of("symbol", "XAUUSD", "bias", "BEARISH")))));
    }
}
