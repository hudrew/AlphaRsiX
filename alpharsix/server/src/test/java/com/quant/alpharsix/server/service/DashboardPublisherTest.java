package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DashboardPublisherTest {
    @TempDir Path output;

    @Test
    void incompleteOrMixedExportLeavesPriorPointerAndFilesUntouched() throws IOException {
        DashboardPublisher.publish(stage("a"), output);
        Path pointer = output.resolve("dashboard_data").resolve(DashboardGeneration.POINTER);
        String previous = Files.readString(pointer);
        Path pinned = DashboardGeneration.active(output);
        Path stage = stage("b");
        Files.delete(stage.resolve("dashboard_data/XAUUSD/M5_bars_all.json"));
        assertThrows(IOException.class, () -> DashboardPublisher.publish(stage, output));
        assertEquals(previous, Files.readString(pointer));
        assertEquals(pinned, DashboardGeneration.active(output));
        assertEquals("a", run(pinned.resolve("matrix_snapshots.json")));
        Path mixed = stage("c");
        write(mixed.resolve("dashboard_data/indicators_radar.json"), Map.of("runId", "b"));
        assertThrows(IOException.class, () -> DashboardPublisher.publish(mixed, output));
        assertEquals(previous, Files.readString(pointer));
    }

    @Test
    void lateReaderStaysOnOldGenerationAndOptionalFilesAreNotInherited() throws IOException {
        Path legacy = output.resolve("dashboard_data");
        assertEquals(legacy, DashboardGeneration.active(output));
        Path a = stage("a");
        write(a.resolve("dashboard_data/rag_archetypes_is.json"), List.of());
        DashboardPublisher.publish(a, output);
        Path late = DashboardGeneration.active(output);
        Files.setLastModifiedTime(late, FileTime.from(Instant.EPOCH));
        DashboardPublisher.publish(stage("b"), output);
        DashboardPublisher.publish(stage("c"), output);
        Path latest = DashboardGeneration.active(output);
        assertEquals("a", run(late.resolve("manifest.json")));
        assertEquals("a", run(late.resolve("XAUUSD/M5_bars_all.json")));
        assertEquals("c", run(latest.resolve("matrix_snapshots.json")));
        assertFalse(Files.exists(latest.resolve("rag_archetypes_is.json")));
        Files.setLastModifiedTime(late, FileTime.from(Instant.EPOCH));
        DashboardPublisher.publish(stage("d"), output);
        assertFalse(Files.exists(late));
        assertTrue(Files.isDirectory(latest));
    }

    @Test
    void invalidPointerNeverFallsBackToLegacy() throws IOException {
        DashboardPublisher.publish(stage("good"), output);
        write(output.resolve("dashboard_data").resolve(DashboardGeneration.POINTER), Map.of("generation", "../legacy"));
        assertThrows(IOException.class, () -> DashboardGeneration.active(output));
    }

    private Path stage(String run) throws IOException {
        Path stage = Files.createTempDirectory(output, ".test-stage-");
        Path dashboard = Files.createDirectories(stage.resolve("dashboard_data/XAUUSD")).getParent();
        write(dashboard.resolve("manifest.json"), Map.of("runId", run, "symbols",
                List.of(Map.of("symbol", "XAUUSD", "microSlices", List.of("2026-12-18")))));
        for (String file : List.of("matrix_snapshots", "indicators_radar", "alerts_live", "alert_quality",
                "cross_symbol_analytics", "ai_attribution", "XAUUSD/metrics_summary", "XAUUSD/MICRO_bars_2026-12-18")) {
            write(dashboard.resolve(file + ".json"), Map.of("runId", run));
        }
        for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
            write(dashboard.resolve("XAUUSD/" + tf.name() + "_bars_all.json"), Map.of("runId", run));
        }
        write(dashboard.resolve("XAUUSD/ai_assessments.json"), List.of());
        return stage;
    }

    private static void write(Path file, Object contents) throws IOException {
        JsonYamlUtils.jsonMapper().writeValue(file.toFile(), contents);
    }

    private static String run(Path file) throws IOException {
        return JsonYamlUtils.jsonMapper().readTree(file.toFile()).path("runId").asText();
    }
}
