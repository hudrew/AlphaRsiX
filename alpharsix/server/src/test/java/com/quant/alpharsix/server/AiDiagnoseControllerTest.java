package com.quant.alpharsix.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.mask.TemporalPromptMasker;
import com.quant.alpharsix.ai.service.MarketFeatureTools.PublishedFeatures;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TickProvenance;
import com.quant.alpharsix.server.controller.AiController;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.web.GlobalExceptionHandler;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import com.quant.alpharsix.server.service.ResilientMarketOpsService;
import com.quant.alpharsix.server.service.ResearchTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiDiagnoseControllerTest {
    private static final long AS_OF = 1_700_000_000_000L;
    @TempDir Path output;
    private final com.fasterxml.jackson.databind.ObjectMapper json = JsonYamlUtils.jsonMapper();
    private final AlpharsixPortalContext portal = mock(AlpharsixPortalContext.class);
    private final ResilientMarketOpsService ai = mock(ResilientMarketOpsService.class);
    private MockMvc mvc;
    private Path dashboard;

    @BeforeEach
    void setup() throws Exception {
        when(portal.getOutputDir()).thenReturn(output);
        when(portal.loadAiConfigSafe()).thenReturn(new AiAdvisorConfig());
        dashboard = Files.createDirectories(output.resolve("dashboard_data/XAUUSD")).getParent();
        write(dashboard.resolve("manifest.json"), object().put("runId", "R"));
        mvc = MockMvcBuilders.standaloneSetup(new AiController(portal, ai, mock(ResearchTaskService.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void actualEightStatesAndOnlyCausallyClosedCandlesReachAdvisor() throws Exception {
        ObjectNode matrix = object().put("runId", "R").put("tickProvenance", "REAL_MT5_TICKS");
        var frames = matrix.putArray("frames");
        frames.addObject().put("utcMs", AS_OF - 300_000).putObject("symbols")
                .set("XAUUSD", snapshot(AS_OF - 20_000, "BULLISH"));
        // The frame bucket is not the symbol's own publish timestamp.
        frames.addObject().put("utcMs", AS_OF - 1000).putObject("symbols")
                .set("XAUUSD", snapshot(AS_OF + 1000, "BEARISH"));
        matrix.putObject("latestBySymbol").set("XAUUSD", snapshot(AS_OF + 5000, "BEARISH"));
        write(dashboard.resolve("matrix_snapshots.json"), matrix);

        var chart = object().put("runId", "R").put("symbol", "XAUUSD").put("timeframe", "M5");
        var bars = chart.putArray("bars");
        bars.add(bar(AS_OF + 1_000, 9951));
        bars.add(bar(AS_OF - 1_000, 2302).put("rsi", 70).put("ema9", 2300.75));
        bars.add(bar(AS_OF - 301_000, 2301));
        chart.putObject("keyLevels").put("utcMs", AS_OF + 10).put("referencePrice", 2301)
                .put("atrEstimate", 2).put("bullBearPivot", 2380);
        write(dashboard.resolve("XAUUSD/M5_bars_all.json"), chart);
        var radar = object().put("runId", "R");
        radar.putObject("keyLevelsBySymbol").putObject("XAUUSD").put("utcMs", AS_OF - 5_000)
                .put("referencePrice", 2300).put("atrEstimate", 2).put("bullBearPivot", 2304.50);
        write(dashboard.resolve("indicators_radar.json"), radar);

        var macro = object().put("updatedAtUtcMs", AS_OF - 1000).put("stale", true);
        macro.putObject("symbolMacroBias").putObject("XAUUSD").put("bias", "BULLISH").put("score", 0.75)
                .put("privatePayload", "caller-secret");
        write(output.resolve("macro_context.json"), macro);
        var calendar = mock(EconomicCalendarService.class);
        Path csv = output.resolve("news.csv");
        Files.writeString(csv, "fixture");
        Files.setLastModifiedTime(csv, FileTime.fromMillis(AS_OF - 60_000));
        when(portal.createCalendarService()).thenReturn(calendar);
        when(calendar.calendarCsvPath()).thenReturn(csv);
        when(calendar.listEvents(isNull(), eq(false))).thenReturn(List.of(
                event(AS_OF + 60_000, "USD", "XAUUSD"),
                event(AS_OF + 120_000, "EUR", "EURUSD"),
                event(AS_OF + 86_400_001, "JPY", "XAUUSD"),
                event(AS_OF, "GBP", "XAUUSD")));

        doAnswer(invocation -> {
            MultiTimeframeSnapshot snap = invocation.getArgument(1);
            List<Bar> suppliedBars = invocation.getArgument(3);
            PublishedFeatures features = invocation.getArgument(4);
            assertEquals(AS_OF - 20_000, snap.utcTimestampMs());
            assertEquals(8, snap.states().size());
            assertEquals(MarketDirection.BULLISH, snap.states().get(Timeframe.M5).direction());
            assertEquals(MarketDirection.BEARISH, snap.states().get(Timeframe.H4).direction());
            assertEquals(TickProvenance.REAL_MT5_TICKS, snap.tickProvenance());
            assertEquals(List.of(AS_OF - 301_000, AS_OF - 1_000),
                    suppliedBars.stream().map(Bar::closeTimeUtcMs).toList());
            assertTrue(features.indicators().contains("rsi=+70.00"));
            assertTrue(features.keyLevels().contains("pivot=+2.25"));
            assertTrue(features.macroWind().contains("BULLISH score=+0.75 stale=true"));
            assertEquals("PUBLISHED_CALENDAR: in 1min USD/HIGH/CPI", features.upcomingEvents());
            String prompt = TemporalPromptMasker.buildMaskedAlpharsixPrompt(snap, Timeframe.M5, suppliedBars, "")
                    + features.maskedPromptSuffix();
            TemporalPromptMasker.assertNoTemporalLeakage(prompt);
            for (String secret : List.of("2300.75", "2304.50", "9951", "caller-secret", "future actual", "event-secret")) {
                assertFalse(prompt.contains(secret), secret);
            }
            return null;
        }).when(ai).assessAlpharsixResilient(any(), any(), eq(Timeframe.M5), anyList(), any());
        diagnose().andExpect(result -> assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString()));
        verify(ai).assessAlpharsixResilient(any(), any(), eq(Timeframe.M5), anyList(), any());
    }

    @Test
    void rejectsNoCausalSnapshotInsteadOfUsingLaterLatestOrBody() throws Exception {
        var matrix = object().put("runId", "R");
        matrix.putObject("latestBySymbol").set("XAUUSD", snapshot(AS_OF + 30_000, "BULLISH"));
        write(dashboard.resolve("matrix_snapshots.json"), matrix);
        diagnose().andExpect(status().isBadRequest());
        verifyNoInteractions(ai);
    }

    @Test
    void rejectsMixedPublicationEvenWhenBothContainPastRows() throws Exception {
        var matrix = object().put("runId", "R");
        matrix.putObject("latestBySymbol").set("XAUUSD", snapshot(AS_OF - 1000, "BULLISH"));
        write(dashboard.resolve("matrix_snapshots.json"), matrix);
        var chart = object().put("runId", "OTHER_RUN").put("symbol", "XAUUSD").put("timeframe", "M5");
        chart.putArray("bars").add(bar(AS_OF, 2300));
        write(dashboard.resolve("XAUUSD/M5_bars_all.json"), chart);
        diagnose().andExpect(status().isBadRequest());
        verifyNoInteractions(ai);
    }

    @Test
    void latestSnapshotAndMicroSlicesStillOmitFutureOptionalContext() throws Exception {
        var matrix = object().put("runId", "R").put("tickProvenance", "SYNTHETIC_FROM_M1");
        matrix.putObject("latestBySymbol").set("XAUUSD", snapshot(AS_OF - 500, "BULLISH"));
        write(dashboard.resolve("matrix_snapshots.json"), matrix);
        var chart = object().put("runId", "R").put("symbol", "XAUUSD").put("timeframe", "MICRO");
        chart.putArray("bars").add(bar(AS_OF, 2300)).add(bar(AS_OF - 60_000, 2310).put("closed", false));
        write(dashboard.resolve("XAUUSD/MICRO_bars_2023-11-14.json"), chart);
        var macro = object().put("updatedAtUtcMs", AS_OF + 1);
        macro.putObject("symbolMacroBias").putObject("XAUUSD").put("bias", "BULLISH").put("score", 0.9);
        write(output.resolve("macro_context.json"), macro);
        var calendar = mock(EconomicCalendarService.class);
        Path csv = output.resolve("news.csv");
        Files.writeString(csv, "fixture");
        Files.setLastModifiedTime(csv, FileTime.fromMillis(AS_OF + 60_000));
        when(portal.createCalendarService()).thenReturn(calendar);
        when(calendar.calendarCsvPath()).thenReturn(csv);

        doAnswer(invocation -> {
            List<Bar> supplied = invocation.getArgument(3);
            PublishedFeatures features = invocation.getArgument(4);
            assertEquals(1, supplied.size());
            assertEquals(AS_OF, supplied.getFirst().closeTimeUtcMs());
            assertTrue(features.provenance().contains("SYNTHETIC_FROM_M1"));
            assertTrue(features.macroWind().startsWith("Unavailable"));
            assertTrue(features.upcomingEvents().startsWith("Unavailable"));
            return null;
        }).when(ai).assessAlpharsixResilient(any(), any(), eq(Timeframe.MICRO), anyList(), any());
        mvc.perform(post("/api/ai/diagnose").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(object().put("symbol", "XAUUSD").put("timeframe", "MICRO")
                                .put("utcTimestampMs", AS_OF))))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString()));
        verify(ai).assessAlpharsixResilient(any(), any(), eq(Timeframe.MICRO), anyList(), any());
        verify(calendar, never()).listEvents(any(), anyBoolean());
    }

    private org.springframework.test.web.servlet.ResultActions diagnose() throws Exception {
        return mvc.perform(post("/api/ai/diagnose").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(object().put("symbol", "XAUUSD").put("timeframe", "M5")
                        .put("utcTimestampMs", AS_OF).put("alpharsix", "UNTRUSTED").put("direction", "UNTRUSTED")
                        .put("closePrice", 123456))));
    }

    private ObjectNode snapshot(long time, String targetDirection) {
        var row = object().put("utcMs", time).put("mid", 2300.0).put("spreadPips", 3.0)
                .put("microAlignmentScore", 11).put("intradayAlignmentScore", 24)
                .put("macroAlignmentScore", -30).put("overallAlignmentScore", 2);
        var states = row.putObject("states");
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            states.putObject(tf.name()).put("alpharsix", "NORMAL_MOMENTUM")
                    .put("dir", tf == Timeframe.M5 ? targetDirection : "BEARISH")
                    .put("sinceMs", time - 1000).put("conf", 0.62).put("warmup", true)
                    .put("atrRatio", 1.01).put("volPct", 0.72).put("er", 0.39).put("pos", 0.55).put("extra", 0.16);
        }
        return row;
    }

    private ObjectNode bar(long close, double price) {
        return object().put("t", close - 300_000).put("ct", close).put("o", price - 0.20)
                .put("h", price + 0.5).put("l", price - 0.5).put("c", price);
    }

    private EconomicCalendarService.CalendarItem event(long ms, String currency, String symbol) {
        return new EconomicCalendarService.CalendarItem("EVT", ms, "", currency, "", "HIGH",
                "event-secret 2025-01-01", "future actual", "", "", "CPI", "", "", "", ms, ms,
                List.of(symbol), "", "caller-secret");
    }

    private ObjectNode object() { return json.createObjectNode(); }
    private void write(Path file, ObjectNode node) throws Exception {
        json.writeValue(file.toFile(), node);
    }
}
