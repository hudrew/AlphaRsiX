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
    }

    @Test
    void shouldSaveEaProfileAndPersistHardenedHarnessConfig() {
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "MyGoldBreakoutEA", "XAUUSD", 202601L, "D:/MT5/Experts/MyGoldBreakoutEA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.1, "max", 0.5, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.35"));
        assertEquals(64, profile.coreManifestSha256().length());
        assertEquals(1, service.listProfiles().size());

        // Core/ files must never be allowed in evolvableSlots; path traversal & invalid bounds must be rejected
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "BadSlotEA", "XAUUSD", 1L, "EA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Core/AlphaRsiMain.mq5"),
                Map.of(), "")));
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "BadPathEA", "XAUUSD", 1L, "../escape.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of(), "")));
        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "BadBoundEA", "XAUUSD", 1L, "EA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpX", Map.of("min", 10, "max", 5)), "")));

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
                null, "XauBreakoutEA", "XAUUSD", 1001L, "D:/MT5/Experts/XauBreakoutEA.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.10, "max", 0.50, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.30\n"));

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
        assertEquals("RUNNING", camp.status());
        assertEquals(3600, camp.embargoSec());
        assertEquals(1, service.getHealth().runningCampaigns());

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
