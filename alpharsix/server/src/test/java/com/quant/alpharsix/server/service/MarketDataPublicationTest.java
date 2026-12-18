package com.quant.alpharsix.server.service;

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
