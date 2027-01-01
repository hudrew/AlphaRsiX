package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for V13 multi-timeframe, selectable EA parameter subset, and AI AUTO/GUIDED dual-mode workflow.
 */
class AlphaRsiMultiTfParamSubsetTest {

    @TempDir
    Path tempDir;

    private AlphaRsiService service;
    private AlphaRsiStore store;
    private AlpharsixServerProperties props;
    private AlpharsixPortalContext portalCtx;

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
        RestClient client = RestClient.builder().requestFactory(requestFactory).build();
        service = new AlphaRsiService(store, props, portalCtx, client);
    }

    @Test
    void profileAndVersionPersistSupportedTimeframesAndRejectInvalidTimeframe() {
        String coreSha = "a".repeat(64);
        Map<String, Object> bounds = Map.of(
                "InpRsiPeriod", Map.of("min", 8.0, "max", 28.0, "step", 2.0, "integer", true, "group", "signal"),
                "InpSlAtr", Map.of("min", 1.0, "max", 3.5, "step", 0.25, "integer", false, "group", "risk"),
                "InpTpAtr", Map.of("min", 1.5, "max", 5.0, "step", 0.5, "integer", false, "group", "exit")
        );
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_multitf_1", "GoldRsiEA", "XAUUSD", 3001L, "Core/GoldRsi.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                bounds, "InpRsiPeriod=14\nInpSlAtr=1.5\nInpTpAtr=3.0\n",
                "ACTIVE", coreSha, List.of("m5", "M15", "h1"), "h1"));

        assertEquals(List.of("M5", "M15", "H1"), profile.supportedTimeframes());
        assertEquals("H1", profile.defaultTimeframe());

        var activeVersion = store.getStrategyVersion(profile.activeVersionId());
        assertNotNull(activeVersion);
        assertEquals(List.of("M5", "M15", "H1"), activeVersion.supportedTimeframes());
        assertEquals("H1", activeVersion.defaultTimeframe());

        assertThrows(BizException.class, () -> service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_bad_tf", "BadTfEA", "XAUUSD", 3002L, "Core/GoldRsi.mq5",
                List.of(), List.of(), bounds, "InpRsiPeriod=14\n",
                "ACTIVE", coreSha, List.of("M7"), "M7")));
    }

    @Test
    void campaignFreezesTargetParamSubsetOverridesAndIsolatesSiblingTimeframes() {
        String coreSha = "b".repeat(64);
        Map<String, Object> bounds = Map.of(
                "InpRsiPeriod", Map.of("min", 8.0, "max", 28.0, "step", 2.0, "integer", true),
                "InpSlAtr", Map.of("min", 1.0, "max", 3.5, "step", 0.25, "integer", false),
                "InpTpAtr", Map.of("min", 1.5, "max", 5.0, "step", 0.5, "integer", false)
        );
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_subset_1", "GoldSubsetEA", "XAUUSD", 3010L, "Core/GoldRsi.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                bounds, "InpRsiPeriod=14\nInpSlAtr=1.5\nInpTpAtr=3.0\n",
                "ACTIVE", coreSha, List.of("M5", "H1"), "M15"));
        var version = store.getStrategyVersion(profile.activeVersionId());
        assertNotNull(version);

        long t0 = 1_750_000_000_000L;
        long day = 86_400_000L;
        var campH1 = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Subset H1", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                "c".repeat(64), null, false, version.versionId(),
                "H1",
                List.of("InpRsiPeriod"),
                Map.of("InpRsiPeriod", Map.of("min", 10.0, "max", 22.0, "step", 2.0, "integer", true)),
                "Focus RSI length on H1 trend continuation",
                "GUIDED"), "admin");

        assertEquals("H1", campH1.timeframe());
        assertEquals("GUIDED", campH1.researchMode());
        assertEquals(List.of("InpRsiPeriod"), campH1.targetParamKeys());
        assertEquals("Focus RSI length on H1 trend continuation", campH1.researchPrompt());
        assertNotEquals(version.searchSpaceSha256(), campH1.searchSpaceSha256(),
                "Narrowed targetParamKeys + override must change frozen searchSpaceSha256");

        @SuppressWarnings("unchecked")
        Map<String, Object> frozenBounds = (Map<String, Object>) campH1.frozenProfileSnapshot().get("paramBounds");
        assertNotNull(frozenBounds);
        assertEquals(1, frozenBounds.size());
        assertTrue(frozenBounds.containsKey("InpRsiPeriod"));
        assertFalse(frozenBounds.containsKey("InpSlAtr"));
        @SuppressWarnings("unchecked")
        Map<String, Object> rsiBound = (Map<String, Object>) frozenBounds.get("InpRsiPeriod");
        assertEquals(22.0, ((Number) rsiBound.get("max")).doubleValue(), 1e-9);

        // Undeclared target parameter key must fail closed
        assertThrows(BizException.class, () -> service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Bad Param", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                "c".repeat(64), null, false, version.versionId(),
                "H1", List.of("NotDeclaredParam"), null, null, "AUTO"), "admin"));

        // Invalid timeframe or researchMode must fail closed
        assertThrows(BizException.class, () -> service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Bad TF", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                "c".repeat(64), null, false, version.versionId(),
                "M7", null, null, null, "AUTO"), "admin"));
        assertThrows(BizException.class, () -> service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Bad Mode", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                "c".repeat(64), null, false, version.versionId(),
                "M5", null, null, null, "FREEFORM"), "admin"));

        // Sibling history isolation across timeframes (H1 vs M5)
        var campM5 = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Subset M5", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600,
                "c".repeat(64), null, false, version.versionId(),
                "M5", List.of("InpRsiPeriod"),
                Map.of("InpRsiPeriod", Map.of("min", 10.0, "max", 22.0, "step", 2.0, "integer", true)),
                null, "AUTO"), "admin");

        store.appendTrial(new AlphaRsiDtos.TrialRecord(
                "trl_h1_only", campH1.campaignId(), 1, 1, null, Map.of(), "L1_SET", "+InpRsiPeriod=16",
                "d".repeat(64), null, true, Map.of(), "APPROVED", "ok", true, 0, "job_h1_1",
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of("passed", true), 1.4, 1.0,
                "PASSED", null, null, null, 0, 1L, t0, Map.of("InpRsiPeriod", 16),
                "InpRsiPeriod=16\n", "", version.versionId(), version.manifestSha256()));

        var mockSidecar = mock(AlphaRsiSidecarClient.class);
        var guard = new AlphaRsiPolicyGuard(store, props, portalCtx, mockSidecar);
        var orch = new AlphaRsiCampaignOrchestrator(store, portalCtx, mockSidecar, (SseEventGateway) null, guard);
        try {
            var m5History = orch.collectCompatibleVersionHistory(campM5, List.of(), 10);
            assertTrue(m5History.isEmpty(), "M5 campaign must NOT mix trial history from H1 campaign");
        } finally {
            orch.shutdownOrchestrator();
        }
    }

    @Test
    void aiDiagnosisPersistsGuidedModePromptTimeframeAndAutoLoadsProfileParams() {
        service.importSyntheticFixture();
        String coreSha = "e".repeat(64);
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                "ea_diag_1", "GoldDiagEA", "XAUUSD", 3020L, "Core/GoldDiag.mq5",
                List.of(), List.of(),
                Map.of(
                        "InpSlAtr", Map.of("min", 1.0, "max", 3.0, "step", 0.25),
                        "InpTpAtr", Map.of("min", 1.5, "max", 4.5, "step", 0.5)
                ),
                "InpSlAtr=1.5\nInpTpAtr=3.0\n", "ACTIVE", coreSha, List.of("M15", "H1"), "M15"));

        var autoDiag = service.runAiDiagnosis(new AlphaRsiDtos.AiDiagnoseRequest(
                "XAUUSD", "ALL", null, "EXECUTED", null, null,
                "session_bucket", "atr_pct_rank_60m", "auto", null,
                profile.profileId(), "M15", "AUTO", null, null), "admin");
        var guidedDiag = service.runAiDiagnosis(new AlphaRsiDtos.AiDiagnoseRequest(
                "XAUUSD", "ALL", null, "EXECUTED", null, null,
                "session_bucket", "atr_pct_rank_60m", "auto", null,
                profile.profileId(), "M15", "GUIDED",
                "Check InpSlAtr and InpTpAtr drawdown during Asia session", null), "admin");

        assertEquals("AUTO", autoDiag.researchMode());
        assertEquals("GUIDED", guidedDiag.researchMode());
        assertEquals("M15", guidedDiag.timeframe());
        assertEquals(profile.profileId(), guidedDiag.profileId());
        assertEquals("Check InpSlAtr and InpTpAtr drawdown during Asia session", guidedDiag.userPrompt());
        assertNotEquals(autoDiag.inputStatsSha256(), guidedDiag.inputStatsSha256());
        assertFalse(guidedDiag.hypotheses().isEmpty());
        String firstProposed = String.valueOf(guidedDiag.hypotheses().get(0).getOrDefault("proposed_change", ""));
        assertTrue(firstProposed.contains("InpSlAtr") || firstProposed.contains("InpTpAtr"),
                "Guided fallback hypothesis should reference profile EA parameters");
    }
}
