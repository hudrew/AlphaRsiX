package com.quant.alpharsix.backtest;

import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.rag.HistoricalPatternMemoryStore;
import com.quant.alpharsix.backtest.admin.ChartNotesService;
import com.quant.alpharsix.backtest.admin.RunComparisonService;
import com.quant.alpharsix.backtest.loader.DataFileInspector;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.SyntheticTickFeed;
import com.quant.alpharsix.backtest.metrics.AiAttributionAnalyzer;
import com.quant.alpharsix.backtest.metrics.EmpiricalRagBuilder;
import com.quant.alpharsix.backtest.report.DashboardDataExporter;
import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.enums.Timeframe;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.TickProvenance;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class P1FeaturesTest {

    private static InstrumentSpec xauSpec() {
        return new InstrumentSpec("XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL,
                "XAU", "USD", List.of("USD"), 0.10, 100.0, 1.0, 7.0, 8.0, 1.5, 3.0);
    }

    @Test
    void preservesRunAndSymbolTickProvenanceInDashboardArtifacts(@TempDir Path tempDir) throws Exception {
        InstrumentSpec xau = xauSpec();
        AlpharsixEngineConfig config = AlpharsixEngineConfig.defaults();
        EngineRunMeta meta = EngineConfigLoader.createRunMeta(config, "LIVE_POLL")
                .withTickProvenance(TickProvenance.SYNTHETIC_FROM_M1);
        var result = SymbolBacktestPipeline.run(meta, xau, config, IndicatorConfig.defaults(), List.of(),
                SyntheticTickFeed.defaultDemo(xau, 24), SyntheticTickFeed.generateWarmupBars(xau), List.of(), null, 600);
        DashboardDataExporter.exportAll(tempDir, meta, List.of(result), "off");

        var mapper = new ObjectMapper();
        var manifest = mapper.readTree(tempDir.resolve("manifest.json").toFile());
        var matrix = mapper.readTree(tempDir.resolve("matrix_snapshots.json").toFile());
        assertEquals(meta.runId(), matrix.path("runId").asText());
        assertEquals(manifest.path("runId"), matrix.path("runId"));
        assertEquals("SYNTHETIC_FROM_M1", manifest.path("tickProvenance").asText());
        assertEquals(manifest.path("tickProvenance"), matrix.path("tickProvenance"));
        var latest = matrix.path("latestBySymbol").path("XAUUSD");
        assertEquals("SYNTHETIC_FROM_M1", latest.path("tickProvenance").asText());
        assertEquals("SYNTHETIC_M1_TICKS", latest.path("microDegradedReason").asText());
    }

    @Test
    void f4RunComparisonSensitivityGridAndWalkForwardWorkEndToEnd(@TempDir Path tempDir) throws Exception {
        InstrumentSpec xau = xauSpec();
        AlpharsixEngineConfig cfgA = AlpharsixEngineConfig.defaults();
        AlpharsixEngineConfig cfgB = AlpharsixEngineConfig.defaults();
        cfgB.getBar().setTrendEnterAtrRatio(1.40);

        EngineRunMeta metaA = EngineConfigLoader.createRunMeta(cfgA, "BACKTEST");
        EngineRunMeta metaB = EngineConfigLoader.createRunMeta(cfgB, "BACKTEST");

        SymbolBacktestPipeline.SymbolRunResult resA = SymbolBacktestPipeline.run(
                metaA, xau, cfgA, IndicatorConfig.defaults(), List.of(),
                SyntheticTickFeed.defaultDemo(xau, 24), SyntheticTickFeed.generateWarmupBars(xau), List.of(), null, 600);
        SymbolBacktestPipeline.SymbolRunResult resB = SymbolBacktestPipeline.run(
                metaB, xau, cfgB, IndicatorConfig.defaults(), List.of(),
                SyntheticTickFeed.defaultDemo(xau, 24), SyntheticTickFeed.generateWarmupBars(xau), List.of(), null, 600);

        DashboardDataExporter.exportAll(tempDir.resolve("runs/runA/dashboard_data"), metaA, List.of(resA), "off");
        DashboardDataExporter.exportAll(tempDir.resolve("runs/runB/dashboard_data"), metaB, List.of(resB), "off");

        Map<String, Object> diff = RunComparisonService.compareRuns(tempDir, "runA", "runB");
        List<?> configDiffs = (List<?>) diff.get("configDiffs");
        assertFalse(configDiffs.isEmpty(), "Changing bar.trendEnterAtrRatio must appear in configDiffs");
        List<?> deltas = (List<?>) diff.get("deltas");
        assertEquals(Timeframe.PUBLIC_TIMEFRAMES.size(), deltas.size());

        // 2D parameter sensitivity grid (2x2)
        Map<String, Object> grid = RunComparisonService.runSensitivityGrid(
                tempDir, xau, cfgA, null, SyntheticTickFeed.generateWarmupBars(xau), List.of(), 24,
                Timeframe.M15, "bar.trendEnterAtrRatio", List.of(1.15, 1.35),
                "bar.trendEnterEr10", List.of(0.35, 0.45));
        assertEquals(4, ((List<?>) grid.get("cells")).size());
        assertNotNull(grid.get("bestCell"));
        assertTrue(Files.exists(tempDir.resolve("grid_experiment_latest.json")));

        // 3-fold Walk-Forward
        Map<String, Object> wf = RunComparisonService.runWalkForward(
                tempDir, xau, cfgA, null, SyntheticTickFeed.generateWarmupBars(xau), List.of(), 48, Timeframe.M15, 3);
        assertEquals(3, ((List<?>) wf.get("folds")).size());
        assertNotNull(wf.get("stabilityRating"));
        assertTrue(Files.exists(tempDir.resolve("walk_forward_latest.json")));
    }

    @Test
    void f5BuildsInSampleOnlyRagAndComputesAiAttribution(@TempDir Path tempDir) throws Exception {
        InstrumentSpec xau = xauSpec();
        AlpharsixEngineConfig engCfg = AlpharsixEngineConfig.defaults();
        AiAdvisorConfig aiCfg = AiAdvisorConfig.defaults();
        aiCfg.setMode("mock");
        aiCfg.setCacheFilePath(tempDir.resolve("ai_cache.jsonl").toString());

        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(aiCfg)) {
            EngineRunMeta meta = EngineConfigLoader.createRunMeta(engCfg, "BACKTEST");
            SymbolBacktestPipeline.SymbolRunResult res = SymbolBacktestPipeline.run(
                    meta, xau, engCfg, IndicatorConfig.defaults(), List.of(),
                    SyntheticTickFeed.defaultDemo(xau, 48), SyntheticTickFeed.generateWarmupBars(xau), List.of(), advisor, 600);

            Path ragFile = tempDir.resolve("rag_archetypes_is.json");
            List<HistoricalPatternMemoryStore.PatternArchetype> emp =
                    EmpiricalRagBuilder.buildAndPersist(List.of(res), ragFile);
            assertFalse(emp.isEmpty(), "IS empirical RAG builder should extract archetypes from IS bars");
            assertTrue(emp.stream().allMatch(a -> "EMPIRICAL_IS".equals(a.source()) && a.sampleCount() >= 4));

            HistoricalPatternMemoryStore store = new HistoricalPatternMemoryStore();
            int loaded = store.loadEmpiricalFromJson(ragFile);
            assertEquals(emp.size(), loaded);

            AiAttributionAnalyzer.AiAttributionReport attr = AiAttributionAnalyzer.analyze(List.of(res));
            assertEquals(res.aiAssessments().size(), attr.totalAssessments());
            assertTrue(attr.avgLatencyMs() >= 0.0);
        }
    }

    @Test
    void f6DataFileInspectorAndF7ChartNotesServiceWork(@TempDir Path tempDir) throws Exception {
        Path csv = tempDir.resolve("XAUUSD.csv");
        String content = """
                <DATE>\t<TIME>\t<BID>\t<ASK>
                2026.01.05\t10:00:00.000\t2650.00\t2650.20
                2026.01.05\t10:00:05.000\t2650.10\t2650.30
                2026.01.05\t10:00:03.000\t2650.05\t2650.25
                2026.01.05\t10:15:00.000\t2651.00\t2652.10
                """;
        Files.writeString(csv, content, StandardCharsets.UTF_8);

        Map<String, Object> report = DataFileInspector.inspectCsv(csv, "tick", xauSpec(), AlpharsixEngineConfig.defaults());
        assertEquals(4L, ((Number) report.get("validRows")).longValue());
        assertEquals(1L, ((Number) report.get("outOfOrderRows")).longValue());
        assertEquals(1L, ((Number) report.get("gapCount")).longValue());
        assertEquals("WARN", report.get("healthStatus"));
        assertTrue(((Number) report.get("spreadMaxPips")).doubleValue() >= 10.0);

        // F7 ChartNotesService
        ChartNotesService notesSvc = new ChartNotesService(tempDir);
        ChartNotesService.ChartNote created = notesSvc.addNote(
                "XAUUSD", "H1", 1_700_000_000_000L, 2652.5, "扫损反转", "EQH 假突破上影吸收");
        assertEquals(1, notesSvc.listNotes("XAUUSD", "H1").size());
        assertEquals("扫损反转", created.tag());
        assertTrue(notesSvc.deleteNote(created.id()));
        assertTrue(notesSvc.listNotes("XAUUSD", "H1").isEmpty());
    }
}
