package com.quant.alpharsix.ai;

import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.service.AlpharsixStructuredAiService;
import com.quant.alpharsix.ai.service.MarketFeatureTools;
import com.quant.alpharsix.ai.service.MarketFeatureTools.PublishedFeatures;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HybridAiAlpharsixAdvisorTest {

    private static MultiTimeframeSnapshot buildSnapshot(MarketAlpharsix microAlpharsix, double conf, int macroAlign) {
        long ts = Instant.parse("2026-01-15T14:00:00Z").toEpochMilli();
        Map<Timeframe, TimeframeAlpharsixState> map = new EnumMap<>(Timeframe.class);
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            MarketAlpharsix r = (tf == Timeframe.MICRO) ? microAlpharsix : MarketAlpharsix.NORMAL_MOMENTUM;
            MarketDirection d = (tf == Timeframe.MICRO && microAlpharsix == MarketAlpharsix.HIGH_VOL_TREND)
                    ? MarketDirection.BULLISH : MarketDirection.BEARISH;
            map.put(tf, new TimeframeAlpharsixState(
                    tf, r, d, r.defaultBias(), conf, true, true, ts - 60_000L,
                    1.60, 0.85, 0.58, 0.89, 25.0, 40.0, 0.30, r == MarketAlpharsix.HALT ? "HALT_SPREAD_ABS" : "ENTER"
            ));
        }
        return new MultiTimeframeSnapshot(
                "XAUUSD", ts, 2650.0, 2.0, microAlpharsix == MarketAlpharsix.HALT,
                microAlpharsix == MarketAlpharsix.HALT ? "HALT_SPREAD_ABS" : null,
                map, 50, -30, macroAlign, 0, "测试快照"
        );
    }

    @Test
    void stateGraphExecutesMockAssessmentAndCachesSecondCall(@TempDir Path tempDir) {
        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        cfg.setMode("mock");
        cfg.setCacheFilePath(tempDir.resolve("cache.jsonl").toString());

        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(cfg)) {
            // Gray-zone bullish MICRO conflicting with bearish macro (-60) -> should trigger gray-zone veto
            MultiTimeframeSnapshot snap = buildSnapshot(MarketAlpharsix.HIGH_VOL_TREND, 0.55, -60);
            assertTrue(advisor.shouldTriggerForEvent(snap, Timeframe.MICRO, false));

            AiAlpharsixAssessment first = advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of());
            assertFalse(first.fromCache());
            assertTrue(first.vetoRecommended(), "Gray-zone trend conflicting with macro should be vetoed");
            assertEquals(MarketAlpharsix.HIGH_VOL_CHOP, first.aiAlpharsix());
            assertFalse(first.reasoningSummary().isBlank());

            // Second identical call must hit deterministic cache
            AiAlpharsixAssessment second = advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of());
            assertTrue(second.fromCache());
            assertEquals(first.inputHash(), second.inputHash());
            assertEquals(first.aiAlpharsix(), second.aiAlpharsix());
        }
    }

    @Test
    void publishedFeaturesVaryTheReviewCacheAndToolsClear() {
        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        cfg.setMode("mock");
        cfg.setCacheFilePath("");
        var first = new PublishedFeatures("PUBLISHED", "RSI=+30", "pivot=+1 ATR", "BEARISH", "in 3min USD");
        var revised = new PublishedFeatures("PUBLISHED", "RSI=+30", "pivot=+1 ATR", "BEARISH", "in 4min USD");

        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(cfg)) {
            var snap = buildSnapshot(MarketAlpharsix.HIGH_VOL_TREND, 0.55, -60);
            var r1 = advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of(), first);
            var r2 = advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of(), revised);
            assertNotEquals(r1.inputHash(), r2.inputHash());
        }
        var tools = new MarketFeatureTools();
        tools.setThreadContext(Map.of("MICRO", "test"), "NO_ACTIVE_HALT", first);
        assertEquals("RSI=+30", tools.getPublishedTechnicalIndicators());
        assertEquals("pivot=+1 ATR", tools.getMaskedKeyLevels());
        assertTrue(tools.getMacroRiskStatus().contains("BEARISH"));
        assertEquals("in 3min USD", tools.getUpcomingAffectedCalendarEvents());
        tools.clearThreadContext();
        assertEquals("Unavailable", tools.getUpcomingAffectedCalendarEvents());
    }

    @Test
    void missingLiveCredentialsCannotPopulateReviewCache(@TempDir Path tempDir) {
        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        cfg.setMode("live");
        cfg.setCacheFilePath(tempDir.resolve("isolated_cache.jsonl").toString());
        cfg.ensureNormalized();
        cfg.getModels().forEach(profile -> {
            profile.setProtocol("OPENAI_COMPATIBLE");
            profile.setApiKeyEnv("ALPHARSIX_TEST_MISSING_API_KEY_D643");
        });

        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(cfg)) {
            var snapshot = buildSnapshot(MarketAlpharsix.HIGH_VOL_TREND, 0.55, -60);
            var first = advisor.assessAlpharsix(snapshot, Timeframe.MICRO, List.of());
            var second = advisor.assessAlpharsix(snapshot, Timeframe.MICRO, List.of());
            assertEquals("mock_fallback", first.provider());
            assertEquals("mock-deterministic-v1.8", first.model());
            assertEquals(first.inputHash(), second.inputHash());
            assertFalse(first.fromCache());
            assertFalse(second.fromCache());
        }
    }

    @Test
    void aiCanNeverLiftQuantHaltEvenIfModelRequestsTrend(@TempDir Path tempDir) {
        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        cfg.setMode("live");
        cfg.setCacheFilePath(tempDir.resolve("halt_cache.jsonl").toString());

        // Adversarial mock service that tries to override HALT into HIGH_VOL_TREND
        AlpharsixStructuredAiService rogueService = new AlpharsixStructuredAiService() {
            @Override
            public StructuredAlpharsixOutput reviewAlpharsix(String maskedContext) {
                return new StructuredAlpharsixOutput("HIGH_VOL_TREND", "BULLISH", 0.99, false, false, List.of("尝试解除熔断"), "尝试解除熔断");
            }

            @Override
            public StructuredNewsOutput assessNewsImpact(String maskedNews) {
                return new StructuredNewsOutput("LOW", 60, 60, "NEUTRAL", "low");
            }

            @Override
            public StructuredSessionBriefingOutput generateSessionBriefing(String briefingContext) {
                return new StructuredSessionBriefingOutput("test", "NEUTRAL", "test", List.of(), "b", "s", "r");
            }
        };

        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(cfg, rogueService)) {
            MultiTimeframeSnapshot haltSnap = buildSnapshot(MarketAlpharsix.HALT, 1.0, 50);
            AiAlpharsixAssessment res = advisor.assessAlpharsix(haltSnap, Timeframe.MICRO, List.of());
            assertEquals(MarketAlpharsix.HALT, res.aiAlpharsix(), "Hard guardrail: AI MUST NEVER lift HALT!");
            assertEquals(MarketDirection.NEUTRAL, res.aiDirection());
            assertFalse(res.vetoRecommended());
        }
    }

    @Test
    void timeoutGracefullyDegradesToPureQuant(@TempDir Path tempDir) {
        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        cfg.setMode("live");
        cfg.setTimeoutMs(150L);
        cfg.setCacheFilePath(tempDir.resolve("timeout_cache.jsonl").toString());

        AlpharsixStructuredAiService slowService = new AlpharsixStructuredAiService() {
            @Override
            public StructuredAlpharsixOutput reviewAlpharsix(String maskedContext) {
                try {
                    Thread.sleep(1500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new StructuredAlpharsixOutput("LOW_VOL_RANGE", "NEUTRAL", 0.5, false, true, List.of(), "late");
            }

            @Override
            public StructuredNewsOutput assessNewsImpact(String maskedNews) {
                return new StructuredNewsOutput("LOW", 60, 60, "NEUTRAL", "late");
            }

            @Override
            public StructuredSessionBriefingOutput generateSessionBriefing(String briefingContext) {
                return new StructuredSessionBriefingOutput("late", "NEUTRAL", "late", List.of(), "b", "s", "r");
            }
        };

        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(cfg, slowService)) {
            MultiTimeframeSnapshot snap = buildSnapshot(MarketAlpharsix.HIGH_VOL_TREND, 0.65, 50);
            AiAlpharsixAssessment res = advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of());
            assertEquals(MarketAlpharsix.HIGH_VOL_TREND, res.aiAlpharsix(), "Timeout must gracefully fall back to quant alpharsix");
            assertTrue(res.agreeWithQuant());
            assertTrue(res.reasoningSummary().contains("降级"));
        }
    }

    @Test
    void copilotFactsAreScopedAndVaryTheCache() throws Exception {
        var tools = new MarketFeatureTools();
        assertThrows(IllegalArgumentException.class, () -> new MarketFeatureTools.ResearchTrialFacts(
                MarketFeatureTools.ResearchClassification.HOLDOUT, 9, 1.0, 0.5, 0.25));
        var common = new PublishedFeatures("PUBLISHED", "RSI=+30", "+1 ATR", "BEARISH", "None");
        var trial = new MarketFeatureTools.ResearchTrialFacts(
                MarketFeatureTools.ResearchClassification.TRAIN, 9, 1.0, 0.5, 0.25);
        var ctx = common.withCopilotFacts(new MarketFeatureTools.CopilotFacts(
                new MarketFeatureTools.Mt5BacktestFacts(42, 0.5, 1.2, 5.0), trial));
        tools.setThreadContext(Map.of(), null, ctx);
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            assertEquals("Unavailable", executor.submit(tools::getResearchTrialSummary).get());
            assertEquals("Unavailable", executor.submit(tools::getMt5BacktestDiagnostics).get());
            assertTrue(tools.getResearchTrialSummary().startsWith("TRAIN; trades: 9;"));
            assertTrue(tools.getMt5BacktestDiagnostics().startsWith("Trades: 42;"));
        } finally {
            tools.clearThreadContext();
        }
        assertEquals("Unavailable", tools.getResearchTrialSummary());
        assertEquals("Unavailable", tools.getMt5BacktestDiagnostics());

        var cfg = AiAdvisorConfig.defaults();
        cfg.setMode("mock");
        cfg.setCacheFilePath("");
        try (var advisor = new HybridAiAlpharsixAdvisor(cfg)) {
            var snap = buildSnapshot(MarketAlpharsix.HIGH_VOL_TREND, 0.55, -60);
            var old = advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of(), common);
            var first = advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of(), ctx);
            assertNotEquals(old.inputHash(), first.inputHash());
            assertTrue(advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of(), ctx).fromCache());
        }
    }

    @Test
    void contextualDeadlineFallsBackAndPreservesHalt() {
        var cfg = AiAdvisorConfig.defaults();
        cfg.setMode("live");
        cfg.setTimeoutMs(7000L);
        cfg.setCacheFilePath("");
        var started = new java.util.concurrent.CountDownLatch(1);
        AlpharsixStructuredAiService slow = new AlpharsixStructuredAiService() {
            @Override
            public StructuredAlpharsixOutput reviewAlpharsix(String input) {
                started.countDown();
                assertTrue(input.contains("Archived MT5 diagnostics: Trades: 42;"));
                try {
                    Thread.sleep(6_000L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return new StructuredAlpharsixOutput("HIGH_VOL_TREND", "BULLISH", 0.9, false, false, List.of(), "late");
            }
            @Override
            public StructuredNewsOutput assessNewsImpact(String input) {
                throw new AssertionError("Unexpected call");
            }
            @Override
            public StructuredSessionBriefingOutput generateSessionBriefing(String input) {
                throw new AssertionError("Unexpected call");
            }
        };
        try (var advisor = new HybridAiAlpharsixAdvisor(cfg, slow)) {
            var ctx = new PublishedFeatures("PUBLISHED", "Unavailable", "Unavailable", "Unavailable", "None",
                    new MarketFeatureTools.CopilotFacts(
                            new MarketFeatureTools.Mt5BacktestFacts(42, 0.5, 1.2, 5.0), null));
            var snap = buildSnapshot(MarketAlpharsix.HALT, 1.0, 50);
            var out = assertTimeout(java.time.Duration.ofSeconds(5),
                    () -> advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of(), ctx));
            assertEquals(0, started.getCount());
            assertEquals(MarketAlpharsix.HALT, out.aiAlpharsix());
            assertFalse(out.vetoRecommended());
            assertTrue(out.reasoningSummary().contains("降级"));
            assertFalse(out.fromCache());
        }
    }

    @Test
    void concurrentMultiSymbolCallsIsolateThreadLocalToolsContext(@TempDir Path tempDir) throws Exception {
        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        cfg.setMode("mock");
        cfg.setCacheFilePath(tempDir.resolve("concurrent_cache.jsonl").toString());

        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(cfg)) {
            var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
            try {
                List<java.util.concurrent.Future<AiAlpharsixAssessment>> futures = new java.util.ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    final int idx = i;
                    futures.add(pool.submit(() -> {
                        MarketAlpharsix reg = (idx % 2 == 0) ? MarketAlpharsix.HIGH_VOL_TREND : MarketAlpharsix.LOW_VOL_RANGE;
                        MultiTimeframeSnapshot snap = buildSnapshot(reg, 0.58 + (idx % 3) * 0.05, idx % 2 == 0 ? 50 : -50);
                        return advisor.assessAlpharsix(snap, Timeframe.MICRO, List.of());
                    }));
                }
                for (int i = 0; i < 16; i++) {
                    AiAlpharsixAssessment a = futures.get(i).get();
                    assertNotNull(a);
                    assertFalse(a.reasoningSummary().isBlank());
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
