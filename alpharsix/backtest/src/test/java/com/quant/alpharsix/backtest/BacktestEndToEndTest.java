package com.quant.alpharsix.backtest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BacktestEndToEndTest {

    @Test
    void syntheticDemoEndToEndProducesReportsTimelineAndDashboardJson(@TempDir Path tempDir) throws Exception {
        Path out1 = tempDir.resolve("run1");
        BacktestRunner.main(new String[]{
                "--demo-synthetic",
                "--symbol", "XAUUSD,EURUSD",
                "--demo-hours", "6",
                "--ai-mode", "mock",
                "--threads", "2",
                "--output", out1.toString()
        });

        // Verify all required deliverables exist
        assertTrue(Files.exists(out1.resolve("multi_symbol_summary.md")));
        assertTrue(Files.exists(out1.resolve("XAUUSD/evaluation_report.md")));
        assertTrue(Files.exists(out1.resolve("XAUUSD/alpharsix_timeline.csv")));
        assertTrue(Files.exists(out1.resolve("EURUSD/evaluation_report.md")));
        assertTrue(Files.exists(out1.resolve("dashboard_data/manifest.json")));
        assertTrue(Files.exists(out1.resolve("dashboard_data/matrix_snapshots.json")));
        assertTrue(Files.exists(out1.resolve("dashboard_data/XAUUSD/M5_bars_all.json")));
        assertTrue(Files.exists(out1.resolve("dashboard_data/XAUUSD/H1_bars_all.json")));
        assertTrue(Files.exists(out1.resolve("dashboard_data/XAUUSD/metrics_summary.json")));
        assertTrue(Files.exists(out1.resolve("dashboard_data/XAUUSD/ai_assessments.json")));

        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var manifest = json.readTree(out1.resolve("dashboard_data/manifest.json").toFile());
        var metrics = json.readTree(out1.resolve("dashboard_data/XAUUSD/metrics_summary.json").toFile());
        var gate = metrics.path("productionEvidence");
        assertEquals("SYNTHETIC_DEMO", gate.path("code").asText());
        assertTrue(gate.path("eligible").isBoolean());
        assertFalse(gate.path("eligible").asBoolean());
        assertFalse(manifest.path("symbols").get(0).path("productionEvidence").path("eligible").asBoolean(true));
        assertTrue(Files.readString(out1.resolve("XAUUSD/evaluation_report.md")).contains("实盘验收：未验证"));
        assertTrue(Files.readString(out1.resolve("multi_symbol_summary.md")).contains("实盘验收未验证"));

        // Determinism check: run a second time and verify identical timeline CSV
        Path out2 = tempDir.resolve("run2");
        BacktestRunner.main(new String[]{
                "--demo-synthetic",
                "--symbol", "XAUUSD,EURUSD",
                "--demo-hours", "6",
                "--ai-mode", "mock",
                "--threads", "1",
                "--output", out2.toString()
        });

        String tl1 = Files.readString(out1.resolve("XAUUSD/alpharsix_timeline.csv"));
        String tl2 = Files.readString(out2.resolve("XAUUSD/alpharsix_timeline.csv"));
        assertEquals(tl1, tl2, "Multi-threaded and single-threaded runs must be 100% deterministic");
    }
}
