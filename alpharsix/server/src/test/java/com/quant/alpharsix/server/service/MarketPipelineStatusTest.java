package com.quant.alpharsix.server.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketPipelineStatusTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String UNPUBLISHED_ID = "fedcba9876543210fedcba9876543210";
    private static final long NOW = 1_800_000_000_000L;

    @TempDir Path output;

    @Test
    void readsOnlyTheGenerationPinnedByThePointerAndFlagsStalenessAfterItWasPublished() throws IOException {
        Path active = publishDirectory(ID, """
                {"runId":"committed","updatedAtUtcMs":1799999990000,
                 "symbols":[{"symbol":"XAUUSD"},{"symbol":"GBPJPY"}],
                 "marketDataMaxStaleSec":60,
                 "marketDataBySymbol":{
                     "XAUUSD":{"sourceId":"fallback","sourceName":"Backup","status":"LIVE","lastBarUtcMs":1799999940000,"fallback":true},
                     "GBPJPY":{"sourceId":"primary","status":"LIVE","lastBarUtcMs":1799999990000},
                     "EURUSD":{"sourceId":"primary","status":"STALE","lastBarUtcMs":1799999000000}
                 }}
                """);
        publishDirectory(UNPUBLISHED_ID, """
                {"runId":"unpublished","symbols":[{"symbol":"USDJPY"}]}
                """);
        pointer(ID);
        var snapshot = MarketPipelineStatus.read(output, List.of("xauusd", "EURUSD", "USDJPY"), NOW);
        var pipeline = snapshot.pipeline();
        assertEquals("PUBLISHED", pipeline.publicationState());
        assertEquals(ID, pipeline.generation());
        assertEquals("committed", pipeline.runId());
        assertEquals(1799999990000L, pipeline.publishedAtUtcMs());
        assertEquals(List.of("XAUUSD", "GBPJPY"), snapshot.activeRunSymbols().stream().map(s -> s.get("symbol")).toList());
        assertEquals(List.of("XAUUSD", "EURUSD", "USDJPY", "GBPJPY"),
                pipeline.symbols().stream().map(MarketPipelineStatus.SymbolStatus::symbol).toList());
        assertEquals(List.of("FALLBACK", "UNAVAILABLE", "UNAVAILABLE", "LIVE"),
                pipeline.symbols().stream().map(MarketPipelineStatus.SymbolStatus::state).toList());
        var xau = pipeline.symbols().getFirst();
        assertEquals("fallback", xau.sourceId());
        assertEquals(60L, xau.quoteAgeSec());
        assertTrue(xau.fallback());
        assertTrue(xau.includedInPublication());
        assertFalse(pipeline.symbols().get(1).includedInPublication());
        assertFalse(pipeline.symbols().getLast().scheduled());
        assertEquals("STALE", MarketPipelineStatus.read(output, List.of("XAUUSD"), NOW + 1)
                .pipeline().symbols().getFirst().state());
        assertTrue(Files.isRegularFile(active.resolve("manifest.json")));
    }

    @Test
    void neverUsesOfflineOrFutureDataAsLiveAndDistinguishesHistoricalMarketClosedLabel() throws IOException {
        publishDirectory(ID, """
                {"runId":"mixed","updatedAtUtcMs":1799999999000,
                 "symbols":[{"symbol":"CSV"},{"symbol":"CLOSED"},{"symbol":"FUTURE"},{"symbol":"UNKNOWN"}],
                 "marketDataMaxStaleSec":300,
                 "marketDataBySymbol":{
                     "CSV":{"sourceId":"local-csv","status":"OFFLINE","lastBarUtcMs":1799999999000},
                     "CLOSED":{"sourceId":"source","status":"MARKET_CLOSED","lastBarUtcMs":1799999000000},
                     "FUTURE":{"sourceId":"source","status":"LIVE","lastBarUtcMs":1800000000001},
                     "UNKNOWN":{"status":"LIVE","lastBarUtcMs":1799999999999}
                 }}
                """);
        pointer(ID);
        var rows = MarketPipelineStatus.read(output, List.of(), NOW).pipeline().symbols();
        assertEquals(List.of("OFFLINE", "MARKET_CLOSED", "UNKNOWN", "UNKNOWN"),
                rows.stream().map(MarketPipelineStatus.SymbolStatus::state).toList());
        assertNull(rows.getFirst().lastBarUtcMs());
        assertNull(rows.get(2).quoteAgeSec());
    }

    @Test
    void disabledFreshnessThresholdDoesNotShowLive() throws IOException {
        publishDirectory(ID, """
                {"runId":"disabled-threshold","symbols":[{"symbol":"XAUUSD"}],"marketDataMaxStaleSec":0,
                 "marketDataBySymbol":{"XAUUSD":{"sourceId":"source","status":"LIVE","lastBarUtcMs":1799999999999}}}
                """);
        pointer(ID);
        var status = MarketPipelineStatus.read(output, List.of(), NOW).pipeline();
        assertNull(status.maxStaleSec());
        assertEquals("UNKNOWN", status.symbols().getFirst().state());
    }

    @Test
    void missingOrMalformedPinnedGenerationNeverFallsBackToLegacyAsHealthy() throws IOException {
        Path dashboard = Files.createDirectories(output.resolve("dashboard_data"));
        Files.writeString(dashboard.resolve("manifest.json"), """
                {"runId":"legacy","symbols":[{"symbol":"XAUUSD"}],"updatedAtUtcMs":1799999999000}
                """);
        var legacy = MarketPipelineStatus.read(output, List.of("XAUUSD"), NOW).pipeline();
        assertEquals("LEGACY", legacy.publicationState());
        assertEquals("UNKNOWN", legacy.symbols().getFirst().state());
        assertNull(legacy.publishedAtUtcMs());

        pointer(ID);
        assertUnavailable();
        publishDirectory(ID, """
                {"runId":"broken","symbols":[{"symbol":"XAUUSD"}]} {"trailing": true}
                """);
        assertUnavailable();
        Files.writeString(dashboard.resolve("active_manifest.json"), "{");
        assertUnavailable();
    }

    private void assertUnavailable() {
        var s = MarketPipelineStatus.read(output, List.of("XAUUSD"), NOW);
        assertEquals("UNAVAILABLE", s.pipeline().publicationState());
        assertNull(s.pipeline().generation());
        assertNull(s.pipeline().runId());
        assertEquals("UNAVAILABLE", s.pipeline().symbols().getFirst().state());
        assertTrue(s.activeRunSymbols().isEmpty());
    }

    private Path publishDirectory(String generation, String manifest) throws IOException {
        Path dir = Files.createDirectories(output.resolve("dashboard_data/generations").resolve(generation));
        Files.writeString(dir.resolve("manifest.json"), manifest);
        return dir;
    }

    private void pointer(String generation) throws IOException {
        Path dashboard = Files.createDirectories(output.resolve("dashboard_data"));
        Files.writeString(dashboard.resolve("active_manifest.json"), "{\"generation\":\"" + generation + "\"}");
    }
}
