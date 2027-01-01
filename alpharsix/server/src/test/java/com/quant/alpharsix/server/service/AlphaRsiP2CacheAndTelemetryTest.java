package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for Doc 24 §4 P2:
 * 1. Exact full-identity experiment fingerprint cache (hit reuse, ledger N discipline, invalidation on change, HOLDOUT never cached).
 * 2. Receipt stageTimingsMs telemetry persistence and accurate TrialRecord.durationMs capture.
 */
class AlphaRsiP2CacheAndTelemetryTest {

    private static AlphaRsiDtos.CampaignRecord sampleCampaign(
            String campId,
            String versionId,
            String datasetRole,
            String timeframe,
            String datasetSha,
            String policySha,
            long trainEndUtcMs) {
        long now = System.currentTimeMillis();
        return new AlphaRsiDtos.CampaignRecord(
                campId, "P2 Cache Test " + campId, "ea_p2", null, "XAUUSD.s", "L1_SET", datasetRole,
                1796083200000L, trainEndUtcMs, 1797724800000L, 1798416000000L,
                86400, 1, Map.of(), Map.of(), 4, 1, 1, 0L, null, null, "RUNNING", null,
                "admin", now, now, datasetSha, null, null,
                versionId, Map.of("versionId", versionId),
                "m".repeat(64), "b".repeat(64), "s".repeat(64), policySha, false,
                timeframe, List.of("InpFastPeriod"), null, "AUTO");
    }

    private static AlphaRsiDtos.TrialRecord verifiedMt5Trial(
            String trialId, String campId, String versionId, String artifactSha, long durationMs) {
        return new AlphaRsiDtos.TrialRecord(
                trialId, campId, 1, 1, null,
                Map.of("title", "Verified MT5 Trial"), "L1_SET", "-InpFastPeriod=10\n+InpFastPeriod=8",
                artifactSha, "r".repeat(64), true,
                Map.of("passed", true, "core_manifest_sha256", "c".repeat(64)),
                "APPROVED", "ok", true, 0, "mt5rsi_real_job_1",
                Map.of("expectancy", 0.42), Map.of("trades", 130, "pf", 1.45, "expectancy", 0.31),
                Map.of("pf", 1.28, "expectancy", 0.22), Map.of("center_fitness", 1.1),
                Map.of("passed", true), 1.25, 0.94, "PASSED", null, null,
                "t".repeat(64), 300, durationMs, System.currentTimeMillis(),
                Map.of("InpFastPeriod", 8), "InpFastPeriod=8\n", null,
                versionId, "m".repeat(64));
    }

    @SuppressWarnings("unchecked")
    private static AlphaRsiStore inMemoryStore() {
        return new AlphaRsiStore((ObjectProvider<JdbcClient>) mock(ObjectProvider.class));
    }

    @Test
    void experimentFingerprintCacheHitsOnExactIdentityAndInvalidatesOnAnyChange() {
        AlphaRsiStore store = inMemoryStore();
        CampaignCandidatePlanner planner = new CampaignCandidatePlanner(store, null);

        String verId = "ver_p2_1";
        String artSha = "a".repeat(64);
        String dsSha = "d".repeat(64);
        String polSha = "p".repeat(64);

        AlphaRsiDtos.CampaignRecord c1 = sampleCampaign("camp_1", verId, "TRAIN_VALID", "M15", dsSha, polSha, 1797552000000L);
        store.upsertCampaign(c1);
        AlphaRsiDtos.TrialRecord verified = verifiedMt5Trial("trl_verified_1", "camp_1", verId, artSha, 36_400L);
        store.appendTrial(verified);

        // Exact sibling campaign (identical version, manifest, timeframe, window, dataset, policy) -> CACHE HIT
        AlphaRsiDtos.CampaignRecord cExact = sampleCampaign("camp_2", verId, "TRAIN_VALID", "M15", dsSha, polSha, 1797552000000L);
        AlphaRsiDtos.TrialRecord hit = planner.findVerifiedCachedTrial(cExact, List.of(), artSha);
        assertNotNull(hit, "Exact experiment identity must hit verified MT5 cache");
        assertEquals("trl_verified_1", hit.trialId());

        // Policy changed -> MUST invalidate
        AlphaRsiDtos.CampaignRecord cDiffPolicy = sampleCampaign("camp_3", verId, "TRAIN_VALID", "M15", dsSha, "9".repeat(64), 1797552000000L);
        assertNull(planner.findVerifiedCachedTrial(cDiffPolicy, List.of(), artSha), "Policy change must invalidate cache");

        // Timeframe changed -> MUST invalidate
        AlphaRsiDtos.CampaignRecord cDiffTf = sampleCampaign("camp_4", verId, "TRAIN_VALID", "H1", dsSha, polSha, 1797552000000L);
        assertNull(planner.findVerifiedCachedTrial(cDiffTf, List.of(), artSha), "Timeframe change must invalidate cache");

        // Train window changed -> MUST invalidate
        AlphaRsiDtos.CampaignRecord cDiffWindow = sampleCampaign("camp_5", verId, "TRAIN_VALID", "M15", dsSha, polSha, 1797465600000L);
        assertNull(planner.findVerifiedCachedTrial(cDiffWindow, List.of(), artSha), "Window change must invalidate cache");

        // Dataset version changed -> MUST invalidate
        AlphaRsiDtos.CampaignRecord cDiffData = sampleCampaign("camp_6", verId, "TRAIN_VALID", "M15", "8".repeat(64), polSha, 1797552000000L);
        assertNull(planner.findVerifiedCachedTrial(cDiffData, List.of(), artSha), "Dataset change must invalidate cache");

        // HOLDOUT role -> MUST NEVER hit cache
        AlphaRsiDtos.CampaignRecord cHoldout = sampleCampaign("camp_7", verId, "HOLDOUT", "M15", dsSha, polSha, 1797552000000L);
        assertNull(planner.findVerifiedCachedTrial(cHoldout, List.of(), artSha), "HOLDOUT must never reuse cache");
    }

    @Test
    void receiptPersistsStageTimingsMsAndUsesTotalJobMsAsTrialDuration() {
        AlphaRsiStore store = inMemoryStore();
        AlpharsixServerProperties props = new AlpharsixServerProperties();
        props.setRsiAgentUrl("http://127.0.0.1:19999");
        AlpharsixPortalContext portal = mock(AlpharsixPortalContext.class);
        when(portal.getMt5BacktestService()).thenReturn(mock(Mt5BacktestService.class));
        AlphaRsiService service = new AlphaRsiService(store, props, portal, RestClient.builder().build());

        String coreSha = "c".repeat(64);
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_p2_timings", "SmaCross", "XAUUSD.s", 24010001L,
                "AlphaRsiX-Tester-SmaCross/AlphaRsiX-Tester-SmaCross.mq5",
                List.of("AlphaRsiX-Tester-SmaCross/AlphaRsiX-Tester-SmaCross.mq5"),
                List.of(), Map.of("InpFastPeriod", Map.of("min", 4, "max", 20, "step", 2)),
                "InpFastPeriod=10\n", "ACTIVE", coreSha, List.of("M15"), "M15"));

        var camp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "P2 Timings Test", profile.profileId(), null, "XAUUSD.s", "L1_SET", "TRAIN_VALID",
                1796083200000L, 1797552000000L, 1797724800000L, 1798416000000L,
                1, 2, Map.of(), 86400, "d".repeat(64), null, false,
                profile.activeVersionId(), "M15", List.of("InpFastPeriod"), null, null, "AUTO"), "admin");

        String artSha = AlphaRsiPolicyGuard.sha256Hex("InpFastPeriod=8\n");
        var resp = service.ingestTesterReceiptAndAdvance(
                camp.campaignId(),
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_p2_1", null, null, artSha, coreSha, "e".repeat(64),
                        true, "", 1, 120, 0.35, 0.28, 1.0, 0.20, 1.32, 1.15, 0.95, false, 1.4, 1.45,
                        null, null, null, false, Map.of("title", "P2 Timing Receipt"), null, null,
                        Map.of("compileMs", 420, "isBacktestMs", 14200, "oosBacktestMs", 19800,
                                "reportParseMs", 35, "totalFunnelMs", 34035, "totalJobMs", 34650)),
                "mt5-tester-agent");

        assertNotNull(resp.trial());
        assertEquals(34_650L, resp.trial().durationMs(), "Trial durationMs must capture real totalJobMs from receipt");
        @SuppressWarnings("unchecked")
        Map<String, Object> timings = (Map<String, Object>) resp.trial().guardrailReport().get("stage_timings_ms");
        assertNotNull(timings, "stage_timings_ms must be persisted in guardrailReport");
        assertEquals(14200, ((Number) timings.get("isBacktestMs")).intValue());
        assertEquals(19800, ((Number) timings.get("oosBacktestMs")).intValue());
    }
}
