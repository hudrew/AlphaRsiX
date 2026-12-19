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

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> emptyJdbc = mock(ObjectProvider.class);
        when(emptyJdbc.getIfAvailable()).thenReturn(null);
        AlphaRsiStore store = new AlphaRsiStore(emptyJdbc);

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
}
