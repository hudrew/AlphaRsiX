package com.quant.alpharsix.backtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.NewsCalendarCsvReader;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.InstrumentSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EconomicCalendarServiceTest {

    @Test
    void seedingCrudAndCsvBackwardCompatibilityWork(@TempDir Path tempDir) throws Exception {
        InstrumentRegistry registry = InstrumentRegistry.builtInDefaults();
        EconomicCalendarService svc = new EconomicCalendarService(tempDir, 300, 300);

        // 1. Seed standard macro schedule (NFP, CPI, FOMC, Core PCE, Initial Jobless Claims)
        Instant fixedNow = Instant.parse("2026-06-02T10:00:00Z");
        Map<String, Object> seed1 = svc.seedStandardMacroSchedule(registry, fixedNow);
        assertEquals(true, seed1.get("seeded"));
        int added1 = ((Number) seed1.get("addedCount")).intValue();
        assertTrue(added1 >= 15, "Should seed NFP/CPI/FOMC/PCE/Claims for current & next month");

        // Second seed should deduplicate completely
        Map<String, Object> seed2 = svc.seedStandardMacroSchedule(registry, fixedNow);
        assertEquals(0, ((Number) seed2.get("addedCount")).intValue());

        // 2. Manual upsert NFP with actual < forecast -> BULLISH_GOLD
        long nfpMs = Instant.parse("2026-06-05T12:30:00Z").toEpochMilli();
        EconomicCalendarService.CalendarItem nfp = svc.upsertEvent(new EconomicCalendarService.CalendarUpsertRequest(
                "TEST_NFP", nfpMs, null, "USD", "US", "HIGH",
                "US Non-Farm Payrolls (NFP)", "140K", "185K", "190K",
                "NFP", "INVERSE_USD", "MANUAL", "远低于预期, 利多黄金"
        ), registry);
        assertEquals("EXTREME", nfp.goldSensitivity());
        assertEquals("BULLISH_GOLD", nfp.surpriseDirection());
        assertTrue(nfp.affectedSymbols().contains("XAUUSD"));
        assertTrue(nfp.affectedSymbols().contains("EURUSD"));

        // 3. Direct-gold event (Unemployment Rate higher than forecast -> BULLISH_GOLD)
        assertEquals("BULLISH_GOLD", EconomicCalendarService.computeSurpriseDirection("4.4%", "4.1%", "DIRECT_GOLD"));
        assertEquals("BEARISH_GOLD", EconomicCalendarService.computeSurpriseDirection("260K", "185K", "INVERSE_USD"));
        assertEquals("PENDING", EconomicCalendarService.computeSurpriseDirection("", "185K", "INVERSE_USD"));

        // 4. Verify NewsCalendarCsvReader reads the exact same news_calendar.csv cleanly
        List<CalendarEvent> coreEvents = NewsCalendarCsvReader.load(svc.calendarCsvPath(), 300, 300);
        assertTrue(coreEvents.stream().anyMatch(e -> "TEST_NFP".equals(e.eventId())));
        InstrumentSpec xau = registry.require("XAUUSD");
        List<CalendarEvent> xauNews = NewsCalendarCsvReader.filterForInstrument(coreEvents, xau);
        assertTrue(xauNews.stream().anyMatch(e -> "TEST_NFP".equals(e.eventId())));

        // 5. Delete event
        assertTrue(svc.deleteEvent("TEST_NFP", registry));
        assertFalse(svc.listEvents(registry, false).stream().anyMatch(e -> "TEST_NFP".equals(e.eventId())));
    }

    @Test
    void indicatorLinkageOutlookCombinesLiveRadarWithUpcomingEvent(@TempDir Path tempDir) throws Exception {
        InstrumentRegistry registry = InstrumentRegistry.builtInDefaults();
        Path tickDir = Files.createDirectories(tempDir.resolve("ticks"));
        Path dashDir = Files.createDirectories(tempDir.resolve("dashboard_data"));

        EconomicCalendarService svc = new EconomicCalendarService(tickDir, 300, 300);
        long nowMs = Instant.parse("2026-06-05T10:00:00Z").toEpochMilli();
        svc.upsertEvent(new EconomicCalendarService.CalendarUpsertRequest(
                "NFP_LIVE", nowMs + 7_200_000L, null, "USD", "US", "HIGH",
                "US Non-Farm Payrolls (NFP)", "", "185K", "190K",
                "NFP", "INVERSE_USD", "MANUAL", ""
        ), registry);

        // Write synthetic indicators_radar.json for XAUUSD
        ObjectMapper om = new ObjectMapper();
        Map<String, Object> h1Cell = Map.ofEntries(
                Map.entry("close", 3710.5),
                Map.entry("emaAlignment", "BULL_ALIGNED"),
                Map.entry("macdHist", 4.2),
                Map.entry("rsi14", 62.5),
                Map.entry("kdjJ", 68.0),
                Map.entry("bollSqueeze", true),
                Map.entry("bollWidthPct", 0.31),
                Map.entry("pocPrice", 3700.0),
                Map.entry("vahPrice", 3728.0),
                Map.entry("valPrice", 3682.0),
                Map.entry("vwap", 3704.0),
                Map.entry("alpharsix", "HIGH_VOL_TREND"),
                Map.entry("dir", "BULLISH")
        );
        Map<String, Object> radar = Map.of("symbols", Map.of("XAUUSD", Map.of("H1", h1Cell, "H4", h1Cell, "MICRO", h1Cell)));
        om.writeValue(dashDir.resolve("indicators_radar.json").toFile(), radar);

        Map<String, Object> outlook = svc.buildIndicatorLinkageOutlook("XAUUSD", "NFP_LIVE", dashDir, registry, nowMs);
        assertEquals("XAUUSD", outlook.get("symbol"));
        assertEquals(true, outlook.get("hasLiveIndicatorData"));
        assertEquals("BULLISH", outlook.get("technicalBias"));
        assertTrue(((Number) outlook.get("technicalBiasScore")).intValue() > 40);
        assertEquals("PRE_EVENT_24H", outlook.get("eventPhase"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> scenarios = (List<Map<String, Object>>) outlook.get("scenarios");
        assertEquals(3, scenarios.size());
    }

    @Test
    void usdBasePairReversesUsdCatalystDirectionAndSupportsNonGoldRegistry(@TempDir Path tempDir) throws Exception {
        InstrumentRegistry full = InstrumentRegistry.builtInDefaults();
        InstrumentRegistry fxOnly = new InstrumentRegistry(List.of(full.require("USDJPY")));
        Path tickDir = Files.createDirectories(tempDir.resolve("ticks"));
        Path dashDir = Files.createDirectories(tempDir.resolve("dashboard_data"));

        EconomicCalendarService svc = new EconomicCalendarService(tickDir, 300, 300);
        long nowMs = Instant.parse("2026-06-05T13:00:00Z").toEpochMilli();
        // Strong US NFP (260K > 185K) -> strong USD -> BEARISH_GOLD, but BULLISH for USDJPY!
        svc.upsertEvent(new EconomicCalendarService.CalendarUpsertRequest(
                "NFP_STRONG", nowMs - 600_000L, null, "USD", "US", "HIGH",
                "US Non-Farm Payrolls (NFP)", "260K", "185K", "190K",
                "NFP", "INVERSE_USD", "MANUAL", ""
        ), fxOnly);

        ObjectMapper om = new ObjectMapper();
        Map<String, Object> h1Cell = Map.ofEntries(
                Map.entry("close", 155.20),
                Map.entry("emaAlignment", "BULL_ALIGNED"),
                Map.entry("macdHist", 0.15),
                Map.entry("rsi14", 60.0),
                Map.entry("kdjJ", 65.0),
                Map.entry("bollSqueeze", false),
                Map.entry("bollWidthPct", 0.50),
                Map.entry("pocPrice", 154.80),
                Map.entry("vahPrice", 155.60),
                Map.entry("valPrice", 154.20),
                Map.entry("vwap", 155.00),
                Map.entry("alpharsix", "HIGH_VOL_TREND"),
                Map.entry("dir", "BULLISH")
        );
        om.writeValue(dashDir.resolve("indicators_radar.json").toFile(),
                Map.of("symbols", Map.of("USDJPY", Map.of("H1", h1Cell, "H4", h1Cell))));

        // Passing blank symbol on a non-gold registry must fall back cleanly to USDJPY without throwing
        Map<String, Object> outlook = svc.buildIndicatorLinkageOutlook("", "NFP_STRONG", dashDir, fxOnly, nowMs);
        assertEquals("USDJPY", outlook.get("symbol"));
        @SuppressWarnings("unchecked")
        Map<String, Object> verdict = (Map<String, Object>) outlook.get("postEventVerdict");
        assertEquals("BEARISH_GOLD", verdict.get("surpriseDirection"));
        assertEquals("BULLISH", verdict.get("symbolSurpriseBias"));
        assertEquals(true, verdict.get("alignedWithTechnical"));
    }

    @Test
    void nonUsdCatalystFollowsTheEventCurrencyInThePair(@TempDir Path tempDir) throws Exception {
        var registry = InstrumentRegistry.builtInDefaults();
        var calendar = new EconomicCalendarService(tempDir, 300, 300);
        long nowMs = Instant.parse("2026-06-05T13:00:00Z").toEpochMilli();
        calendar.upsertEvent(new EconomicCalendarService.CalendarUpsertRequest(
                "JPY_CPI", nowMs - 600_000L, null, "JPY", "JP", "HIGH", "Tokyo CPI",
                "3.1", "2.0", "2.1", "CPI", "INVERSE_USD", "MANUAL", ""
        ), registry);
        calendar.upsertEvent(new EconomicCalendarService.CalendarUpsertRequest(
                "EUR_CPI", nowMs - 600_000L, null, "EUR", "EU", "HIGH", "Euro Area CPI",
                "3.1", "2.0", "2.1", "CPI", "INVERSE_USD", "MANUAL", ""
        ), registry);

        var yenOutlook = calendar.buildIndicatorLinkageOutlook("USDJPY", "JPY_CPI", tempDir, registry, nowMs);
        assertEquals("BEARISH", ((Map<?, ?>) yenOutlook.get("postEventVerdict")).get("symbolSurpriseBias"));
        var scenarios = (List<?>) yenOutlook.get("scenarios");
        assertEquals("JPY 事件实值高于预期 → 利空 USDJPY", ((Map<?, ?>) scenarios.get(1)).get("trigger"));

        var euroOutlook = calendar.buildIndicatorLinkageOutlook("EURJPY", "EUR_CPI", tempDir, registry, nowMs);
        assertEquals("BULLISH", ((Map<?, ?>) euroOutlook.get("postEventVerdict")).get("symbolSurpriseBias"));
        var unrelatedOutlook = calendar.buildIndicatorLinkageOutlook("XAUUSD", "JPY_CPI", tempDir, registry, nowMs);
        assertEquals("NEUTRAL", ((Map<?, ?>) unrelatedOutlook.get("postEventVerdict")).get("symbolSurpriseBias"));
    }
}
