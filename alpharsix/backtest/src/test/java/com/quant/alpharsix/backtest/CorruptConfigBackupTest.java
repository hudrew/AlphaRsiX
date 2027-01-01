package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.admin.ChartNotesService;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CorruptConfigBackupTest {

    @Test
    void corruptBacktestConfigIsBackedUpEmptyTokenRejectedAndAgentCannotClaim(@TempDir Path tempDir) throws Exception {
        Path yamlPath = tempDir.resolve("mt5-backtest.yaml");
        Path outDir = Files.createDirectories(tempDir.resolve("output"));
        String original = """
                agentToken: fixture-agent-token
                liveDirGuards:
                  - /live/mt5
                : : broken
                """;
        Files.writeString(yamlPath, original);

        try (AdminEventBus bus = new AdminEventBus();
             Mt5BacktestService svc = new Mt5BacktestService(yamlPath, outDir, bus, null)) {
            svc.submitJobs(Map.of("mockRun", false, "symbol", "XAUUSD", "timeframe", "H1"));
            assertEquals("QUEUED", svc.listJobs().getFirst().status);
            assertEquals(original, Files.readString(yamlPath), "Corrupt backtest config must stay unchanged");
            assertEquals(1, countCorruptBackups(tempDir, "mt5-backtest.yaml"));
            assertFalse(svc.verifyAgentToken(""), "Empty agent token must be rejected");
            assertFalse(svc.verifyAgentToken(null), "Missing agent token must be rejected");
            assertFalse(svc.verifyAgentToken("fixture-agent-token"),
                    "Corrupt backtest config must fail agent token checks until repaired");

            Map<String, Object> poll = svc.pollNextJobForAgent("win-agent");
            assertEquals(false, poll.get("hasJob"), "Agent must not claim jobs while config is corrupt");
            assertEquals("QUEUED", svc.listJobs().getFirst().status);
        }

        try (AdminEventBus bus = new AdminEventBus();
             Mt5BacktestService ignored = new Mt5BacktestService(yamlPath, outDir, bus, null)) {
            assertEquals(original, Files.readString(yamlPath));
            assertEquals(1, countCorruptBackups(tempDir, "mt5-backtest.yaml"),
                    "The same corrupt file must be backed up only once");
        }
    }

    @Test
    void emptyAgentTokenIsRejectedOnHealthyDefaultConfig(@TempDir Path tempDir) throws Exception {
        Path yamlPath = tempDir.resolve("mt5-backtest.yaml");
        Path outDir = Files.createDirectories(tempDir.resolve("output"));
        try (Mt5BacktestService svc = new Mt5BacktestService(yamlPath, outDir, null, null)) {
            assertTrue(Files.exists(yamlPath));
            assertFalse(svc.verifyAgentToken(""));
            assertFalse(svc.verifyAgentToken(null));
            assertFalse(svc.verifyAgentToken("anything"));
        }
    }

    @Test
    void corruptChartNotesAreBackedUpAndLaterSaveDoesNotOverwrite(@TempDir Path tempDir) throws Exception {
        ChartNotesService notesSvc = new ChartNotesService(tempDir);
        notesSvc.addNote("XAUUSD", "H1", 1_700_000_000_000L, 2652.5, "扫损反转", "EQH 假突破上影吸收");
        Path notesPath = tempDir.resolve("chart_notes.json");
        String original = "[{broken";
        Files.writeString(notesPath, original);

        ChartNotesService reloaded = new ChartNotesService(tempDir);
        assertTrue(reloaded.listNotes("XAUUSD", "H1").isEmpty());
        assertEquals(original, Files.readString(notesPath), "Corrupt notes file must stay unchanged after load");
        assertEquals(1, countCorruptBackups(tempDir, "chart_notes.json"));

        assertThrows(Exception.class, () -> reloaded.addNote(
                "XAUUSD", "H1", 1_700_000_000_100L, 2653.0, "复盘", "不得覆盖损坏文件"));
        assertEquals(original, Files.readString(notesPath), "A later save must not overwrite the original notes file");

        reloaded.listNotes(null, null);
        assertEquals(1, countCorruptBackups(tempDir, "chart_notes.json"),
                "The same corrupt notes file must be backed up only once");
    }

    private static long countCorruptBackups(Path dir, String fileName) throws Exception {
        try (var listing = Files.list(dir)) {
            return listing.filter(path -> path.getFileName().toString().startsWith(fileName + ".corrupt.")).count();
        }
    }
}
