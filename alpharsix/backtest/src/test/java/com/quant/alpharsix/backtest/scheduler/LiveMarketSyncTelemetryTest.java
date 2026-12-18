package com.quant.alpharsix.backtest.scheduler;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveMarketSyncTelemetryTest {
    @Test
    void failedAttemptDoesNotAdvanceLastSuccessAndConfiguredSymbolsRemainVisible() {
        var cfg = SchedulerConfig.defaultsDisabled();
        cfg.getLiveMarketSync().setSymbols(List.of("xauusd", "EURUSD"));
        var failure = new AtomicBoolean();
        try (var scheduler = new LiveMarketSyncScheduler(cfg, ignored -> {
            if (failure.get()) throw new IllegalStateException("fixture failure");
            return Map.of("runId", "fixture");
        })) {
            assertNull(scheduler.getSummary().get("lastSuccessUtcIso"));
            assertEquals(List.of("XAUUSD", "EURUSD"), scheduler.getSummary().get("configuredSymbols"));
            scheduler.runJobCycle("TEST");
            String lastSuccess = (String) scheduler.getSummary().get("lastSuccessUtcIso");
            assertEquals("SUCCESS", scheduler.getSummary().get("lastStatus"));
            assertTrue(Instant.parse(lastSuccess).toEpochMilli() > 0);

            failure.set(true);
            scheduler.runJobCycle("TEST");
            var status = scheduler.getSummary();
            assertEquals("FAILED", status.get("lastStatus"));
            assertEquals(lastSuccess, status.get("lastSuccessUtcIso"));
            assertTrue(!Instant.parse((String) status.get("lastFinishedUtcIso")).isBefore(Instant.parse(lastSuccess)));
        }
    }
}
