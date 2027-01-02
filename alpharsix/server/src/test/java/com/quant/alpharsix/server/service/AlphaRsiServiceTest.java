package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AlphaRsiServiceTest {

    @TempDir
    Path tempDir;

    private AlphaRsiService service;
    private AlphaRsiStore store;
    private AlpharsixServerProperties props;
    private AlpharsixPortalContext portalCtx;
    private RestClient client;

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> emptyJdbc = mock(ObjectProvider.class);
        when(emptyJdbc.getIfAvailable()).thenReturn(null);
        store = new AlphaRsiStore(emptyJdbc);

        props = new AlpharsixServerProperties();
        props.setEngineConfigPath(tempDir.resolve("alpharsix-engine-default.yaml").toString());
        props.setRsiAgentUrl(UriComponentsBuilder.newInstance()
                .scheme("http").host("127.0.0.1").port(19999).toUriString());

        portalCtx = mock(AlpharsixPortalContext.class);
        var httpClient = HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(1))
                .build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(2));
        client = RestClient.builder().requestFactory(requestFactory).build();
        service = new AlphaRsiService(store, props, portalCtx, client);
    }

    @Test
    void shouldRejectHoldoutSnapshotsPhysically() {
        String csv = "signal_uid,symbol,direction,open_time_utc_ms,net_profit_usd,r_multiple\n"
                + "s1,XAUUSD,BUY,1766000000000,50,0.5\n";
        AlphaRsiDtos.ImportSnapshotsRequest req = new AlphaRsiDtos.ImportSnapshotsRequest(
                "BACKTEST", "HOLDOUT", "blind_01", null, "CSV", csv);
        assertThrows(BizException.class, () -> service.importSnapshots(req));
    }

    @Test
    void shouldImportFixtureComputeHeatmapAndDegradeGracefullyWhenPythonOffline() {
        var imp = service.importSyntheticFixture();
        assertEquals(180, imp.inserted());
        assertEquals(0, imp.skippedDuplicates());

        var imp2 = service.importSyntheticFixture();
        assertEquals(0, imp2.inserted());
        assertEquals(180, imp2.skippedDuplicates());

        var summary = service.getSummary("XAUUSD", "ALL", null, "ALL", null, null);
        assertEquals(180, summary.sampleCount());
        assertTrue(summary.executedCount() > 100);
        assertNotNull(summary.liveVsBacktestSlippageDeltaPips());

        var hm = service.computeHeatmap(new AlphaRsiDtos.HeatmapRequest(
                "XAUUSD", "ALL", null, "EXECUTED", null, null,
                "session_bucket", "atr_pct_rank_60m", 5, "expectancy_r"));
        assertFalse(hm.cells().isEmpty());
        assertEquals(15, hm.lowSampleThreshold());

        var health = service.getHealth();
        assertFalse(health.aiHarnessOnline());
        assertEquals("OFFLINE", health.aiHarnessStatus());
        assertTrue(health.holdoutIsolated());

        var diag = service.runAiDiagnosis(new AlphaRsiDtos.AiDiagnoseRequest(
                "XAUUSD", "ALL", null, "EXECUTED", null, null,
                "session_bucket", "atr_pct_rank_60m", "auto", null), "admin");
        assertEquals(64, diag.inputStatsSha256().length());
        assertEquals("java-deterministic-fallback", diag.provider());
        assertFalse(service.listDiagnoses("XAUUSD", 10).isEmpty());

        var exitDiag = service.computeExitDiagnostics(new AlphaRsiDtos.ExitDiagnosticsRequest(
                "XAUUSD", "ALL", null, null, null));
        assertEquals(180, exitDiag.sampleCount());
        assertTrue(exitDiag.mfeMae().allMfeAtr().count() > 100);
        assertFalse(exitDiag.scatterPoints().isEmpty());
        assertTrue(exitDiag.filterValueAdd().filteredCount() > 0);
        assertTrue(exitDiag.filterValueAdd().shadowPopulatedCount() > 0);
        assertFalse(exitDiag.eventWindows().isEmpty());

        var eventHm = service.computeHeatmap(new AlphaRsiDtos.HeatmapRequest(
                "XAUUSD", "ALL", null, "EXECUTED", null, null,
                "mins_to_high_impact_event", "atr_pct_rank_60m", 4, "expectancy_r"));
        assertFalse(eventHm.cells().isEmpty());

        String filteredCsv = "signal_uid,symbol,direction,signal_action,open_time_utc_ms,atr_m1_pips\n"
                + "flt_shadow_1,XAUUSD,BUY,FILTERED_BY_SLOT,1767000000000,10.0\n";
        service.importSnapshots(new AlphaRsiDtos.ImportSnapshotsRequest(
                "BACKTEST", "TRAIN", "shadow_src", null, "CSV", filteredCsv));
        var bf = service.backfillShadowOutcomes(new AlphaRsiDtos.BackfillShadowRequest(
                "XAUUSD", 1.5, 1.0, 600, 0.1,
                List.of(
                        new AlphaRsiDtos.ShadowBar(1767000000000L, 2650.0, 2650.4, 2648.8, 2649.0),
                        new AlphaRsiDtos.ShadowBar(1767000060000L, 2649.0, 2649.2, 2648.5, 2648.7)
                )));
        assertEquals(1, bf.candidatesFound());
        assertEquals(1, bf.updated());

        List<Double> mcReturns = List.of(0.8, -0.5, 1.1, -0.7, 0.6, -0.4, 0.9, -0.6, 0.7, -0.5);
        var mc1 = service.runMonteCarlo(new AlphaRsiDtos.MonteCarloRequest(
                mcReturns, 500, 3, 0.05, 3.0, 1.0, 12.0, 4, 77));
        var mc2 = service.runMonteCarlo(new AlphaRsiDtos.MonteCarloRequest(
                mcReturns, 500, 3, 0.05, 3.0, 1.0, 12.0, 4, 77));
        assertEquals(mc1, mc2);
        assertTrue(mc1.dd50Pct() <= mc1.dd95Pct() && mc1.dd95Pct() <= mc1.dd99Pct());
        assertTrue(mc1.recommendedRiskPerTradePct() > 0.0);

        var slot = service.registerHoldoutSlot(new AlphaRsiDtos.CreateHoldoutSlotRequest(
                "XAUUSD", 1760000000000L, 1765000000000L, "a".repeat(64)));
        assertEquals("AVAILABLE", slot.status());
        var consumed = service.consumeHoldoutSlot(slot.holdoutSlotId(), "promo_01");
        assertEquals("CONSUMED", consumed.status());
        assertThrows(BizException.class, () -> service.consumeHoldoutSlot(slot.holdoutSlotId(), "promo_02"));

        var drift = service.evaluateAndSaveDrift(new AlphaRsiDtos.EvaluateDriftRequest(
                "promo_01", "demo_acc_1", "DEMO", 0.30,
                List.of(-0.5, -0.4, -0.6, -0.5, -0.4, -0.6, -0.5, -0.4, -0.6, -0.5, -0.4, -0.6),
                List.of(0.1, 0.2, 0.25, 0.3, 0.35),
                List.of(0.75, 0.80, 0.85, 0.90, 0.95),
                0.4, 0.95));
        assertEquals("RETIRE_SUGGESTED", drift.driftState());
        assertFalse(service.listDriftSnapshots("promo_01", 10).isEmpty());

        var reconcile = service.reconcileLiveVsBacktest(new AlphaRsiDtos.ReconcileRequest(
                "XAUUSD", null, null, null, null, null, 5));
        assertTrue(reconcile.liveCount() > 0);
        assertTrue(reconcile.backtestCount() > 0);
        assertTrue(reconcile.matchedCount() > 0);
        assertTrue(reconcile.signalAlignmentRate() > 0.0);
        assertNotNull(reconcile.avgSlippageDeltaPips());
    }

    @Test
    void shouldSaveEaProfileAndPersistHardenedHarnessConfig() {
        String validCoreSha = "1".repeat(64);
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "MyGoldBreakoutEA", "XAUUSD", 202601L, "Core/MyGoldBreakoutEA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.1, "max", 0.5, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.35", "ACTIVE", validCoreSha));
        assertEquals(validCoreSha, profile.coreManifestSha256());
        assertEquals(1, service.listProfiles().size());

        // Missing coreManifestSha256 without local EA root must be rejected (no fake path-string SHA)
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "NoHashEA", "XAUUSD", 1L, "Core/EA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of(), "")));
        // Absolute path in baseMq5Path must be rejected
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "AbsPathEA", "XAUUSD", 1L, "D:/MT5/Experts/EA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of(), "", "ACTIVE", validCoreSha)));

        // Core/ files must never be allowed in evolvableSlots; path traversal & invalid bounds must be rejected
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "BadSlotEA", "XAUUSD", 1L, "Core/EA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Core/AlphaRsiMain.mq5"),
                Map.of(), "", "ACTIVE", validCoreSha)));
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "BadPathEA", "XAUUSD", 1L, "../escape.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of(), "", "ACTIVE", validCoreSha)));
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "BadBoundEA", "XAUUSD", 1L, "Core/EA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpX", Map.of("min", 10, "max", 5)), "", "ACTIVE", validCoreSha)));

        // Attempt to weaken gates below hard floors -> clamped to safety floors and persisted to YAML
        var clamped = service.updateHarnessConfig(new AlphaRsiDtos.HarnessConfig(
                10, 0.10, 0.05, 0.90, 0.10, 99, 500, 1, 500, "unknown_provider", "",
                0.001, 0, 0.99, 60, 1));
        assertEquals(50, clamped.minOosTrades());
        assertEquals(0.50, clamped.minWfaProfitableFoldRatio(), 1e-6);
        assertEquals(0.40, clamped.minOosIsExpectancyRatio(), 1e-6);
        assertEquals(1.10, clamped.minStressPf(), 1e-6);
        assertEquals(0.60, clamped.minPlateauRetention(), 1e-6);
        assertEquals(5, clamped.maxMutatedParams());
        assertEquals(100, clamped.maxGenerations());
        assertEquals(2, clamped.earlyStopPatience());
        assertEquals(10_000, clamped.maxTotalTokens());
        assertEquals("auto", clamped.defaultProvider());
        assertEquals(0.01, clamped.trimTopFraction(), 1e-6);
        assertEquals(2, clamped.trimMinCount());
        assertEquals(0.80, clamped.maxCorrelationExisting(), 1e-6);
        assertEquals(1800, clamped.minEmbargoSec());
        assertEquals(10, clamped.maxWallTimeMin());

        var updated = service.updateHarnessConfig(new AlphaRsiDtos.HarnessConfig(
                120, 0.65, 0.55, 1.20, 0.75, 2, 25, 6, 300_000, "deepseek", "deepseek-chat",
                0.03, 4, 0.65, 7200, 180));
        assertEquals(120, updated.minOosTrades());
        assertEquals("deepseek", service.getHarnessConfig().defaultProvider());
        assertTrue(Files.isRegularFile(tempDir.resolve("alpha-rsi-harness.yaml")));

        // Fresh service instance reloads persisted config from YAML
        AlphaRsiService reloaded = new AlphaRsiService(store, props, portalCtx, client);
        assertEquals(120, reloaded.getHarnessConfig().minOosTrades());
        assertEquals(7200, reloaded.getHarnessConfig().minEmbargoSec());
        assertEquals("deepseek", reloaded.getHarnessConfig().defaultProvider());
    }

    @Test
    void shouldParseQuotedExtraFeaturesJsonInCsv() {
        String csv = "signal_uid,symbol,direction,open_time_utc_ms,net_profit_usd,r_multiple,extra_features_json\n"
                + "s_json_1,XAUUSD,BUY,1766000000000,120.5,1.2,\"{\"\"spread_regime\"\":\"\"TIGHT\"\",\"\"bars\"\":14}\"\n";
        var res = service.importSnapshots(new AlphaRsiDtos.ImportSnapshotsRequest(
                "BACKTEST", "TRAIN", "csv_extra_test", null, "CSV", csv));
        assertEquals(1, res.inserted());
        assertTrue(res.warnings().isEmpty());
        var summary = service.getSummary("XAUUSD", "BACKTEST", null, "EXECUTED", null, null);
        assertEquals(1, summary.executedCount());
        assertEquals(120.5, summary.netProfitUsd(), 1e-6);
    }

    @Test
    void shouldRecordOfflineTrialsWithoutCreatingUnverifiedCandidates() {
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "XauBreakoutEA", "XAUUSD", 1001L, "Core/XauBreakoutEA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.10, "max", 0.50, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.30\n", "ACTIVE", "2".repeat(64)));

        long t0 = 1750000000000L;
        long day = 86_400_000L;
        // HOLDOUT datasetRole must be physically blocked
        assertThrows(BizException.class, () -> service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "BadCampaign", profile.profileId(), null, "XAUUSD", "L1_SET", "HOLDOUT",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of()), "admin"));

        // Violating embargo gap (validStart < trainEnd + embargoSec) must be rejected
        assertThrows(BizException.class, () -> service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "NoEmbargoCampaign", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 10 * day, t0 + 20 * day, 4, 5, Map.of(), 3600), "admin"));

        var camp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "XAUUSD L1 Sprint", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600), "admin");
        assertEquals("CREATED", camp.status());
        assertEquals(3600, camp.embargoSec());
        assertEquals(0, service.getHealth().runningCampaigns());

        // Weakening global config AFTER campaign creation must NOT weaken the campaign's frozen minOosTrades=100
        service.updateHarnessConfig(new AlphaRsiDtos.HarnessConfig(
                50, 0.50, 0.40, 1.10, 0.60, 3, 20, 5, 200_000, "auto", "",
                0.02, 3, 0.70, 3600, 120));

        // Step 1: rejected by campaign's frozen min_oos_trades=100 (even though global was lowered to 50)
        var rejectedTrial = service.stepCampaign(camp.campaignId(), new AlphaRsiDtos.StepCampaignRequest(
                null, null, "job_1", 70, 0.35, 0.25, 0.75, 0.15, 1.30, 1.0, 0.85, false,
                1.8, 1.45, 0.9, null, null, false, Map.of("note", "low sample vs frozen gate")), "admin");
        assertEquals("REJECTED_GATES", rejectedTrial.finalVerdict());
        assertEquals("GATE_MIN_TRADES", rejectedTrial.rejectCode());
        assertTrue(service.listCandidates().isEmpty());
        // Offline /step dry-run must NOT pollute profile cumulative_trials_n
        assertEquals(0, store.countProfileCumulativeTrials(profile.profileId()));

        // Step 2: metrics pass in isolation but are not verified Tester evidence
        var passedTrial = service.stepCampaign(camp.campaignId(), new AlphaRsiDtos.StepCampaignRequest(
                rejectedTrial.trialId(), null, "job_2", 140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                2.0, 1.55, 0.9, null, null, false, Map.of("note", "robust plateau")), "admin");
        assertEquals("REJECTED_GATES", passedTrial.finalVerdict());
        assertEquals("UNVERIFIED_TESTER_EVIDENCE", passedTrial.rejectCode());
        assertEquals(Boolean.TRUE, passedTrial.gatesVerdict().get("metrics_passed"));
        assertNull(passedTrial.compilePassed());
        assertTrue(passedTrial.fitnessScore() > 0.0);
        assertEquals(2, service.listTrials(camp.campaignId()).size());
        assertEquals(2, service.listMemories(camp.campaignId(), 10).size());

        assertTrue(service.listCandidates().isEmpty());
        assertEquals(0, service.getHealth().pendingApprovals());
    }

    @Test
    void shouldEnforceSixStagePromotionFlowAndPreserveEvidenceOnRetirement() {
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                "fixture", "trial", "profile", "XAUUSD", "DEMO_OBSERVE", "prereg", true,
                Map.of("pf", 1.38), "demo", 1L, 20, null, null, null, null, 1L, 1L));

        // Skipping stages or signing off with < 30 demo trades / missing reviewerNote must be rejected
        for (String target : List.of("OOS_REQUESTED", "OOS_PASS", "DEMO_OBSERVE")) {
            assertThrows(BizException.class, () -> service.transitionCandidate("fixture",
                    new AlphaRsiDtos.TransitionCandidateRequest(target, "new", true, Map.of("pf", 100),
                            "other-demo", 100, "a".repeat(64), "unverified"), "admin"));
        }
        assertThrows(BizException.class, () -> service.transitionCandidate("fixture",
                new AlphaRsiDtos.TransitionCandidateRequest("APPROVED_EXPORT", null, null, null,
                        null, 20, null, "too few demo trades"), "admin"));
        assertThrows(BizException.class, () -> service.transitionCandidate("fixture",
                new AlphaRsiDtos.TransitionCandidateRequest("APPROVED_EXPORT", null, null, null,
                        null, 35, null, ""), "admin"));
        assertEquals("DEMO_OBSERVE", store.getPromotion("fixture").stage());

        var retired = service.transitionCandidate("fixture", new AlphaRsiDtos.TransitionCandidateRequest(
                "RETIRED", "new", false, Map.of(), "other-demo", 0, "a".repeat(64), "retired"), "admin");
        assertEquals("RETIRED", retired.stage());
        assertEquals("prereg", retired.holdoutPreregId());
        assertEquals("demo", retired.demoAccountId());
        assertNull(retired.exportBundleSha256());
    }

    @Test
    void shouldHandleReceiptLoopCoreIntegrityEarlyStopAndExportManifest() throws Exception {
        // Real local Core/ directory configured via rsiEaRootDir so saveProfile computes content SHA-256 matching alpha_rsi_harness.py
        Path eaRoot = tempDir.resolve("AlphaRsi");
        Path coreDir = eaRoot.resolve("Core");
        Files.createDirectories(coreDir);
        Files.writeString(coreDir.resolve("FeatureExtractor.mqh"), "// core v1\n");
        props.setRsiEaRootDir(eaRoot.toString());

        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "LocalCoreEA", "XAUUSD", 202609L, "Core/AlphaRsiMain.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.10, "max", 0.50, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.30\n"));

        long t0 = 1750000000000L;
        long day = 86_400_000L;
        var camp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Receipt Loop Test", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 10,
                Map.of("earlyStopPatience", 2), 3600), "admin");

        // Start & stop preserve embargoSec and valid V7 status
        var stoppedCtrl = service.stopCampaign(camp.campaignId(), "admin");
        assertEquals("STOPPED", stoppedCtrl.status());
        assertEquals(3600, service.listCampaigns().get(0).embargoSec());

        var startedCtrl = service.startCampaign(camp.campaignId(), "admin");
        assertEquals("RUNNING", startedCtrl.status());
        assertEquals(3600, service.listCampaigns().get(0).embargoSec());

        // Mismatched Core/ SHA-256 must be rejected
        assertThrows(BizException.class, () -> service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_bad_core", null, null, "b".repeat(64), "c".repeat(64), "d".repeat(64),
                        true, "", 4, 140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, List.of(0.5, -0.2, 0.8), 0.2, false, null),
                "mt5-tester-agent"));

        // First valid receipt with initial bestFitnessScore == null must NOT NPE and must persist trade_returns_pct & SUCCESS_PATTERN
        List<Double> returns = List.of(0.8, -0.4, 0.9, -0.3, 0.7, -0.2, 0.6, -0.3, 0.5, 0.4);
        var r1 = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_ok_1", null, null, "b".repeat(64), profile.coreManifestSha256(), "d".repeat(64),
                        true, "", 4, 140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, returns, 0.2, false, Map.of("note", "gen1")),
                "mt5-tester-agent");
        assertEquals("PASSED", r1.trial().finalVerdict());
        assertEquals(Boolean.TRUE, r1.trial().compilePassed());
        assertEquals(returns, r1.trial().oosMetrics().get("trade_returns_pct"));
        assertEquals("SUCCESS_PATTERN", service.listMemories(camp.campaignId(), 5).get(0).lessonType());
        assertEquals(1, store.countProfileCumulativeTrials(profile.profileId()));

        // Duplicate receipt with identical jobId must be idempotent (no duplicate trial or N increment)
        var r1Dup = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_ok_1", null, null, "b".repeat(64), profile.coreManifestSha256(), "d".repeat(64),
                        true, "", 4, 140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, returns, 0.2, false, Map.of("note", "gen1-retry")),
                "mt5-tester-agent");
        assertEquals(r1.trial().trialId(), r1Dup.trial().trialId());
        assertFalse(r1Dup.autoAdvancedNextGen());
        assertEquals(1, store.countProfileCumulativeTrials(profile.profileId()));

        // Two consecutive non-improving receipts must trigger EARLY_STOPPED (patience = 2)
        service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_fail_2", null, r1.trial().trialId(), "e".repeat(64), profile.coreManifestSha256(), "f".repeat(64),
                        false, "undeclared identifier", 4, 0, 0, 0, 0, 0, 0, 0, 0, false,
                        0, 0, 1.0, null, null, false, null),
                "mt5-tester-agent");
        var r3 = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_fail_3", null, r1.trial().trialId(), "1".repeat(64), profile.coreManifestSha256(), "2".repeat(64),
                        true, "", 4, 30, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, null, null, false, null),
                "mt5-tester-agent");
        assertEquals("EARLY_STOPPED", r3.campaignStatus());
        assertFalse(r3.autoAdvancedNextGen());

        // Java fallback 7-rule MQL5 auditor must reject shift=0 and absolute price hardcoding
        var auditCamp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Audit Check", profile.profileId(), null, "XAUUSD", "L2_DSL", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600), "admin");
        var badShiftTrial = service.stepCampaign(auditCamp.campaignId(), new AlphaRsiDtos.StepCampaignRequest(
                null, "bool AlphaAllowEntry() { return iClose(_Symbol, PERIOD_M1, 0) > 2600; }", "j_aud",
                140, 0.4, 0.3, 0.75, 0.2, 1.35, 1.2, 0.95, false, 2.0, 1.55, 0.9, null, null, false, null), "admin");
        assertEquals("REJECTED_GUARDRAIL", badShiftTrial.finalVerdict());
        @SuppressWarnings("unchecked")
        List<String> viols = (List<String>) badShiftTrial.guardrailReport().get("violations");
        assertTrue(viols.contains("NO_UNCLOSED_BAR_SHIFT_ZERO"));
        assertTrue(viols.contains("NO_ABSOLUTE_PRICE_HARDCODE"));

        // Legacy/tampered records without matching frozen manifest JSON remain blocked
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                "promo_approved", r1.trial().trialId(), profile.profileId(), "XAUUSD", "APPROVED_EXPORT",
                "prereg_01", true, Map.of("pf", 1.4), "demo_1", 1L, 50, null, "approved", "admin", 2L, 1L, 2L));
        assertThrows(BizException.class, () -> service.buildExportBundleManifest("promo_approved", "admin"));

        // Tampered exportManifestJson must trigger hash mismatch conflict
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                "promo_tampered", r1.trial().trialId(), profile.profileId(), "XAUUSD", "APPROVED_EXPORT",
                "prereg_02", true, Map.of("pf", 1.45), "demo_1", 1L, 60, "f".repeat(64), "signed", "admin", 3L, 1L, 3L,
                null, "{\"tampered\":true}"));
        assertThrows(BizException.class, () -> service.buildExportBundleManifest("promo_tampered", "admin"));
    }

    @Test
    void shouldCompleteEndToEndSixStagePromotionHoldoutAndTamperEvidentManifest() throws Exception {
        // 1. Role-aware health & extended HarnessConfig round-trip
        assertEquals("VIEWER", service.getHealth("VIEWER").currentRole());
        assertEquals("ADMIN", service.getHealth("ADMIN").currentRole());

        var updatedCfg = service.updateHarnessConfig(new AlphaRsiDtos.HarnessConfig(
                100, 0.60, 0.50, 1.15, 0.70, 3, 20, 5, 200_000, "auto", "gpt-4.1",
                0.02, 3, 0.70, 3600, 120, 2.0, 0.15,
                Map.of("analyst", "gpt-4.1-mini", "critic", "claude-3.7-sonnet")));
        assertEquals(2.0, updatedCfg.slippageStressMultiplier());
        assertEquals(0.15, updatedCfg.plateauPerturbRatio());
        assertEquals("gpt-4.1-mini", updatedCfg.roleModels().get("analyst"));
        assertEquals("claude-3.7-sonnet", service.getHarnessConfig().roleModels().get("critic"));

        // 2. Profile + Campaign with V8 datasetVersionSha256 & regimeFilter
        Path eaRoot = tempDir.resolve("AlphaRsiP2");
        Path coreDir = eaRoot.resolve("Core");
        Files.createDirectories(coreDir);
        Files.writeString(coreDir.resolve("FeatureExtractor.mqh"), "// core p2\n");
        props.setRsiEaRootDir(eaRoot.toString());

        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "P2PromoEA", "XAUUSD", 202611L, "Core/AlphaRsiMain.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.10, "max", 0.50, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.30\n"));

        long t0 = 1750000000000L;
        long day = 86_400_000L;
        String datasetSha = "9".repeat(64);
        var camp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "P2 End-to-End Promotion", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                datasetSha, "HIGH_VOL_TREND"), "admin");
        assertEquals("CREATED", camp.status());
        assertEquals(datasetSha, camp.datasetVersionSha256());
        assertEquals("HIGH_VOL_TREND", camp.regimeFilter());
        assertEquals(2.0, ((Number) camp.harnessPolicy().get("slippage_stress_multiplier")).doubleValue());
        assertEquals(0.15, ((Number) camp.harnessPolicy().get("plateau_perturb_ratio")).doubleValue());

        // Import from MT5 archive must enforce HOLDOUT isolation
        assertThrows(BizException.class, () -> service.importFromMt5Archive(
                new AlphaRsiDtos.ImportFromMt5ArchiveRequest("arch_01", "HOLDOUT", 0L, null)));

        // 3. Real Tester receipt passes 4 gates -> automatically creates BACKTEST_PASS candidate
        var r1 = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_p2_1", null, null, "a".repeat(64), profile.coreManifestSha256(), "b".repeat(64),
                        true, "", 4, 150, 0.42, 0.31, 0.75, 0.22, 1.38, 1.25, 0.96, false,
                        2.1, 1.58, 0.9, List.of(0.8, -0.4, 0.9, -0.3, 0.7, -0.2, 0.6, -0.3, 0.5, 0.4),
                        0.2, false, Map.of("note", "fixture")),
                "mt5-tester-agent");
        assertEquals("PASSED", r1.trial().finalVerdict());
        assertEquals(1, service.listCandidates().size());
        var promo = service.listCandidates().get(0);
        assertEquals("BACKTEST_PASS", promo.stage());
        assertEquals(r1.trial().trialId(), promo.trialId());

        // 4. Register single-use HOLDOUT slot -> BACKTEST_PASS -> OOS_REQUESTED (consumes slot atomically)
        var slot = service.registerHoldoutSlot(new AlphaRsiDtos.CreateHoldoutSlotRequest(
                "XAUUSD", t0 + 25 * day, t0 + 40 * day, "c".repeat(64)));
        var oosReq = service.transitionCandidate(promo.promotionId(), new AlphaRsiDtos.TransitionCandidateRequest(
                "OOS_REQUESTED", null, null, null, null, null, null, "request blind test",
                slot.holdoutSlotId(), null, null), "admin");
        assertEquals("OOS_REQUESTED", oosReq.stage());
        assertEquals("CONSUMED", store.getHoldoutSlot(slot.holdoutSlotId()).status());
        // Second consumption of same HOLDOUT slot must fail with 409 CONFLICT
        assertThrows(BizException.class, () -> service.consumeHoldoutSlot(slot.holdoutSlotId(), promo.promotionId()));

        // 5. OOS_REQUESTED -> OOS_PASS (requires 64-char report SHA-256 & summary)
        var oosPass = service.transitionCandidate(promo.promotionId(), new AlphaRsiDtos.TransitionCandidateRequest(
                "OOS_PASS", null, true, Map.of("pf", 1.42, "trades", 112), null, null, null, "blind test passed",
                null, "d".repeat(64), null), "admin");
        assertEquals("OOS_PASS", oosPass.stage());
        assertEquals(Boolean.TRUE, oosPass.holdoutPass());

        // 6. OOS_PASS -> DEMO_OBSERVE -> APPROVED_EXPORT (ADMIN sign-off with frozen manifest hash)
        var demoObs = service.transitionCandidate(promo.promotionId(), new AlphaRsiDtos.TransitionCandidateRequest(
                "DEMO_OBSERVE", null, null, null, "MT5_DEMO_9901", 35, null, "start demo",
                null, null, t0 + 41 * day), "admin");
        assertEquals("DEMO_OBSERVE", demoObs.stage());

        // VIEWER cannot sign off APPROVED_EXPORT
        assertThrows(BizException.class, () -> service.transitionCandidate(promo.promotionId(),
                new AlphaRsiDtos.TransitionCandidateRequest("APPROVED_EXPORT", null, null, null,
                        null, 35, null, "viewer attempt"), "viewer"));

        var approved = service.transitionCandidate(promo.promotionId(), new AlphaRsiDtos.TransitionCandidateRequest(
                "APPROVED_EXPORT", null, null, null, null, 35, null, "Admin verified demo & holdout"), "admin");
        assertEquals("APPROVED_EXPORT", approved.stage());
        assertNotNull(approved.exportBundleSha256());
        assertNotNull(approved.exportManifestJson());

        // Export manifest returns exact frozen JSON and matches stored exportBundleSha256 byte-for-byte
        var m1 = service.buildExportBundleManifest(promo.promotionId(), "admin");
        var m2 = service.buildExportBundleManifest(promo.promotionId(), "admin");
        assertEquals(approved.exportBundleSha256(), m1.exportBundleSha256());
        assertEquals(m1.exportBundleSha256(), m2.exportBundleSha256());
        assertEquals(m1.manifestJson(), m2.manifestJson());
        assertFalse(m1.autoLiveDeployAllowed());
    }

    @Test
    void shouldEnforceStrictPipSizeShadowHeatmapAndMixedModeBreakdown() {
        // 1. Unregistered symbol without explicit pipSize must fail fast instead of defaulting to gold 0.1
        String unknownSymCsv = "signal_uid,symbol,direction,signal_action,open_time_utc_ms,atr_m1_pips\n"
                + "flt_eur_1,EURUSD,BUY,FILTERED_BY_SLOT,1767000000000,10.0\n";
        service.importSnapshots(new AlphaRsiDtos.ImportSnapshotsRequest(
                "BACKTEST", "TRAIN", "eur_shadow", null, "CSV", unknownSymCsv));
        assertThrows(BizException.class, () -> service.backfillShadowOutcomes(new AlphaRsiDtos.BackfillShadowRequest(
                "EURUSD", 1.5, 1.0, 600, null,
                List.of(new AlphaRsiDtos.ShadowBar(1767000000000L, 1.1000, 1.1020, 1.0990, 1.1010)))));

        // 2. FILTERED_BY_SLOT-only heatmap must aggregate shadow_r_multiple and mark valueSource=SHADOW
        String shadowCsv = "signal_uid,symbol,direction,signal_action,open_time_utc_ms,session_bucket,atr_pct_rank_60m,shadow_r_multiple\n"
                + "sh1,XAUUSD,BUY,FILTERED_BY_SLOT,1767001000000,NY_OVERLAP,0.3,-0.8\n"
                + "sh2,XAUUSD,SELL,FILTERED_BY_SLOT,1767002000000,NY_OVERLAP,0.4,-0.6\n";
        service.importSnapshots(new AlphaRsiDtos.ImportSnapshotsRequest(
                "BACKTEST", "TRAIN", "shadow_hm", null, "CSV", shadowCsv));
        var shadowHm = service.computeHeatmap(new AlphaRsiDtos.HeatmapRequest(
                "XAUUSD", "BACKTEST", null, "FILTERED_BY_SLOT", null, null,
                "session_bucket", "atr_pct_rank_60m", 3, "expectancy_r"));
        assertEquals("SHADOW", shadowHm.valueSource());
        assertFalse(shadowHm.cells().isEmpty());
        assertTrue(shadowHm.cells().stream().anyMatch(c -> c.count() > 0 && c.expectancyR() < 0));

        // 3. Mixed LIVE + BACKTEST summary must include breakdownByRunMode
        service.importSyntheticFixture();
        var summary = service.getSummary("XAUUSD", "ALL", null, "ALL", null, null);
        assertNotNull(summary.breakdownByRunMode());
        assertTrue(summary.breakdownByRunMode().containsKey("LIVE"));
        assertTrue(summary.breakdownByRunMode().containsKey("BACKTEST"));
    }

    @Test
    void shouldRecoverStaleRunningCampaignOnStartupAndMarkDegradedMql5Audit() {
        var sidecarClient = new AlphaRsiSidecarClient(props, client);
        var guard = new AlphaRsiPolicyGuard(store, props, portalCtx, sidecarClient);
        var orchestrator = new AlphaRsiCampaignOrchestrator(
                store, portalCtx, sidecarClient, (com.quant.alpharsix.server.framework.web.SseEventGateway) null, guard);

        long now = System.currentTimeMillis();
        store.upsertCampaign(new AlphaRsiDtos.CampaignRecord(
                "camp_stale_1", "Stale Running Campaign", "ea_p1", null, "XAUUSD",
                "L1_SET", "TRAIN_VALID", now - 20_000_000L, now - 10_000_000L,
                now - 5_000_000L, now - 1_000_000L, 3600, 4, Map.of(), Map.of(),
                10, 1, 1, 100L, null, null, "RUNNING", "waiting job",
                "admin", now - 60_000L, now - 60_000L, null, null, "mt5rsi_gone_1"
        ));

        orchestrator.reconcileStaleRunningCampaigns();
        var recovered = store.getCampaign("camp_stale_1");
        assertNotNull(recovered);
        assertEquals("STOPPED", recovered.status());
        assertNull(recovered.activeMt5JobId());

        var degradedReport = guard.runMql5Audit("bool AlphaAllowEntry() { return true; }");
        assertEquals(Boolean.TRUE, degradedReport.get("passed"));
        assertEquals(Boolean.TRUE, degradedReport.get("degraded_audit"));
        assertEquals("java-regex-fallback", degradedReport.get("audit_engine"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldInheritBestGenePassOptunaParamsReflectAndUseChampionInHoldout() throws Exception {
        var mockSidecar = org.mockito.Mockito.mock(AlphaRsiSidecarClient.class);
        var mockMt5 = org.mockito.Mockito.mock(com.quant.alpharsix.backtest.admin.Mt5BacktestService.class);
        org.mockito.Mockito.when(portalCtx.getMt5BacktestService()).thenReturn(mockMt5);

        java.util.List<Map<String, Object>> capturedDualLoopPayloads = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.CountDownLatch gen1Queued = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch gen2Queued = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger jobCounter = new java.util.concurrent.atomic.AtomicInteger(0);

        String gen1Set = "InpMaxSpreadAtrRatio=0.25\n";
        String gen2Set = "InpMaxSpreadAtrRatio=0.22\n";

        org.mockito.Mockito.when(mockSidecar.runDualLoopStrict(org.mockito.ArgumentMatchers.anyMap())).thenAnswer(inv -> {
            Map<String, Object> req = new java.util.LinkedHashMap<>(inv.getArgument(0));
            capturedDualLoopPayloads.add(req);
            int callNo = capturedDualLoopPayloads.size();
            Map<String, Object> resp = new java.util.LinkedHashMap<>();
            resp.put("proposed_mutation_type", "L1_SET");
            resp.put("proposed_artifact_content", callNo == 1 ? gen1Set : gen2Set);
            resp.put("proposed_diff_text", callNo == 1 ? "-InpMaxSpreadAtrRatio=0.35\n+InpMaxSpreadAtrRatio=0.25" : "-InpMaxSpreadAtrRatio=0.25\n+InpMaxSpreadAtrRatio=0.22");
            resp.put("artifact_sha256", AlphaRsiPolicyGuard.sha256Hex(callNo == 1 ? gen1Set : gen2Set));
            resp.put("mutated_param_keys", List.of("InpMaxSpreadAtrRatio"));
            resp.put("mutated_params", Map.of("InpMaxSpreadAtrRatio", callNo == 1 ? 0.25 : 0.22));
            resp.put("hypothesis", Map.of("title", "Tighten spread gen " + callNo, "proposed_change", "Tighten InpMaxSpreadAtrRatio"));
            resp.put("llm_trace_sha256", "9".repeat(64));
            resp.put("token_usage", 120);
            return resp;
        });
        org.mockito.Mockito.when(mockSidecar.evaluateGates(org.mockito.ArgumentMatchers.anyMap()))
                .thenReturn(java.util.Optional.empty());
        org.mockito.Mockito.when(mockSidecar.reflectTrial(org.mockito.ArgumentMatchers.anyMap()))
                .thenReturn(java.util.Optional.of(Map.of(
                        "lesson_type", "SUCCESS_PATTERN",
                        "summary_text", "Reflected Gen 1 spread gain",
                        "actionable_rule", "Keep InpMaxSpreadAtrRatio around 0.25 plateau"
                )));
        org.mockito.Mockito.when(mockMt5.enqueueAlphaRsiJob(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            int n = jobCounter.incrementAndGet();
            var j = new com.quant.alpharsix.backtest.admin.Mt5BacktestService.BacktestJob();
            j.jobId = "mt5rsi_gene_" + n;
            j.status = "QUEUED";
            if (n == 1) gen1Queued.countDown();
            if (n == 2) gen2Queued.countDown();
            return j;
        });

        var guard = new AlphaRsiPolicyGuard(store, props, portalCtx, mockSidecar);
        var orch = new AlphaRsiCampaignOrchestrator(store, portalCtx, mockSidecar,
                (com.quant.alpharsix.server.framework.web.SseEventGateway) null, guard);
        var promoSvc = new AlphaRsiPromotionService(store, portalCtx, mockSidecar);

        var profile = guard.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_gene_test", "GeneEA", "XAUUSD", 777L, "AlphaRsi/Core/AlphaRsiMain.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.15, "max", 0.45, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.35\n", "ACTIVE", "e".repeat(64)));

        long t0 = 1_750_000_000_000L;
        long day = 86_400_000L;
        var camp = orch.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Gene Inheritance Test", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600, null, null, false), "admin");

        orch.startCampaign(camp.campaignId(), "admin");
        assertTrue(gen1Queued.await(5, java.util.concurrent.TimeUnit.SECONDS), "Gen 1 job should be queued");
        long waitDeadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < waitDeadline) {
            var cur = store.getCampaign(camp.campaignId());
            if (cur != null && "mt5rsi_gene_1".equals(cur.activeMt5JobId())) break;
            Thread.sleep(10);
        }

        // Submit passing MT5 Tester receipt for Gen 1 (without repeating hypothesis/diff in receipt)
        var r1 = orch.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "mt5rsi_gene_1", null, null, AlphaRsiPolicyGuard.sha256Hex(gen1Set), "e".repeat(64), "b".repeat(64),
                        true, "", 4, 150, 0.40, 0.32, 0.75, 0.25, 1.40, 1.30, 1.05, false,
                        2.0, 1.60, 0.9, List.of(0.8, -0.3, 0.9, -0.2, 0.7, -0.2, 0.6, 0.5, 0.4, 0.3),
                        0.2, false, null),
                "mt5-tester-agent");

        assertEquals("PASSED", r1.trial().finalVerdict());
        assertEquals("Tighten spread gen 1", r1.trial().hypothesis().get("title"));
        assertTrue(r1.trial().mutationDiffText().contains("+InpMaxSpreadAtrRatio=0.25"));
        assertEquals(0.25, ((Number) r1.trial().mutatedParams().get("InpMaxSpreadAtrRatio")).doubleValue(), 1e-6);
        assertEquals(gen1Set, r1.trial().artifactContent());

        // Reflector output must be persisted into EvolutionMemory
        var mems = orch.listMemories(camp.campaignId(), 10);
        assertFalse(mems.isEmpty());
        assertEquals("Reflected Gen 1 spread gain", mems.get(0).summaryText());

        // Gen 2 must inherit Gen 1's winning .set AND pass Gen 1's structured params to Optuna TPE
        assertTrue(gen2Queued.await(5, java.util.concurrent.TimeUnit.SECONDS), "Gen 2 job should auto-advance");
        assertTrue(capturedDualLoopPayloads.size() >= 2);
        Map<String, Object> gen2Payload = capturedDualLoopPayloads.get(1);
        assertEquals(gen1Set, gen2Payload.get("base_set_content"), "Gen 2 must inherit Gen 1 winning artifact");
        List<Map<String, Object>> pastTrials = (List<Map<String, Object>>) gen2Payload.get("past_trials");
        assertNotNull(pastTrials);
        assertFalse(pastTrials.isEmpty());
        Map<String, Object> firstPastParams = (Map<String, Object>) pastTrials.get(0).get("params");
        assertNotNull(firstPastParams, "past_trials must include structured params for Optuna TPE");
        assertEquals(0.25, ((Number) firstPastParams.get("InpMaxSpreadAtrRatio")).doubleValue(), 1e-6);

        // Consuming single-use HOLDOUT slot must dispatch champion's mutated .set, NOT profile.baseSetContent()
        var promo = promoSvc.listCandidates().stream()
                .filter(p -> r1.trial().trialId().equals(p.trialId()))
                .findFirst().orElseThrow();
        var slot = promoSvc.registerHoldoutSlot(new AlphaRsiDtos.CreateHoldoutSlotRequest(
                "XAUUSD", t0 + 25 * day, t0 + 40 * day, "c".repeat(64)));
        promoSvc.consumeHoldoutSlot(slot.holdoutSlotId(), promo.promotionId());

        org.mockito.Mockito.verify(mockMt5).enqueueAlphaRsiHoldoutJob(
                org.mockito.ArgumentMatchers.eq(promo.promotionId()),
                org.mockito.ArgumentMatchers.eq(slot.holdoutSlotId()),
                org.mockito.ArgumentMatchers.eq("GeneEA"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("XAUUSD"),
                org.mockito.ArgumentMatchers.eq(t0 + 25 * day),
                org.mockito.ArgumentMatchers.eq(t0 + 40 * day),
                org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.eq(gen1Set),
                org.mockito.ArgumentMatchers.eq(""),
                org.mockito.ArgumentMatchers.eq(""),
                org.mockito.ArgumentMatchers.eq("M15")
        );
        orch.shutdownOrchestrator();
    }

    @Test
    void shouldEnrichDerivedFactorsAutoIngestOosCsvAndEnforceAutoCorrelationGate() {
        // 1. Snapshot import auto-enriches causal dimensionless derived extra features
        String csv = "signal_uid,symbol,direction,signal_action,open_time_utc_ms,session_bucket,"
                + "atr_m1_pips,atr_m5_pips,move_5s_atr_ratio,move_30s_atr_ratio,spread_atr_ratio,dist_ema20_atr,tick_rate_zscore_30s,r_multiple\n"
                + "drv_1,XAUUSD,SELL,EXECUTED,1767100000000,NY_OVERLAP,10.0,20.0,-0.8,-1.0,0.20,-1.5,1.5,1.2\n";
        var imp = service.importSnapshots(new AlphaRsiDtos.ImportSnapshotsRequest(
                "BACKTEST", "TRAIN", "drv_src", null, "CSV", csv));
        assertEquals(1, imp.inserted());
        var snap = store.querySnapshots("XAUUSD", "BACKTEST", null, "EXECUTED", null, null).stream()
                .filter(s -> "drv_1".equals(s.signalUid())).findFirst().orElseThrow();
        assertEquals(0.5, ((Number) snap.extraFeatures().get("atr_m1_m5_ratio")).doubleValue(), 1e-4);
        assertEquals(0.8, ((Number) snap.extraFeatures().get("dir_aligned_move_5s")).doubleValue(), 1e-4);
        assertEquals(1.5, ((Number) snap.extraFeatures().get("dir_aligned_dist_ema20")).doubleValue(), 1e-4);
        assertEquals(0.5, ((Number) snap.extraFeatures().get("spread_vol_pressure")).doubleValue(), 1e-4);

        // 2. Receipt with oosSnapshotCsv auto-ingests residual snapshots AND auto-computes correlation vs existing active strategy
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_corr_test", "CorrEA", "XAUUSD", 888L, "AlphaRsi/Core/AlphaRsiMain.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of(), "InpMaxSpreadAtrRatio=0.30\n", "ACTIVE", "f".repeat(64)));
        long t0 = 1_750_000_000_000L;
        long day = 86_400_000L;
        var camp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Corr & Residual CSV Test", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600, null, null, false), "admin");

        List<Double> identicalReturns = List.of(0.8, -0.3, 0.9, -0.2, 0.7, -0.2, 0.6, 0.5, 0.4, 0.3, 0.5, -0.1);
        // Seed an active DEMO_OBSERVE promotion with identical OOS return stream
        store.appendTrial(new AlphaRsiDtos.TrialRecord(
                "trl_active_ref", camp.campaignId(), 1, 1, null, Map.of(), "L1_SET", "", "1".repeat(64), null,
                true, Map.of(), "APPROVED", "ok", true, 0, "job_ref",
                Map.of("expectancy", 0.4), Map.of("trade_returns_pct", identicalReturns), Map.of(), Map.of(),
                Map.of("passed", true), 1.5, 1.0, "PASSED", null, null, null, 0, 1L, t0));
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                "promo_active_ref", "trl_active_ref", profile.profileId(), "XAUUSD", "DEMO_OBSERVE",
                "prereg_1", true, Map.of("pf", 1.5), "DEMO_1", t0, 35, null, "active", null, null, t0, t0));

        String oosCsv = "signal_uid,symbol,direction,signal_action,open_time_utc_ms,session_bucket,atr_m1_pips,atr_m5_pips,r_multiple\n"
                + "oos_res_1,XAUUSD,BUY,EXECUTED,1767200000000,LONDON_CORE,12.0,24.0,-0.7\n";
        // Submit receipt without explicit maxCorrExisting -> must auto-detect corr=1.0 > 0.70 and reject GATE_CORRELATION
        var rec = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_corr_dup", null, null, "a".repeat(64), "f".repeat(64), "b".repeat(64),
                        true, "", 4, 150, 0.40, 0.32, 0.75, 0.25, 1.40, 1.30, 1.05, false,
                        2.0, 1.60, 0.9, identicalReturns, null, false, null, oosCsv),
                "mt5-tester-agent");
        assertEquals("REJECTED_GATES", rec.trial().finalVerdict());
        assertEquals("GATE_CORRELATION", rec.trial().rejectCode());
        assertNotNull(rec.trial().gatesVerdict().get("oos_t_stat"));
        assertTrue(((Number) rec.trial().gatesVerdict().get("oos_t_stat")).doubleValue() > 1.0);

        // Verify oosSnapshotCsv was auto-ingested tagged with sourceRefId = trialId
        var residualImported = store.querySnapshots("XAUUSD", "BACKTEST", null, "EXECUTED", null, null).stream()
                .filter(s -> rec.trial().trialId().equals(s.sourceRefId())).toList();
        assertEquals(1, residualImported.size());
        assertEquals("oos_res_1", residualImported.get(0).signalUid());

        // 3. Durable pending dispatch survives across orchestrator restarts & causal leakage is hard-rejected
        store.savePendingDispatch(new AlphaRsiDtos.PendingDispatchRecord(
                "job_causal_fail", camp.campaignId(), null,
                Map.of("title", "Leaky L2 candidate"), "+rule", Map.of("ema_slope_m5_atr", 0.5),
                "// slot", "Slots/AlphaEntryFilter.mqh", "7".repeat(64), 90, t0));
        var causalRec = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_causal_fail", null, null, "a".repeat(64), "f".repeat(64), "b".repeat(64),
                        true, "", 4, 150, 0.45, 0.35, 0.80, 0.25, 1.45, 1.35, 1.10, false,
                        2.1, 1.65, 0.9, List.of(0.5, -0.2, 0.6, -0.1, 0.4, 0.3, -0.2, 0.5, 0.4, 0.3),
                        0.1, false, null, null, false),
                "mt5-tester-agent");
        assertEquals("REJECTED_GUARDRAIL", causalRec.trial().finalVerdict());
        assertEquals("CAUSAL_LEAKAGE_DETECTED", causalRec.trial().rejectCode());
        assertEquals("Leaky L2 candidate", causalRec.trial().hypothesis().get("title"));
        assertEquals("Slots/AlphaEntryFilter.mqh", causalRec.trial().slotRelPath());

        // 4. 3D Pareto front filtering retains non-dominated elites and drops dominated candidates
        var tDomA = new AlphaRsiDtos.TrialRecord(
                "trl_p1", camp.campaignId(), 1, 10, null, Map.of(), "L2_DSL", "", "1".repeat(64), null,
                true, Map.of(), "APPROVED", "ok", true, 0, null,
                Map.of(), Map.of("wfa_profitable_fold_ratio", 0.70), Map.of("pf", 1.25), Map.of(),
                Map.of("passed", true), 2.0, 0.9, "PASSED", null, null, null, 0, 1L, t0);
        var tDomB = new AlphaRsiDtos.TrialRecord(
                "trl_p2", camp.campaignId(), 2, 11, null, Map.of(), "L2_DSL", "", "2".repeat(64), null,
                true, Map.of(), "APPROVED", "ok", true, 0, null,
                Map.of(), Map.of("wfa_profitable_fold_ratio", 0.90), Map.of("pf", 1.50), Map.of(),
                Map.of("passed", true), 1.6, 0.9, "PASSED", null, null, null, 0, 1L, t0);
        var tDominated = new AlphaRsiDtos.TrialRecord(
                "trl_p3", camp.campaignId(), 3, 12, null, Map.of(), "L2_DSL", "", "3".repeat(64), null,
                true, Map.of(), "APPROVED", "ok", true, 0, null,
                Map.of(), Map.of("wfa_profitable_fold_ratio", 0.65), Map.of("pf", 1.20), Map.of(),
                Map.of("passed", true), 1.5, 0.9, "PASSED", null, null, null, 0, 1L, t0);
        var pareto = AlphaRsiCampaignOrchestrator.computeParetoFront(List.of(tDomA, tDomB, tDominated));
        assertEquals(2, pareto.size());
        assertTrue(pareto.stream().anyMatch(t -> "trl_p1".equals(t.trialId())));
        assertTrue(pareto.stream().anyMatch(t -> "trl_p2".equals(t.trialId())));

        // 4b. 2-elite Pareto pool must rotate across both elites on consecutive stalled generations (no +2 parity stall)
        var tDomAWithArt = new AlphaRsiDtos.TrialRecord(
                "trl_p1", camp.campaignId(), 1, 10, null, Map.of(), "L2_DSL", "", "1".repeat(64), null,
                true, Map.of(), "APPROVED", "ok", true, 0, null,
                Map.of(), Map.of("wfa_profitable_fold_ratio", 0.70), Map.of("pf", 1.25), Map.of(),
                Map.of("passed", true), 2.0, 0.9, "PASSED", null, null, null, 0, 1L, t0,
                Map.of(), "// art A", "Slots/AlphaEntryFilter.mqh");
        var tDomBWithArt = new AlphaRsiDtos.TrialRecord(
                "trl_p2", camp.campaignId(), 2, 11, null, Map.of(), "L2_DSL", "", "2".repeat(64), null,
                true, Map.of(), "APPROVED", "ok", true, 0, null,
                Map.of(), Map.of("wfa_profitable_fold_ratio", 0.90), Map.of("pf", 1.50), Map.of(),
                Map.of("passed", true), 1.6, 0.9, "PASSED", null, null, null, 0, 1L, t0,
                Map.of(), "// art B", "Slots/AlphaEntryFilter.mqh");
        var mockSidecarForPareto = mock(AlphaRsiSidecarClient.class);
        var guardForPareto = new AlphaRsiPolicyGuard(store, props, portalCtx, mockSidecarForPareto);
        var orchForPareto = new AlphaRsiCampaignOrchestrator(store, portalCtx, mockSidecarForPareto,
                (com.quant.alpharsix.server.framework.web.SseEventGateway) null, guardForPareto);
        var pickGen3 = orchForPareto.selectEliteParentTrial(camp, List.of(tDomAWithArt, tDomBWithArt), 2);
        var pickGen4 = orchForPareto.selectEliteParentTrial(camp, List.of(tDomAWithArt, tDomBWithArt), 3);
        assertNotNull(pickGen3);
        assertNotNull(pickGen4);
        assertNotEquals(pickGen3.trialId(), pickGen4.trialId(), "2-elite Pareto rotation must alternate across stalled gens");
        orchForPareto.shutdownOrchestrator();

        // 4c. Fail-closed HOLDOUT dispatch: missing candidate artifact must reject BEFORE consuming single-use HOLDOUT slot
        var mockMt5ForGuard = mock(com.quant.alpharsix.backtest.admin.Mt5BacktestService.class);
        var wiredPortal = mock(AlpharsixPortalContext.class);
        when(wiredPortal.getMt5BacktestService()).thenReturn(mockMt5ForGuard);
        var promoSvcGuard = new AlphaRsiPromotionService(store, wiredPortal, mockSidecarForPareto);
        store.appendTrial(tDomA); // artifactContent is null
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                "promo_no_art", tDomA.trialId(), camp.profileId(), "XAUUSD", "BACKTEST_PASS",
                null, null, Map.of(), null, null, 0, null, "ok", null, null, t0, t0, null, null));
        var guardSlot = promoSvcGuard.registerHoldoutSlot(new AlphaRsiDtos.CreateHoldoutSlotRequest(
                "XAUUSD", t0 + 30 * day, t0 + 40 * day, "e".repeat(64)));
        assertThrows(BizException.class, () -> promoSvcGuard.consumeHoldoutSlot(guardSlot.holdoutSlotId(), "promo_no_art"));
        assertEquals("AVAILABLE", store.getHoldoutSlot(guardSlot.holdoutSlotId()).status(),
                "Failed fail-closed HOLDOUT check must NOT consume single-use slot");

        // 5. Online drift RETIRE_SUGGESTED idempotently queues an OFFLINE CREATED retrain campaign (never auto-runs/live-edits)
        int beforeCampaigns = store.listCampaigns().size();
        var drift1 = service.evaluateAndSaveDrift(new AlphaRsiDtos.EvaluateDriftRequest(
                "promo_active_ref", "DEMO", "DEMO_1", 0.35,
                List.of(-0.9, -0.8, -0.7, -0.9, -0.6, -0.8, -0.7, -0.9, -0.8, -0.7),
                List.of(0.1, 0.2, 0.3, 0.4, 0.5, 0.6),
                List.of(0.9, 0.95, 0.92, 0.88, 0.96, 0.91),
                0.5, 1.4));
        assertEquals("RETIRE_SUGGESTED", drift1.driftState());
        var retrainCamps = store.listCampaigns().stream()
                .filter(c -> c.campaignName() != null && c.campaignName().startsWith("[Auto-Retrain]"))
                .toList();
        assertEquals(1, retrainCamps.size());
        assertEquals("CREATED", retrainCamps.get(0).status());
        assertEquals(beforeCampaigns + 1, store.listCampaigns().size());
        // Second RETIRE_SUGGESTED drift event must be idempotent (does NOT duplicate queued retrain campaign)
        service.evaluateAndSaveDrift(new AlphaRsiDtos.EvaluateDriftRequest(
                "promo_active_ref", "DEMO", "DEMO_1", 0.35,
                List.of(-0.9, -0.8, -0.7, -0.9, -0.6, -0.8, -0.7, -0.9, -0.8, -0.7),
                List.of(0.1, 0.2, 0.3, 0.4, 0.5, 0.6),
                List.of(0.9, 0.95, 0.92, 0.88, 0.96, 0.91),
                0.5, 1.4));
        assertEquals(beforeCampaigns + 1, store.listCampaigns().size());
    }

    @Test
    void shouldEnforceImmutableStrategyVersionsCampaignFreezeAndCrossVersionIsolation() {
        long t0 = 1750000000000L;
        long day = 86_400_000L;
        String coreV1 = "1".repeat(64);
        String coreV2 = "2".repeat(64);

        // 1. Save initial profile -> auto-creates immutable V1
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_ver_family", "GoldScalper", "XAUUSD", 1001L, "Core/GoldScalper.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpRsiLen", Map.of("min", 8.0, "max", 24.0, "step", 2.0, "integer", true)),
                "InpRsiLen=14\n", "ACTIVE", coreV1));
        assertNotNull(profile.activeVersionId());
        var versions1 = service.listStrategyVersions(profile.profileId());
        assertEquals(1, versions1.size());
        var v1 = versions1.get(0);
        assertEquals(1, v1.versionNo());
        assertEquals(profile.activeVersionId(), v1.versionId());

        // 2. Idempotent version creation with identical execution content reuses V1
        var v1Dup = service.createStrategyVersion(profile.profileId(), new AlphaRsiDtos.CreateStrategyVersionRequest(
                "GoldScalper", "XAUUSD", 1001L, "Core/GoldScalper.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpRsiLen", Map.of("min", 8.0, "max", 24.0, "step", 2.0, "integer", true)),
                "InpRsiLen=14\n", coreV1, null, null, "re-import same content", true));
        assertEquals(v1.versionId(), v1Dup.versionId(), "Identical execution content must idempotently reuse V1");
        assertEquals(1, service.listStrategyVersions(profile.profileId()).size());

        // 3. Create Campaign A bound to V1 -> freezes V1 snapshot
        var campA = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Camp V1-A", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                "a".repeat(64), null, false, v1.versionId()), "admin");
        assertEquals(v1.versionId(), campA.strategyVersionId());
        assertNotNull(campA.frozenProfileSnapshot());
        assertEquals(v1.manifestSha256(), campA.manifestSha256());
        assertEquals(v1.baseSetSha256(), campA.baseSetSha256());

        // 4. Attempting to overwrite execution fields on an in-use profile via saveProfile MUST fail-closed (CONFLICT)
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                profile.profileId(), "GoldScalper", "XAUUSD", 1001L, "Core/GoldScalperV2.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpRsiLen", Map.of("min", 8.0, "max", 24.0, "step", 2.0, "integer", true)),
                "InpRsiLen=16\n", "ACTIVE", coreV2)));

        // Pure display metadata update (eaName only) on in-use profile MUST still succeed while preserving activeVersionId
        var metaUpdated = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                profile.profileId(), "GoldScalper Renamed", "XAUUSD", 1001L, "Core/GoldScalper.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpRsiLen", Map.of("min", 8.0, "max", 24.0, "step", 2.0, "integer", true)),
                "InpRsiLen=14\n", "ACTIVE", coreV1));
        assertEquals("GoldScalper Renamed", metaUpdated.eaName());
        assertEquals(v1.versionId(), metaUpdated.activeVersionId());

        // 5. Record a real MT5 Tester receipt on Camp A (V1) with pending dispatch verification
        String validArt = "InpRsiLen=12\n";
        String validArtSha = AlphaRsiPolicyGuard.sha256Hex(validArt);
        store.savePendingDispatch(new AlphaRsiDtos.PendingDispatchRecord(
                "job_v1_1", campA.campaignId(), null,
                Map.of("title", "V1 candidate"), "+InpRsiLen=12",
                Map.of("InpRsiLen", 12), validArt, "", "b".repeat(64), 50, t0,
                v1.versionId(), v1.manifestSha256(), validArtSha));

        // Mismatched artifactSha256 must fail-closed AND NOT consume pending dispatch
        assertThrows(BizException.class, () -> service.ingestTesterReceiptAndAdvance(
                campA.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_v1_1", null, null, "f".repeat(64), coreV1, "d".repeat(64),
                        true, "", 4, 140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, List.of(0.8, -0.4, 0.9, -0.3, 0.7, -0.2, 0.6, -0.3, 0.5, 0.4),
                        0.2, false, null),
                "mt5-tester-agent"));
        assertNotNull(store.getPendingDispatch("job_v1_1"), "Rejected receipt must NOT discard pending dispatch");

        // Valid receipt succeeds and increments family cumulative N to 1
        var v1Receipt = service.ingestTesterReceiptAndAdvance(
                campA.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_v1_1", null, null, validArtSha, coreV1, "d".repeat(64),
                        true, "", 4, 140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, List.of(0.8, -0.4, 0.9, -0.3, 0.7, -0.2, 0.6, -0.3, 0.5, 0.4),
                        0.2, false, null),
                "mt5-tester-agent");
        assertEquals("PASSED", v1Receipt.trial().finalVerdict());
        assertEquals(v1.versionId(), v1Receipt.trial().strategyVersionId());
        assertEquals(1, store.countProfileCumulativeTrials(profile.profileId()));

        // 6. Create explicit immutable V2 (core logic & baseMq5Path changed) -> family cumulative N MUST NOT reset
        // Cross-family originTrialId must be rejected
        var otherProfile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_ver_other_family", "OtherEA", "XAUUSD", 2002L, "Core/Other.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of(), "InpRsiLen=14\n", "ACTIVE", coreV1));
        assertThrows(BizException.class, () -> service.createStrategyVersion(
                otherProfile.profileId(),
                new AlphaRsiDtos.CreateStrategyVersionRequest(
                        "OtherEA", "XAUUSD", 2002L, "Core/OtherV2.mq5",
                        List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                        Map.of(), "InpRsiLen=20\n", coreV2, null, v1Receipt.trial().trialId(), "cross-family leak", true)));

        var v2 = service.createStrategyVersion(profile.profileId(), new AlphaRsiDtos.CreateStrategyVersionRequest(
                "GoldScalper", "XAUUSD", 1001L, "Core/GoldScalperV2.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpRsiLen", Map.of("min", 8.0, "max", 24.0, "step", 2.0, "integer", true)),
                "InpRsiLen=18\n", coreV2, v1.versionId(), v1Receipt.trial().trialId(), "Updated entry logic", true));
        assertEquals(2, v2.versionNo());
        assertEquals(v1.versionId(), v2.parentVersionId());
        assertEquals(v1Receipt.trial().trialId(), v2.originTrialId());
        assertEquals(1, store.countProfileCumulativeTrials(profile.profileId()),
                "Creating V2 MUST NOT reset strategy-family cumulative_trials_n");

        // Camp A (V1) still enforces V1 coreManifestSha256 (rejects V2 coreSha!)
        assertThrows(BizException.class, () -> service.ingestTesterReceiptAndAdvance(
                campA.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_v1_wrong_core", null, null, "e".repeat(64), coreV2, "d".repeat(64),
                        true, "", 4, 140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, null, null, false, null),
                "mt5-tester-agent"));

        // 7. Campaign B on V2 MUST reject V1 trial as parentTrialId (cross-version parent isolation)
        var campB = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Camp V2-B", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                "a".repeat(64), null, false, v2.versionId()), "admin");
        assertThrows(BizException.class, () -> service.ingestTesterReceiptAndAdvance(
                campB.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_v2_cross_parent", null, v1Receipt.trial().trialId(), "c".repeat(64), coreV2, "d".repeat(64),
                        true, "", 4, 140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, null, null, false, null),
                "mt5-tester-agent"));

        // stepCampaign on V2 MUST also reject V1 parentTrialId
        assertThrows(BizException.class, () -> service.stepCampaign(
                campB.campaignId(),
                new AlphaRsiDtos.StepCampaignRequest(
                        v1Receipt.trial().trialId(), null, "job_step_cross_parent",
                        140, 0.40, 0.30, 0.75, 0.20, 1.35, 1.20, 0.95, false,
                        2.0, 1.55, 0.9, null, null, false, null),
                "admin"));

        // 8. Compatible history helper: sibling V1 campaign sees V1 trial, V2 campaign does NOT see V1 trial;
        //    sibling V1 campaign with different frozen policySha256 is also excluded
        var campA2 = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Camp V1-A2", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                "a".repeat(64), null, false, v1.versionId()), "admin");
        var campA3DiffPolicy = new AlphaRsiDtos.CampaignRecord(
                "camp_v1_diff_policy", "Camp V1 Diff Policy", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 3600, 4, Map.of(), Map.of(),
                5, 0, 0, 0L, null, null, "CREATED", null, "admin", t0, t0,
                "a".repeat(64), null, null, v1.versionId(), campA2.frozenProfileSnapshot(),
                v1.manifestSha256(), v1.baseSetSha256(), v1.searchSpaceSha256(), "0".repeat(64), false);
        var mockSidecar = mock(AlphaRsiSidecarClient.class);
        var guard = new AlphaRsiPolicyGuard(store, props, portalCtx, mockSidecar);
        var orch = new AlphaRsiCampaignOrchestrator(store, portalCtx, mockSidecar,
                (com.quant.alpharsix.server.framework.web.SseEventGateway) null, guard);
        try {
            var v1History = orch.collectCompatibleVersionHistory(campA2, List.of(), 10);
            assertEquals(1, v1History.size());
            assertEquals(v1Receipt.trial().trialId(), v1History.get(0).trialId());

            var v1DiffPolicyHistory = orch.collectCompatibleVersionHistory(campA3DiffPolicy, List.of(), 10);
            assertTrue(v1DiffPolicyHistory.isEmpty(), "Sibling campaign with different policySha256 must not mix history");

            var v2History = orch.collectCompatibleVersionHistory(campB, List.of(), 10);
            assertTrue(v2History.isEmpty(), "V2 campaign MUST NOT inherit V1 trials into search history");
        } finally {
            orch.shutdownOrchestrator();
        }

        // 9. HOLDOUT dispatch for V1 promotion uses V1 frozen baseMq5Path even though V2 is now active,
        //    and tampered artifact content vs artifactSha256 fails closed without consuming slot
        var mockMt5 = mock(com.quant.alpharsix.backtest.admin.Mt5BacktestService.class);
        var wiredPortal = mock(AlpharsixPortalContext.class);
        when(wiredPortal.getMt5BacktestService()).thenReturn(mockMt5);
        var promoSvc = new AlphaRsiPromotionService(store, wiredPortal, mockSidecar);

        // Tampered trial artifact hash -> fails closed, slot stays AVAILABLE
        String tamperedTrialId = "trl_tampered_v1";
        store.appendTrial(new AlphaRsiDtos.TrialRecord(
                tamperedTrialId, campA.campaignId(), 2, 2, null, Map.of(), "L1_SET", "+x",
                "9".repeat(64), null, true, Map.of(), "APPROVED", "ok", true, 0, "job_tamp",
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of("passed", true), 1.5, 0.9,
                "PASSED", null, null, null, 0, 1L, t0, Map.of(), "InpRsiLen=99\n", "",
                v1.versionId(), v1.manifestSha256()));
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                "promo_tampered_art", tamperedTrialId, profile.profileId(), "XAUUSD", "BACKTEST_PASS",
                null, null, Map.of(), null, null, 0, null, "ok", null, null, t0, t0, null, null, v1.versionId()));
        var slot1 = promoSvc.registerHoldoutSlot(new AlphaRsiDtos.CreateHoldoutSlotRequest(
                "XAUUSD", t0 + 30 * day, t0 + 40 * day, "7".repeat(64)));
        assertThrows(BizException.class, () -> promoSvc.consumeHoldoutSlot(slot1.holdoutSlotId(), "promo_tampered_art"));
        assertEquals("AVAILABLE", store.getHoldoutSlot(slot1.holdoutSlotId()).status());

        // Valid V1 promotion dispatches V1's frozen Core/GoldScalper.mq5 (NOT V2's Core/GoldScalperV2.mq5!)
        var v1Promo = store.findPromotionByTrialId(v1Receipt.trial().trialId());
        assertNotNull(v1Promo);
        promoSvc.consumeHoldoutSlot(slot1.holdoutSlotId(), v1Promo.promotionId());
        org.mockito.Mockito.verify(mockMt5).enqueueAlphaRsiHoldoutJob(
                org.mockito.ArgumentMatchers.eq(v1Promo.promotionId()),
                org.mockito.ArgumentMatchers.eq(slot1.holdoutSlotId()),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("Core/GoldScalper.mq5"),
                org.mockito.ArgumentMatchers.eq("XAUUSD"),
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.eq(validArt),
                org.mockito.ArgumentMatchers.eq(""),
                org.mockito.ArgumentMatchers.eq(""),
                org.mockito.ArgumentMatchers.eq("M15")
        );

        // 10. LEGACY_UNVERIFIED campaign must fail-closed on execution (read-only audit only)
        store.upsertCampaign(new AlphaRsiDtos.CampaignRecord(
                "camp_legacy_1", "Legacy Pre-V12", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 3600, 4, Map.of(), Map.of(),
                5, 0, 0, 0L, null, null, "CREATED", null, "admin", t0, t0,
                null, null, null, null, null, null, null, null, null, true));
        assertThrows(BizException.class, () -> service.stepCampaign("camp_legacy_1", new AlphaRsiDtos.StepCampaignRequest(
                null, null, "j_leg", 140, 0.4, 0.3, 0.75, 0.2, 1.35, 1.2, 0.95, false,
                2.0, 1.55, 0.9, null, null, false, null), "admin"));
    }

    @Test
    void shouldBlockSkipPlateauPromotionMarkMissingSnapshotsAndUseRMultipleForDrift() {
        String coreSha = "a".repeat(64);
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_p0_gates", "GateEA", "XAUUSD", 333L, "AlphaRsi/Core/AlphaRsiMain.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpFast", Map.of("min", 4, "max", 20, "step", 2)),
                "InpFast=10\n", "ACTIVE", coreSha, List.of("H1"), "H1"));

        long t0 = 1_750_000_000_000L;
        long day = 86_400_000L;
        var camp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "P0 Gate Integrity", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 2, 10, Map.of(), 3600, null, null, false,
                profile.activeVersionId(), "H1", List.of("InpFast"), null, null, "AUTO"), "admin");

        // 1. skipPlateau=true MUST NOT pass or auto-create BACKTEST_PASS promotion
        var skipped = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_skip_plateau", null, null, "b".repeat(64), coreSha, "c".repeat(64),
                        true, "", 2, 140, 20.0, 18.0, 0.80, 12.0, 1.40, 2.0, 0.0, false,
                        1.8, 1.60, 1.0, null, null, true, Map.of("title", "Skipped Plateau")),
                "mt5-tester-agent");
        assertEquals("REJECTED_GATES", skipped.trial().finalVerdict());
        assertEquals("GATE_PLATEAU_SKIPPED", skipped.trial().rejectCode());
        assertEquals(0.0, skipped.trial().fitnessScore());
        assertEquals(Boolean.TRUE, skipped.trial().guardrailReport().get("snapshot_csv_missing"));
        assertNull(store.findPromotionByTrialId(skipped.trial().trialId()));

        // 2. Full valid receipt with USD expectancy=25.0 but R-multiple mean=+0.25R -> drift radar MUST use R (not USD)
        List<Double> rReturns = List.of(0.5, 0.0, 0.4, 0.1, 0.5, 0.0, 0.4, 0.1, 0.5, 0.0); // mean = +0.25R
        var passed = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_r_unit", null, null, "d".repeat(64), coreSha, "e".repeat(64),
                        true, "", 2, 140, 30.0, 25.0, 0.80, 12.0, 1.40, 2.0, 1.70, false,
                        1.8, 1.60, 1.0, rReturns, 0.2, false, Map.of("title", "Real R Unit")),
                "mt5-tester-agent");
        assertEquals("PASSED", passed.trial().finalVerdict());
        assertEquals(0.25, ((Number) passed.trial().oosMetrics().get("expectancy_r")).doubleValue(), 1e-4);

        var promo = store.findPromotionByTrialId(passed.trial().trialId());
        assertNotNull(promo);
        // Seed live DEMO snapshots around +0.22R (slightly below +0.25R baseline, healthy!)
        StringBuilder demoCsv = new StringBuilder(
                "schema_version,run_mode,source_ref_id,signal_uid,deal_ticket,magic_number,symbol,direction,signal_action,open_time_utc_ms,session_bucket,hour_utc,weekday_utc,r_multiple,expected_slippage_pips\n");
        for (int i = 0; i < 12; i++) {
            demoCsv.append("v1,DEMO,acc_1,dm_").append(i).append(",").append(i).append(",333,XAUUSD,BUY,EXECUTED,")
                    .append(t0 + i * 60_000L).append(",LONDON_CORE,10,2,0.22,0.5\n");
        }
        service.importSnapshots(new AlphaRsiDtos.ImportSnapshotsRequest("DEMO", "LIVE_OBS", "acc_1", "p", "CSV", demoCsv.toString()));
        var drift = service.evaluateAndSaveDrift(new AlphaRsiDtos.EvaluateDriftRequest(
                promo.promotionId(), "DEMO", "acc_1", 0.0, List.of(), List.of(), List.of(), 0.5, 0.5));
        assertEquals(0.25, drift.oosBaselineExpectancyR(), 1e-4, "Drift baseline must use R-multiple, not USD payoff");
        assertEquals("HEALTHY", drift.driftState(), "Healthy +0.22R live vs +0.25R baseline must not trigger false alarm");
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldHandleMt5JobFailureEventEnforceBaselineAnchorAndRankByRawFitness() throws Exception {
        var mockSidecar = mock(AlphaRsiSidecarClient.class);
        var mockMt5 = mock(com.quant.alpharsix.backtest.admin.Mt5BacktestService.class);
        var bus = new com.quant.alpharsix.backtest.admin.AdminEventBus();
        when(portalCtx.getMt5BacktestService()).thenReturn(mockMt5);
        when(portalCtx.getEventBus()).thenReturn(bus);

        java.util.List<Map<String, Object>> dualPayloads = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicInteger jobSeq = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.CountDownLatch baseDispatched = new java.util.concurrent.CountDownLatch(1);
        java.util.List<com.quant.alpharsix.backtest.admin.Mt5BacktestService.AlphaRsiBacktestJobSpec> dispatchedSpecs =
                new java.util.concurrent.CopyOnWriteArrayList<>();

        String baseSet = "InpFast=10\nInpSlow=30\n";
        String candSet = "InpFast=8\nInpSlow=30\n";

        when(mockSidecar.runDualLoopStrict(org.mockito.ArgumentMatchers.anyMap())).thenAnswer(inv -> {
            dualPayloads.add(new java.util.LinkedHashMap<>(inv.getArgument(0)));
            Map<String, Object> resp = new java.util.LinkedHashMap<>();
            resp.put("proposed_mutation_type", "L1_SET");
            resp.put("proposed_artifact_content", candSet);
            resp.put("proposed_diff_text", "-InpFast=10\n+InpFast=8");
            resp.put("artifact_sha256", AlphaRsiPolicyGuard.sha256Hex(candSet));
            resp.put("mutated_param_keys", List.of("InpFast"));
            resp.put("mutated_params", Map.of("InpFast", 8));
            resp.put("hypothesis", Map.of("title", "Adjust InpFast", "proposed_change", "InpFast=8"));
            resp.put("llm_trace_sha256", "8".repeat(64));
            resp.put("token_usage", 50);
            return resp;
        });
        when(mockSidecar.evaluateGates(org.mockito.ArgumentMatchers.anyMap())).thenReturn(java.util.Optional.empty());
        when(mockSidecar.reflectTrial(org.mockito.ArgumentMatchers.anyMap())).thenReturn(java.util.Optional.empty());
        when(mockMt5.enqueueAlphaRsiJob(org.mockito.ArgumentMatchers.any(
                com.quant.alpharsix.backtest.admin.Mt5BacktestService.AlphaRsiBacktestJobSpec.class))).thenAnswer(inv -> {
            dispatchedSpecs.add(inv.getArgument(0));
            int n = jobSeq.incrementAndGet();
            var j = new com.quant.alpharsix.backtest.admin.Mt5BacktestService.BacktestJob();
            j.jobId = "mt5rsi_base_" + n;
            j.status = "QUEUED";
            if (n == 1) baseDispatched.countDown();
            return j;
        });

        var guard = new AlphaRsiPolicyGuard(store, props, portalCtx, mockSidecar);
        var orch = new AlphaRsiCampaignOrchestrator(store, portalCtx, mockSidecar,
                (com.quant.alpharsix.server.framework.web.SseEventGateway) null, guard);
        try {
            var profile = guard.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                    "ea_base_anchor", "BaseEA", "XAUUSD", 555L, "AlphaRsi/Core/AlphaRsiMain.mq5",
                    List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                    Map.of("InpFast", Map.of("min", 4, "max", 20, "step", 2),
                            "InpSlow", Map.of("min", 20, "max", 60, "step", 5)),
                    baseSet, "ACTIVE", "f".repeat(64), List.of("H1"), "H1"));
            long t0 = 1_750_000_000_000L;
            long day = 86_400_000L;

            // A. MT5 FAILED event transitions stuck RUNNING campaign to FAILED
            var stuckCamp = orch.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                    "Zombie Guard", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                    t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 2, 5, Map.of(), 3600), "admin");
            store.upsertCampaign(stuckCamp.withRuntimeState(0, 0, 0L, null, null, "RUNNING", "waiting", t0, "mt5_dead_1"));
            bus.publish("MT5_BT_STATUS", Map.of(
                    "jobId", "mt5_dead_1", "jobType", "ALPHA_RSI_EVOLUTION",
                    "campaignId", stuckCamp.campaignId(), "status", "FAILED", "error", "terminal crashed"));
            var afterFail = store.getCampaign(stuckCamp.campaignId());
            assertEquals("FAILED", afterFail.status());
            assertNull(afterFail.activeMt5JobId());

            // B. requireBaselineAnchor dispatches unmutated baseSet as Gen 1, blocks worse candidate, passes better one
            var camp = orch.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                    "Baseline Anchor Flow", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                    t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 2, 8,
                    Map.of("requireBaselineAnchor", true, "earlyStopPatience", 5), 3600), "admin");
            orch.startCampaign(camp.campaignId(), "admin");
            assertTrue(baseDispatched.await(5, java.util.concurrent.TimeUnit.SECONDS), "Baseline job should dispatch first");
            assertEquals(baseSet, dispatchedSpecs.get(0).rawSetContent());
            assertTrue(dispatchedSpecs.get(0).skipPlateau());
            assertEquals(0, dualPayloads.size(), "Baseline anchor must not call Python mutation");

            // Wait for activeMt5JobId to be persisted
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                if ("mt5rsi_base_1".equals(store.getCampaign(camp.campaignId()).activeMt5JobId())) break;
                Thread.sleep(10);
            }

            // Ingest baseline receipt: must record BASELINE_ANCHOR without incrementing N or promoting
            var baseResp = orch.ingestTesterReceiptAndAdvance(
                    camp.campaignId(),
                    new AlphaRsiDtos.TesterReceiptRequest(
                            "mt5rsi_base_1", null, null, AlphaRsiPolicyGuard.sha256Hex(baseSet), "f".repeat(64), "1".repeat(64),
                            true, "", 2, 130, 0.30, 0.25, 0.75, 0.15, 1.30, 1.8, 0.0, false,
                            1.5, 1.50, 1.0, List.of(0.5, 0.0, 0.4, 0.1, 0.5, 0.0, 0.4, 0.1, 0.5, 0.0),
                            0.2, true, null),
                    "mt5-tester-agent");
            assertEquals("BASELINE_ANCHOR", baseResp.trial().rejectCode());
            assertEquals(0, store.countProfileCumulativeTrials(profile.profileId()));
            assertNull(store.findPromotionByTrialId(baseResp.trial().trialId()));

            // Wait for Gen 2 dispatch & verify full bounded param vector passed to sidecar
            deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline && dualPayloads.isEmpty()) {
                Thread.sleep(10);
            }
            assertFalse(dualPayloads.isEmpty());
            List<Map<String, Object>> past = (List<Map<String, Object>>) dualPayloads.get(0).get("past_trials");
            assertNotNull(past);
            Map<String, Object> basePastParams = (Map<String, Object>) past.get(0).get("params");
            assertEquals(10.0, ((Number) basePastParams.get("InpFast")).doubleValue(), 1e-6);
            assertEquals(30.0, ((Number) basePastParams.get("InpSlow")).doubleValue(), 1e-6);

            // Worse candidate (exp=0.10R, calmar=1.0, pf=1.25 vs baseline 0.25R, 1.5, 1.5) -> GATE_NO_BASELINE_IMPROVEMENT
            var worseResp = orch.ingestTesterReceiptAndAdvance(
                    camp.campaignId(),
                    new AlphaRsiDtos.TesterReceiptRequest(
                            "mt5rsi_base_2", null, null, AlphaRsiPolicyGuard.sha256Hex(candSet), "f".repeat(64), "2".repeat(64),
                            true, "", 2, 130, 0.15, 0.10, 0.70, 0.08, 1.20, 1.0, 0.9, false,
                            1.0, 1.25, 1.0, List.of(0.3, -0.1, 0.2, 0.0, 0.3, -0.1, 0.2, 0.0, 0.3, -0.1),
                            0.2, false, null),
                    "mt5-tester-agent");
            assertEquals("GATE_NO_BASELINE_IMPROVEMENT", worseResp.trial().rejectCode());
            assertNull(store.findPromotionByTrialId(worseResp.trial().trialId()));

            // Better candidate (exp=0.35R, calmar=2.0, pf=1.70) -> PASSED & promoted
            var win1 = orch.ingestTesterReceiptAndAdvance(
                    camp.campaignId(),
                    new AlphaRsiDtos.TesterReceiptRequest(
                            "mt5rsi_win_1", null, null, AlphaRsiPolicyGuard.sha256Hex(candSet), "f".repeat(64), "3".repeat(64),
                            true, "", 2, 140, 0.40, 0.35, 0.75, 0.20, 1.35, 2.0, 1.8, false,
                            2.0, 1.70, 1.0, List.of(0.7, 0.0, 0.6, 0.1, 0.7, 0.0, 0.6, 0.1, 0.7, 0.0),
                            0.2, false, null),
                    "mt5-tester-agent");
            assertEquals("PASSED", win1.trial().finalVerdict());
            assertNotNull(store.findPromotionByTrialId(win1.trial().trialId()));
            assertTrue(((Number) win1.trial().oosMetrics().get("oos_expectancy_r_delta")).doubleValue() > 0.0);

            // C. Late-gen candidate with HIGHER raw_fitness_score beats earlier champion even after N grows large
            for (int k = 0; k < 25; k++) {
                store.incrementProfileCumulativeTrials(profile.profileId(), t0);
            }
            var win2 = orch.ingestTesterReceiptAndAdvance(
                    camp.campaignId(),
                    new AlphaRsiDtos.TesterReceiptRequest(
                            "mt5rsi_win_2", null, null, AlphaRsiPolicyGuard.sha256Hex(candSet), "f".repeat(64), "4".repeat(64),
                            true, "", 2, 140, 0.45, 0.40, 0.80, 0.22, 1.40, 2.2, 2.0, false,
                            2.2, 1.75, 1.0, List.of(0.8, 0.0, 0.7, 0.1, 0.8, 0.0, 0.7, 0.1, 0.8, 0.0),
                            0.2, false, null),
                    "mt5-tester-agent");
            assertEquals("PASSED", win2.trial().finalVerdict());
            assertEquals(win2.trial().trialId(), store.getCampaign(camp.campaignId()).bestTrialId(),
                    "Higher raw_fitness_score must beat earlier champion despite higher cumulative N");
        } finally {
            orch.shutdownOrchestrator();
            bus.close();
        }
    }

    @Test
    void shouldAutoVerifyHoldoutArchiveCompletionAndSyncDemoDriftLoop() {
        var mockSidecar = mock(AlphaRsiSidecarClient.class);
        var mockMt5 = mock(com.quant.alpharsix.backtest.admin.Mt5BacktestService.class);
        var bus = new com.quant.alpharsix.backtest.admin.AdminEventBus();
        when(portalCtx.getMt5BacktestService()).thenReturn(mockMt5);
        when(portalCtx.getEventBus()).thenReturn(bus);

        var promoSvc = new AlphaRsiPromotionService(store, portalCtx, mockSidecar);
        var guard = new AlphaRsiPolicyGuard(store, props, portalCtx, mockSidecar);
        var attr = new AlphaRsiAttributionService(store, portalCtx, mockSidecar, guard);
        var orch = new AlphaRsiCampaignOrchestrator(store, portalCtx, mockSidecar,
                (com.quant.alpharsix.server.framework.web.SseEventGateway) null, guard);
        var fullSvc = new AlphaRsiService(store, portalCtx, mockSidecar, guard, attr, orch, promoSvc);

        try {
            String coreSha = "c".repeat(64);
            var profile = fullSvc.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                    "ea_ho_auto", "HoldoutAutoEA", "XAUUSD", 888L, "AlphaRsi/Core/AlphaRsiMain.mq5",
                    List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                    Map.of("InpFast", Map.of("min", 4, "max", 20, "step", 2)),
                    "InpFast=10\n", "ACTIVE", coreSha, List.of("H1"), "H1"));

            long t0 = 1_750_000_000_000L;
            long day = 86_400_000L;
            var camp = fullSvc.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                    "Holdout Auto Closure", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                    t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 2, 5, Map.of(), 3600, null, null, false,
                    profile.activeVersionId(), "H1", List.of("InpFast"), null, null, "AUTO"), "admin");

            String art = "InpFast=8\n";
            store.savePendingDispatch(new AlphaRsiDtos.PendingDispatchRecord(
                    "job_ho_src", camp.campaignId(), null,
                    Map.of("title", "Holdout candidate"), "-InpFast=10\n+InpFast=8",
                    Map.of("InpFast", 8), art, "", null, 0, t0,
                    camp.strategyVersionId(), camp.manifestSha256(), AlphaRsiPolicyGuard.sha256Hex(art)));
            var passRec = fullSvc.ingestTesterReceiptAndAdvance(
                    camp.campaignId(),
                    new AlphaRsiDtos.TesterReceiptRequest(
                            "job_ho_src", null, null, AlphaRsiPolicyGuard.sha256Hex(art), coreSha, "1".repeat(64),
                            true, "", 2, 120, 20.0, 15.0, 0.75, 10.0, 1.35, 1.8, 1.6, false,
                            1.8, 1.55, 1.0, List.of(0.6, 0.0, 0.5, 0.1, 0.6, 0.0, 0.5, 0.1, 0.6, 0.0),
                            0.2, false, null),
                    "mt5-tester-agent");
            var savedTrial = passRec.trial();

            var promo = store.findPromotionByTrialId(savedTrial.trialId());
            assertNotNull(promo);

            // 1. Passing HOLDOUT archive auto-transitions OOS_REQUESTED -> OOS_PASS (never skips DEMO_OBSERVE)
            var slotPass = promoSvc.registerHoldoutSlot(new AlphaRsiDtos.CreateHoldoutSlotRequest(
                    "XAUUSD", t0 + 25 * day, t0 + 40 * day, "9".repeat(64)));
            promoSvc.consumeHoldoutSlot(slotPass.holdoutSlotId(), promo.promotionId());
            assertEquals("OOS_REQUESTED", store.getPromotion(promo.promotionId()).stage());

            var passArchive = new com.quant.alpharsix.backtest.admin.Mt5BacktestService.ArchiveSummary();
            passArchive.archiveId = "arch_ho_pass";
            passArchive.symbol = "XAUUSD";
            passArchive.timeframe = "H1";
            passArchive.contentSha256 = "a".repeat(64);
            passArchive.metrics = new com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.BacktestMetrics(
                    10000, 1200, 2600, -1400, 1.85, 25.0, 2.1, 1.6, 400, 4.0, 450, 4.5,
                    48, 28, 20, 58.3, 92.8, -70.0, 1.32, 300, -120, 5, 3, -1.2, 0.91);
            when(mockMt5.getArchiveSummary("arch_ho_pass")).thenReturn(passArchive);

            bus.publish("MT5_BT_STATUS", Map.of(
                    "jobId", "mt5ho_1", "jobType", "ALPHA_RSI_HOLDOUT", "status", "COMPLETED",
                    "promotionId", promo.promotionId(), "archiveId", "arch_ho_pass"));

            var afterPass = store.getPromotion(promo.promotionId());
            assertEquals("OOS_PASS", afterPass.stage());
            assertEquals(Boolean.TRUE, afterPass.holdoutPass());
            assertEquals("a".repeat(64), afterPass.holdoutSummary().get("holdoutReportSha256"));

            // 2. Failing HOLDOUT archive auto-transitions OOS_REQUESTED -> OOS_FAILED
            store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                    "promo_ho_fail", savedTrial.trialId(), profile.profileId(), "XAUUSD", "OOS_REQUESTED",
                    "prereg_f", null, Map.of(), null, null, 0, null, "req", null, null, t0, t0, null, null,
                    camp.strategyVersionId()));
            var failArchive = new com.quant.alpharsix.backtest.admin.Mt5BacktestService.ArchiveSummary();
            failArchive.archiveId = "arch_ho_fail";
            failArchive.symbol = "XAUUSD";
            failArchive.timeframe = "H1";
            failArchive.contentSha256 = "b".repeat(64);
            failArchive.metrics = new com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.BacktestMetrics(
                    10000, -250, 800, -1050, 0.76, -5.2, -0.5, -0.8, 500, 5.0, 550, 5.5,
                    48, 18, 30, 37.5, 44.4, -35.0, 1.27, 150, -110, 3, 6, 0.2, -0.4);
            when(mockMt5.getArchiveSummary("arch_ho_fail")).thenReturn(failArchive);

            bus.publish("MT5_BT_STATUS", Map.of(
                    "jobId", "mt5ho_2", "jobType", "ALPHA_RSI_HOLDOUT", "status", "COMPLETED",
                    "promotionId", "promo_ho_fail", "archiveId", "arch_ho_fail"));
            assertEquals("OOS_FAILED", store.getPromotion("promo_ho_fail").stage());
            assertEquals(Boolean.FALSE, store.getPromotion("promo_ho_fail").holdoutPass());

            // 3. DEMO snapshot import auto-updates demoTradesCount and triggers drift evaluation (+ auto-retrain on decay)
            promoSvc.transitionCandidate(promo.promotionId(), new AlphaRsiDtos.TransitionCandidateRequest(
                    "DEMO_OBSERVE", null, null, null, "DEMO_ACC_99", 0, null, "start demo", null, null, t0), "admin");

            StringBuilder demoCsv = new StringBuilder(
                    "schema_version,run_mode,source_ref_id,signal_uid,deal_ticket,magic_number,symbol,direction,signal_action,open_time_utc_ms,session_bucket,hour_utc,weekday_utc,r_multiple,expected_slippage_pips\n");
            for (int i = 0; i < 12; i++) {
                demoCsv.append("v1,DEMO,DEMO_ACC_99,dm_auto_").append(i).append(",").append(i).append(",888,XAUUSD,BUY,EXECUTED,")
                        .append(t0 + i * 60_000L).append(",NY_OVERLAP,14,2,-0.85,0.6\n");
            }
            fullSvc.importSnapshots(new AlphaRsiDtos.ImportSnapshotsRequest(
                    "DEMO", "LIVE_OBS", "DEMO_ACC_99", profile.profileId(), "CSV", demoCsv.toString()));

            assertEquals(12, store.getPromotion(promo.promotionId()).demoTradesCount());
            var drifts = promoSvc.listDriftSnapshots(promo.promotionId(), 5);
            assertFalse(drifts.isEmpty(), "DEMO import must automatically evaluate and persist drift snapshot");
            assertEquals("RETIRE_SUGGESTED", drifts.get(0).driftState());
            assertTrue(store.listCampaigns().stream()
                    .anyMatch(c -> "CREATED".equals(c.status()) && c.campaignName().startsWith("[Auto-Retrain]")));
        } finally {
            orch.shutdownOrchestrator();
            bus.close();
        }
    }
}
