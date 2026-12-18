package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MarketDataPublicationTest {
    @Test
    void readsOnlySelectedSourceFramesAndRejectsSeedsPastFirstTick(@TempDir Path dir) {
        long first = 7_200_000;
        var sync = MarketDataPublication.fromSync(Map.of("symbols", Map.of(
                "XAUUSD", Map.of("status", "LIVE", "warmupSourceKey", "a".repeat(64),
                        "warmupFrames", List.of("H1"), "firstTickUtcMs", first,
                        "spreadSource", "MT5_QUOTE", "spreadPrice", .25),
                "EURUSD", Map.of("status", "LIVE", "warmupSourceKey", "../legacy",
                        "warmupFrames", List.of("H1"), "firstTickUtcMs", first))));
        var warmup = sync.warmups().get("XAUUSD");
        assertEquals(dir.resolve("a".repeat(64)), warmup.directory(dir));
        Bar usable = new Bar("seed", "XAUUSD", Timeframe.H1, first - 3_600_000, first, 2, 3, 1, 2, 1, true);
        Bar future = new Bar("seed", "XAUUSD", Timeframe.H1, first, first + 3_600_000, 2, 3, 1, 2, 1, true);
        Bar omitted = new Bar("seed", "XAUUSD", Timeframe.H4, 0, first, 2, 3, 1, 2, 1, true);
        assertEquals(List.of(usable), warmup.eligible(List.of(usable, future, omitted)));
        assertEquals("PARTIAL", sync.quotes().get("XAUUSD").warmupStatus());
        assertEquals("MT5_QUOTE", sync.quotes().get("XAUUSD").spreadSource());
        assertFalse(sync.warmups().containsKey("EURUSD"));
    }

    @Test
    void carriesFallbackProvenanceButNeverTreatsFileMtimeOrClosedQuotesAsLive(@TempDir Path dir) throws Exception {
        String time = "2026-12-18T02:30:00Z";
        long at = Instant.parse(time).toEpochMilli();
        var publication = MarketDataPublication.fromSync(Map.of("maxStaleSec", 300, "symbols", Map.of(
                "XAUUSD", Map.of("sourceId", "backup-id", "sourceName", "Backup", "fallbackSourceId", "backup-id",
                        "lastUtcIso", time, "status", "LIVE"),
                "GBPJPY", Map.of("sourceId", "csv", "localReuse", true, "lastUtcIso", time, "status", "OFFLINE"),
                "USDJPY", Map.of("sourceId", "market", "lastUtcIso", time, "status", "MARKET_CLOSED"),
                "EURUSD", Map.of("sourceId", "market", "lastUtcIso", time, "status", "STALE"))));
        assertEquals(Map.of("XAUUSD", at, "USDJPY", at), publication.onlineTimes(false));
        assertEquals(Map.of("XAUUSD", at), publication.onlineTimes(true));
        assertEquals(List.of("GBPJPY"), publication.offlineSymbols());
        assertDoesNotThrow(() -> publication.verifyFreshAt(at + 300_000));
        assertThrows(IOException.class, () -> publication.verifyFreshAt(at + 300_001));
        Path manifest = dir.resolve("manifest.json");
        Files.writeString(manifest, "{\"runId\":\"fixture\"}");
        publication.attachTo(manifest);
        var doc = JsonYamlUtils.jsonMapper().readTree(manifest.toFile());
        assertEquals("fixture", doc.path("runId").asText());
        assertEquals("backup-id", doc.at("/marketDataBySymbol/XAUUSD/sourceId").asText());
        assertTrue(doc.at("/marketDataBySymbol/XAUUSD/fallback").asBoolean());
        assertTrue(doc.at("/marketDataBySymbol/GBPJPY/lastBarUtcMs").isNull());
        assertEquals("STALE", doc.at("/marketDataBySymbol/EURUSD/status").asText());
    }
}
