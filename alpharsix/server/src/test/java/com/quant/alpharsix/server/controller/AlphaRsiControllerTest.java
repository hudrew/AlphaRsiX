package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.web.ApiAuthFilter;
import com.quant.alpharsix.server.framework.web.GlobalExceptionHandler;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import com.quant.alpharsix.server.service.AlphaRsiService;
import com.quant.alpharsix.server.service.AlphaRsiStore;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import com.quant.alpharsix.backtest.admin.ConfigHistoryService;
import com.quant.alpharsix.server.service.ResilientMarketOpsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AlphaRsiControllerTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper json = JsonYamlUtils.jsonMapper();
    private AlphaRsiStore store;
    private AlphaRsiService service;
    private AlpharsixServerProperties props;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> emptyJdbc = mock(ObjectProvider.class);
        when(emptyJdbc.getIfAvailable()).thenReturn(null);
        store = new AlphaRsiStore(emptyJdbc);

        props = new AlpharsixServerProperties();
        props.setEngineConfigPath(tempDir.resolve("alpharsix-engine-default.yaml").toString());
        props.setRsiAgentUrl(UriComponentsBuilder.newInstance()
                .scheme("http").host("127.0.0.1").port(19999).toUriString());
        Path eaRoot = tempDir.resolve("AlphaRsi");
        Files.createDirectories(eaRoot.resolve("Core"));
        Files.writeString(eaRoot.resolve("Core/FeatureExtractor.mqh"), "// core controller fixture\n");
        props.setRsiEaRootDir(eaRoot.toString());

        AlpharsixPortalContext portalCtx = mock(AlpharsixPortalContext.class);
        var httpClient = HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(1))
                .build();
        var rf = new JdkClientHttpRequestFactory(httpClient);
        rf.setReadTimeout(Duration.ofSeconds(2));
        RestClient client = RestClient.builder().requestFactory(rf).build();

        SseEventGateway sse = new SseEventGateway(tools.jackson.databind.json.JsonMapper.builder().build());
        service = new AlphaRsiService(store, props, portalCtx, client, sse);
        mvc = MockMvcBuilders.standaloneSetup(new AlphaRsiController(service, sse))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void healthReflectsViewerAndAdminRole() throws Exception {
        mvc.perform(get("/api/mt5/alpha-rsi/health")
                        .requestAttr(ApiAuthFilter.DASHBOARD_VIEWER_ATTRIBUTE, Boolean.TRUE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentRole", is("VIEWER")))
                .andExpect(jsonPath("$.holdoutIsolated", is(true)));

        mvc.perform(get("/api/mt5/alpha-rsi/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentRole", is("ADMIN")));

        mvc.perform(get("/api/mt5/alpha-rsi/factors"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key", is("session_bucket")));
    }

    @Test
    void monteCarloEndpointReturnsDeterministicDrawdownMetrics() throws Exception {
        String body = json.writeValueAsString(new AlphaRsiDtos.MonteCarloRequest(
                List.of(0.9, -0.5, 1.1, -0.6, 0.8, -0.4, 0.7, -0.5, 1.0, -0.3),
                400, 3, 0.02, 3.0, 1.0, 12.0, 4, 42));
        mvc.perform(post("/api/mt5/alpha-rsi/verification/monte-carlo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.iterations", is(400)))
                .andExpect(jsonPath("$.sampleTrades", is(10)));
    }

    @Test
    void receiptAutoCreatesBacktestPassAndRejectsTamperedExportManifest() throws Exception {
        var profile = service.saveProfile(new AlphaRsiDtos.EaProfileRequest(
                null, "CtrlEA", "XAUUSD", 3001L, "Core/AlphaRsiMain.mq5",
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of("InpMaxSpreadAtrRatio", Map.of("min", 0.1, "max", 0.5, "step", 0.05)),
                "InpMaxSpreadAtrRatio=0.3\n"));
        long t0 = 1750000000000L;
        long day = 86_400_000L;
        var camp = service.createCampaign(new AlphaRsiDtos.CreateCampaignRequest(
                "Ctrl Campaign", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                t0, t0 + 10 * day, t0 + 11 * day, t0 + 20 * day, 4, 5, Map.of(), 3600), "admin");

        String receiptJson = json.writeValueAsString(new AlphaRsiDtos.TesterReceiptRequest(
                "ctrl_job_1", null, null, "a".repeat(64), profile.coreManifestSha256(), "b".repeat(64),
                true, "", 4, 150, 0.40, 0.30, 0.75, 0.22, 1.38, 1.25, 0.95, false,
                2.0, 1.55, 0.9, List.of(0.8, -0.4, 0.9, -0.3, 0.7, -0.2, 0.6, -0.3, 0.5, 0.4),
                0.2, false, Map.of("note", "ok")));

        mvc.perform(post("/api/mt5/alpha-rsi/campaigns/{id}/receipt", camp.campaignId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(receiptJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trial.finalVerdict", is("PASSED")));

        // Duplicate jobId is idempotent
        mvc.perform(post("/api/mt5/alpha-rsi/campaigns/{id}/receipt", camp.campaignId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(receiptJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.autoAdvancedNextGen", is(false)));

        // Tampered manifest JSON returns 409 CONFLICT
        var promo = service.listCandidates().get(0);
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                promo.promotionId(), promo.trialId(), promo.profileId(), promo.symbol(), "APPROVED_EXPORT",
                "prereg_ctrl", true, Map.of("pf", 1.4), "demo_ctrl", 1L, 40, "f".repeat(64),
                "approved", "admin", 2L, 1L, 2L, null, "{\"tampered\":true}"));

        mvc.perform(get("/api/mt5/alpha-rsi/candidates/{id}/export-manifest", promo.promotionId()))
                .andExpect(status().isConflict());
    }

    @Test
    void systemControllerRollbackReloadsAlphaRsiHarnessFromDisk() throws Exception {
        AlpharsixPortalContext portalCtx = mock(AlpharsixPortalContext.class);
        ConfigHistoryService historySvc = mock(ConfigHistoryService.class);
        when(portalCtx.getConfigHistoryService()).thenReturn(historySvc);
        when(historySvc.rollback("snap_harness_1")).thenReturn(Map.of(
                "configKey", "alpha_rsi_harness",
                "snapshotId", "snap_harness_1",
                "rolledBack", true
        ));

        AlphaRsiService mockRsi = mock(AlphaRsiService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<AlphaRsiService> rsiProvider = mock(ObjectProvider.class);
        doAnswer(inv -> {
            java.util.function.Consumer<AlphaRsiService> c = inv.getArgument(0);
            c.accept(mockRsi);
            return null;
        }).when(rsiProvider).ifAvailable(any());

        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> jdbcProvider = mock(ObjectProvider.class);
        SystemController sysCtrl = new SystemController(
                portalCtx, mock(ResilientMarketOpsService.class), jdbcProvider, rsiProvider);

        MockMvc sysMvc = MockMvcBuilders.standaloneSetup(sysCtrl)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        sysMvc.perform(post("/api/system/config-history/rollback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"snapshotId\":\"snap_harness_1\"}"))
                .andExpect(status().isOk());

        verify(mockRsi, times(1)).reloadHarnessConfigFromDisk();
    }
}
