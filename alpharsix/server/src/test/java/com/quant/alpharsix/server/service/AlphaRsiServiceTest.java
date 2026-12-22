package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AlphaRsiServiceTest {

    private AlphaRsiService service;
    private AlphaRsiStore store;

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> emptyJdbc = mock(ObjectProvider.class);
        when(emptyJdbc.getIfAvailable()).thenReturn(null);
        store = new AlphaRsiStore(emptyJdbc);

        AlpharsixServerProperties props = new AlpharsixServerProperties();
        props.setRsiAgentUrl(UriComponentsBuilder.newInstance()
                .scheme("http").host("127.0.0.1").port(19999).toUriString());

        AlpharsixPortalContext portalCtx = mock(AlpharsixPortalContext.class);
        RestClient client = RestClient.create();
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
    void shouldSaveEaProfileAndUpdateHarnessConfig() {
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "MyGoldBreakoutEA", "XAUUSD", 202601L, "D:/MT5/Experts/MyGoldBreakoutEA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.1, "max", 0.5)), "InpMaxSpreadAtrRatio=0.35"));
        assertEquals(64, profile.coreManifestSha256().length());
        assertEquals(1, service.listProfiles().size());

        var updated = service.updateHarnessConfig(new AlphaRsiDtos.HarnessConfig(
                120, 0.65, 0.55, 1.20, 0.75, 2, 25, 6, 300_000, "deepseek", "deepseek-chat"));
        assertEquals(120, updated.minOosTrades());
        assertEquals("deepseek", service.getHarnessConfig().defaultProvider());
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
                null, "XauBreakoutEA", "XAUUSD", 1001L, "D:/MT5/Experts/XauBreakoutEA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.10, "max", 0.50, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.30\n"));

        long t0 = 1750000000000L;
        // HOLDOUT datasetRole must be physically blocked
        assertThrows(BizException.class, () -> service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "BadCampaign", profile.profileId(), null, "XAUUSD", "L1_SET", "HOLDOUT",
                t0, t0 + 1000, t0 + 1000, t0 + 2000, 4, 5, Map.of()), "admin"));

        var camp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "XAUUSD L1 Sprint", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 1000, t0 + 1000, t0 + 2000, 4, 5, Map.of()), "admin");
        assertEquals("RUNNING", camp.status());
        assertEquals(1, service.getHealth().runningCampaigns());

        // Step 1: rejected by low sample gate
        var rejectedTrial = service.stepCampaign(camp.campaignId(), new AlphaRsiDtos.StepCampaignRequest(
                null, null, "job_1", 40, 0.35, 0.25, 0.75, 0.15, 1.30, 1.0, 0.85, false,
                1.8, 1.45, 0.9, null, null, false, Map.of("note", "low sample")), "admin");
        assertEquals("REJECTED_GATES", rejectedTrial.finalVerdict());
        assertEquals("GATE_MIN_TRADES", rejectedTrial.rejectCode());
        assertTrue(service.listCandidates().isEmpty());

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
    void shouldRejectUnverifiedPromotionAndPreserveEvidenceOnRetirement() {
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                "fixture", "trial", "profile", "XAUUSD", "DEMO_OBSERVE", "prereg", true,
                Map.of("pf", 1.38), "demo", 1L, 20, null, null, null, null, 1L, 1L));

        for (String target : List.of("OOS_REQUESTED", "OOS_PASS", "DEMO_OBSERVE", "APPROVED_EXPORT")) {
            assertThrows(BizException.class, () -> service.transitionCandidate("fixture",
                    new AlphaRsiDtos.TransitionCandidateRequest(target, "new", true, Map.of("pf", 100),
                            "other-demo", 100, "a".repeat(64), "unverified"), "admin"));
        }
        assertEquals("DEMO_OBSERVE", store.getPromotion("fixture").stage());

        var retired = service.transitionCandidate("fixture", new AlphaRsiDtos.TransitionCandidateRequest(
                "RETIRED", "new", false, Map.of(), "other-demo", 0, "a".repeat(64), "retired"), "admin");
        assertEquals("RETIRED", retired.stage());
        assertEquals("prereg", retired.holdoutPreregId());
        assertEquals("demo", retired.demoAccountId());
        assertNull(retired.exportBundleSha256());
    }
}
