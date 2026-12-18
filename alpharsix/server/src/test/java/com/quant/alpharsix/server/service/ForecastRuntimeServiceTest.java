package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.ForecastAccuracyTracker;
import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.quant.alpharsix.common.util.UtcFormatters;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ForecastRuntimeServiceTest {
    @TempDir Path output;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void settlesOnlyWithCompleteBarEvidenceInTheExpectedRealLivePublication(boolean versioned) throws Exception {
        var tracker = new ForecastAccuracyTracker(output.resolve("forecast_accuracy"));
        var runtime = new ForecastRuntimeService(output);
        long issued = Instant.parse("2027-01-04T10:00:00Z").toEpochMilli();
        long horizon = 15 * 60_000L;
        tracker.record(new ForecastAccuracyTracker.Forecast("XAUUSD", issued, horizon,
                100.0, 1.0, 0.2, 0.1, "BULL", 0.8, 0.1, 0.1, null, null,
                "SESSION_BRIEFING", "ASIA", "SESSION", "QUANT_V1"));
        tracker.record(new ForecastAccuracyTracker.Forecast("XAUUSD", issued, 10 * 60_000L,
                100.0, 1.0, 0.2, 0.1, "BULL", 0.8, 0.1, 0.1, null, null,
                "CALENDAR_OUTLOOK", "ASIA", "EVENT", "QUANT_V1"));
        Path legacy = Files.createDirectories(output.resolve("runs/live_latest/dashboard_data"));
        var mapper = JsonYamlUtils.jsonMapper();
        Path dash = legacy;
        if (versioned) {
            String generation = "a".repeat(32);
            Path root = Files.createDirectories(output.resolve("dashboard_data"));
            dash = root.resolve(DashboardGeneration.GENERATIONS).resolve(generation);
            mapper.writeValue(root.resolve(DashboardGeneration.POINTER).toFile(), Map.of("generation", generation));
            mapper.writeValue(legacy.resolve("manifest.json").toFile(), Map.of("runId", "uncommitted"));
        }
        Path symbolDir = dash.resolve("XAUUSD");
        Files.createDirectories(symbolDir);
        String date = UtcFormatters.UTC_DAY.format(Instant.ofEpochMilli(issued));
        Path day = symbolDir.resolve("MICRO_bars_" + date + ".json");
        var bars = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 15; i++) bars.add(Map.of("ct", issued + i * 60_000L, "h", 103, "l", 99, "c", 102));

        mapper.writeValue(day.toFile(), Map.of("runId", "synthetic-test", "symbol", "XAUUSD", "bars", bars));
        mapper.writeValue(dash.resolve("manifest.json").toFile(), Map.of("runId", "synthetic-test",
                "tickProvenance", "SYNTHETIC_FROM_M1"));
        runtime.onLiveRefresh("synthetic-test", List.of(), null, null, List.of(), issued + horizon);
        assertEquals(2, runtime.summary().overall().pending());

        // Trusted provenance alone is not enough: an artifact from another run must be ignored.
        mapper.writeValue(dash.resolve("manifest.json").toFile(), Map.of("runId", "real-fixture",
                "tickProvenance", "REAL_MT5_TICKS"));
        mapper.writeValue(dash.resolve("matrix_snapshots.json").toFile(), Map.of(
                "runId", "real-fixture", "tickProvenance", "REAL_MT5_TICKS",
                "latestBySymbol", Map.of("XAUUSD", Map.of("tickProvenance", "REAL_MT5_TICKS"))));
        runtime.onLiveRefresh("real-fixture", List.of(), null, null, List.of(), issued + horizon);
        assertEquals(2, runtime.summary().overall().pending());

        mapper.writeValue(day.toFile(), Map.of("runId", "real-fixture", "symbol", "XAUUSD", "bars", bars));
        runtime.onLiveRefresh("real-fixture", List.of(), null, null, List.of(), issued + horizon);
        assertEquals(0, runtime.summary().overall().pending());
        assertEquals(2, runtime.summary().overall().costVerified());
        assertEquals(1.0, runtime.summary().overall().directionHitRate());
    }

    @Test
    void briefingCutoffUsesExistingSessionBucketsAndDoesNotBackdate() {
        long asian = Instant.parse("2027-01-04T01:00:00Z").toEpochMilli();
        assertEquals(Instant.parse("2027-01-04T06:00:00Z").toEpochMilli(),
                ForecastRuntimeService.briefingEnd(asian, "ASIA"));
        assertEquals(asian, ForecastRuntimeService.briefingEnd(asian, "LONDON"));
        long newYork = Instant.parse("2027-01-04T14:00:00Z").toEpochMilli();
        assertEquals(Instant.parse("2027-01-04T22:00:00Z").toEpochMilli(),
                ForecastRuntimeService.briefingEnd(newYork, "NEW_YORK"));
    }
}
