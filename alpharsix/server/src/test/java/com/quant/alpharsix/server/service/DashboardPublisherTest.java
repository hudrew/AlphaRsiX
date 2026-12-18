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

    @Test
    void rejectsWrongPayloadScopeMissingBarsAndMalformedJsonBeforeSwitch() throws IOException {
        assertRejected("XAUUSD/M5_bars_all.json", chart("wrong", "XAUUSD", "M5", "all", List.of()));
        assertRejected("XAUUSD/M5_bars_all.json", chart("next", "EURUSD", "M5", "all", List.of()));
        assertRejected("XAUUSD/M5_bars_all.json", chart("next", "XAUUSD", "M15", "all", List.of()));
        assertRejected("XAUUSD/M5_bars_all.json", chart("next", "XAUUSD", "M5", "2026-12-18", List.of()));
        assertRejected("XAUUSD/M5_bars_all.json", Map.of("runId", "next", "symbol", "XAUUSD", "timeframe", "M5", "slice", "all"));
        assertRejected("XAUUSD/M5_bars_all.json", chart("next", "XAUUSD", "M5", "all", Map.of()));
        assertRejectedRaw("XAUUSD/M5_bars_all.json", "{invalid");
        assertRejectedRaw("XAUUSD/M5_bars_all.json",
                "{\"runId\":\"next\",\"runId\":\"next\",\"symbol\":\"XAUUSD\",\"timeframe\":\"M5\",\"slice\":\"all\",\"bars\":[]}");
        assertRejectedRaw("XAUUSD/M5_bars_all.json",
                "{\"runId\":\"next\",\"symbol\":\"XAUUSD\",\"timeframe\":\"M5\",\"slice\":\"all\",\"bars\":[]} {}");
    }

    @Test
    void rejectsOverlappingNonFiniteOrOutOfSliceBarsButAllowsEmptyAndCalendarGaps() throws IOException {
        final long start = Instant.parse("2026-12-18T00:00:00Z").toEpochMilli();
        final long weekend = start + 3L * 86_400_000;
        var first = bar(start, start + 300_000);
        var second = bar(weekend, weekend + 300_000);
        var gap = stage("gap");
        write(gap.resolve("dashboard_data/XAUUSD/M5_bars_all.json"), chart("gap", "XAUUSD", "M5", "all",
                List.of(first, second)));
        DashboardPublisher.publish(gap, output);
        assertEquals("gap", run(DashboardGeneration.active(output).resolve("manifest.json")));

        for (Object rows : List.of(
                List.of(second, first), List.of(first, first), List.of(first, bar(start + 60_000, start + 360_000)),
                List.of(bar(start, start)), List.of(bar(start, start - 1)),
                List.of(Map.of("t", "1766025600000", "ct", start + 300_000, "o", 100, "h", 105, "l", 95, "c", 102)),
                List.of(Map.of("t", start, "ct", start + 300_000, "o", 100, "h", 101, "l", 95, "c", 102)),
                List.of(Map.of("t", start, "ct", start + 300_000, "o", 100, "h", 105, "l", 101, "c", 102)),
                List.of(Map.of("t", start, "ct", start + 300_000, "o", 100, "h", 105, "l", 95)))) {
            assertRejected("XAUUSD/M5_bars_all.json", chart("next", "XAUUSD", "M5", "all", rows));
        }
        assertRejected("XAUUSD/MICRO_bars_2026-12-18.json", chart("next", "XAUUSD", "MICRO", "2026-12-18",
                List.of(bar(start - 60_000, start))));
        assertRejectedRaw("XAUUSD/M5_bars_all.json",
                "{\"runId\":\"next\",\"symbol\":\"XAUUSD\",\"timeframe\":\"M5\",\"slice\":\"all\",\"bars\":[{\"t\":1000,\"ct\":2000,\"o\":100,\"h\":1e999,\"l\":95,\"c\":102}]}");
    }

    @Test
    void validatesLegacyMetricsAndAssessmentShapesAndStageBudget() throws IOException {
        assertRejected("XAUUSD/metrics_summary.json", List.of());
        assertRejected("XAUUSD/metrics_summary.json", Map.of("symbol", "EURUSD", "oos", Map.of()));
        assertRejected("XAUUSD/ai_assessments.json", Map.of("runId", "next"));
        assertRejected("XAUUSD/ai_assessments.json", List.of(Map.of("symbol", "EURUSD")));
        assertRejected("manifest.json", Map.of("runId", "next", "symbols",
                List.of(Map.of("symbol", "XAUUSD", "microSlices", List.of("2026-02-31")))));
        assertRejected("manifest.json", Map.of("runId", "next", "symbols", List.of(
                Map.of("symbol", "XAUUSD", "microSlices", List.of()), Map.of("symbol", "xauusd", "microSlices", List.of()))));
        Path stage = stage("next");
        try (var f = new java.io.RandomAccessFile(stage.resolve("dashboard_data/XAUUSD/M5_bars_all.json").toFile(), "rw")) {
            f.setLength(129L * 1024 * 1024);
        }
        assertRejectedStage(stage);
    }

    private void assertRejected(String asset, Object data) throws IOException {
        Path staged = stage("next");
        write(staged.resolve("dashboard_data").resolve(asset), data);
        assertRejectedStage(staged);
    }

    private void assertRejectedRaw(String asset, String data) throws IOException {
        Path staged = stage("next");
        Files.writeString(staged.resolve("dashboard_data").resolve(asset), data);
        assertRejectedStage(staged);
    }

    private void assertRejectedStage(Path staged) throws IOException {
        Path pointer = output.resolve("dashboard_data").resolve(DashboardGeneration.POINTER);
        if (!Files.exists(pointer)) DashboardPublisher.publish(stage("prior"), output);
        String before = Files.readString(pointer);
        Path active = DashboardGeneration.active(output);
        long count;
        try (var dirs = Files.list(active.getParent())) { count = dirs.count(); }
        assertThrows(IOException.class, () -> DashboardPublisher.publish(staged, output));
        assertEquals(before, Files.readString(pointer));
        assertEquals(active, DashboardGeneration.active(output));
        assertTrue(Files.isDirectory(staged.resolve("dashboard_data")));
        try (var dirs = Files.list(active.getParent())) { assertEquals(count, dirs.count()); }
    }

    private static Map<String, Object> chart(String run, String symbol, String tf, String slice, Object bars) {
        return Map.of("runId", run, "symbol", symbol, "timeframe", tf, "slice", slice, "bars", bars);
    }

    private static Map<String, Object> bar(long start, long end) {
        return Map.of("t", start, "ct", end, "o", 100, "h", 105, "l", 95, "c", 102);
    }

    private Path stage(String run) throws IOException {
        Path stage = Files.createTempDirectory(output, ".test-stage-");
        Path dashboard = Files.createDirectories(stage.resolve("dashboard_data/XAUUSD")).getParent();
        write(dashboard.resolve("manifest.json"), Map.of("runId", run, "symbols",
                List.of(Map.of("symbol", "XAUUSD", "microSlices", List.of("2026-12-18")))));
        for (String file : List.of("matrix_snapshots", "indicators_radar", "alerts_live", "alert_quality",
                "cross_symbol_analytics", "ai_attribution")) {
            write(dashboard.resolve(file + ".json"), Map.of("runId", run));
        }
        for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
            write(dashboard.resolve("XAUUSD/" + tf.name() + "_bars_all.json"),
                    chart(run, "XAUUSD", tf.name(), "all", List.of()));
        }
        write(dashboard.resolve("XAUUSD/MICRO_bars_2026-12-18.json"),
                chart(run, "XAUUSD", "MICRO", "2026-12-18", List.of()));
        write(dashboard.resolve("XAUUSD/metrics_summary.json"), Map.of("symbol", "XAUUSD", "oos", Map.of()));
        write(dashboard.resolve("XAUUSD/ai_assessments.json"), List.of(Map.of("symbol", "XAUUSD", "timeframe", "M5")));
        return stage;
    }

    private static void write(Path file, Object contents) throws IOException {
        JsonYamlUtils.jsonMapper().writeValue(file.toFile(), contents);
    }

    private static String run(Path file) throws IOException {
        return JsonYamlUtils.jsonMapper().readTree(file.toFile()).path("runId").asText();
    }
}
