package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.asListOfMaps;

/**
 * α-Rsi 受控策略自进化门面服务。
 * 职责拆分为 4 个高内聚协作者：
 * - {@link AlphaRsiPolicyGuard}: Harness 配置、EA Profile、Core/ SHA-256 与静态审计
 * - {@link AlphaRsiAttributionService}: 特征快照导入、归因热力图、出场诊断、实盘/回测对账与 AI 诊断
 * - {@link AlphaRsiCampaignOrchestrator}: 战役状态机、Dual-Loop 编排、MT5 回执推进与蒙特卡洛风控
 * - {@link AlphaRsiPromotionService}: 6 阶段人工审批晋升、一次性 HOLDOUT 槽位锁、清单防篡改与在线漂移雷达
 */
@Slf4j
@Service
public class AlphaRsiService {

    private final AlphaRsiStore store;
    private final AlpharsixPortalContext portalContext;
    private final AlphaRsiSidecarClient sidecarClient;

    private final AlphaRsiPolicyGuard policyGuard;
    private final AlphaRsiAttributionService attributionService;
    private final AlphaRsiCampaignOrchestrator orchestrator;
    private final AlphaRsiPromotionService promotionService;

    public AlphaRsiService(
            AlphaRsiStore store,
            AlpharsixServerProperties properties,
            AlpharsixPortalContext portalContext,
            RestClient restClient) {
        this(store, properties, portalContext, restClient, (SseEventGateway) null);
    }

    public AlphaRsiService(
            AlphaRsiStore store,
            AlpharsixServerProperties properties,
            AlpharsixPortalContext portalContext,
            RestClient restClient,
            SseEventGateway sseGateway) {
        this.store = store;
        this.portalContext = portalContext;
        this.sidecarClient = new AlphaRsiSidecarClient(properties, restClient);
        this.policyGuard = new AlphaRsiPolicyGuard(store, properties, portalContext, this.sidecarClient);
        this.attributionService = new AlphaRsiAttributionService(store, portalContext, this.sidecarClient, this.policyGuard);
        this.orchestrator = new AlphaRsiCampaignOrchestrator(store, portalContext, this.sidecarClient, sseGateway, this.policyGuard);
        this.promotionService = new AlphaRsiPromotionService(store, portalContext, this.sidecarClient);
    }

    @Autowired
    public AlphaRsiService(
            AlphaRsiStore store,
            AlpharsixPortalContext portalContext,
            AlphaRsiSidecarClient sidecarClient,
            AlphaRsiPolicyGuard policyGuard,
            AlphaRsiAttributionService attributionService,
            AlphaRsiCampaignOrchestrator orchestrator,
            AlphaRsiPromotionService promotionService) {
        this.store = store;
        this.portalContext = portalContext;
        this.sidecarClient = sidecarClient;
        this.policyGuard = policyGuard;
        this.attributionService = attributionService;
        this.orchestrator = orchestrator;
        this.promotionService = promotionService;
    }

    @PreDestroy
    public void shutdownOrchestrator() {
        orchestrator.shutdownOrchestrator();
    }

    public AlphaRsiDtos.AlphaRsiHealth getHealth() {
        return getHealth("ADMIN");
    }

    public AlphaRsiDtos.AlphaRsiHealth getHealth(String currentRole) {
        String normalizedRole = "VIEWER".equalsIgnoreCase(currentRole) ? "VIEWER" : "ADMIN";
        boolean pyOnline = false;
        String pyStatus = "OFFLINE";
        String pyProvider = "";
        String pyModel = "";
        String pyError = null;
        List<Map<String, Object>> configuredProviders = List.of();
        AlphaRsiSidecarClient.HealthProbeResult probe = sidecarClient.probeHealth();
        if (probe.reachable()) {
            Map<String, Object> parsed = probe.payload();
            pyOnline = "UP".equalsIgnoreCase(String.valueOf(parsed.get("status")));
            pyStatus = pyOnline ? "UP" : "DEGRADED";
            pyProvider = String.valueOf(parsed.getOrDefault("activeProvider", ""));
            pyModel = String.valueOf(parsed.getOrDefault("activeModel", ""));
            configuredProviders = asListOfMaps(parsed.get("configuredProviders"));
        } else {
            pyError = probe.error();
        }

        boolean mt5Online = false;
        try {
            var overview = portalContext.getMt5BacktestService().getOverview();
            if (overview != null) {
                mt5Online = Boolean.TRUE.equals(overview.get("agentOnline"));
            }
        } catch (Exception ex) {
            log.debug("Failed to probe MT5 backtest agent overview for α-Rsi health: {}", ex.getMessage());
            mt5Online = false;
        }

        return new AlphaRsiDtos.AlphaRsiHealth(
                pyOnline,
                pyStatus,
                pyProvider,
                pyModel,
                pyError,
                mt5Online,
                store.isDatabaseEnabled() ? "POSTGRES" : "MEMORY",
                store.countSnapshots(),
                store.countProfiles(),
                store.countRunningCampaigns(),
                store.countPendingApprovals(),
                true,
                System.currentTimeMillis(),
                configuredProviders,
                normalizedRole
        );
    }


    // --- Attribution & Diagnostics ---

    public List<AlphaRsiFactorRegistry.FactorSpec> listDimensionlessFactors() {
        return attributionService.listDimensionlessFactors();
    }

    public AlphaRsiDtos.ImportSnapshotsResult importSnapshots(AlphaRsiDtos.ImportSnapshotsRequest req) {
        var res = attributionService.importSnapshots(req);
        if (res.inserted() > 0 && req != null
                && ("DEMO".equalsIgnoreCase(req.runMode()) || "LIVE".equalsIgnoreCase(req.runMode()))) {
            try {
                promotionService.onLiveOrDemoSnapshotsImported(req.runMode());
            } catch (Exception ex) {
                log.warn("Post-import {} drift feedback hook failed: {}", req.runMode(), ex.getMessage());
            }
        }
        return res;
    }

    public AlphaRsiDtos.ImportSnapshotsResult importSyntheticFixture() {
        return attributionService.importSyntheticFixture();
    }

    public AlphaRsiDtos.ImportSnapshotsResult importFromMt5Archive(AlphaRsiDtos.ImportFromMt5ArchiveRequest req) {
        return attributionService.importFromMt5Archive(req);
    }

    public AlphaRsiDtos.AttributionSummary getSummary(
            String symbol, String runMode, Long magicNumber, String signalAction, Long fromUtcMs, Long toUtcMs) {
        return attributionService.getSummary(symbol, runMode, magicNumber, signalAction, fromUtcMs, toUtcMs);
    }

    public AlphaRsiDtos.HeatmapResponse computeHeatmap(AlphaRsiDtos.HeatmapRequest req) {
        return attributionService.computeHeatmap(req);
    }

    public AlphaRsiDtos.ExitDiagnosticsResponse computeExitDiagnostics(AlphaRsiDtos.ExitDiagnosticsRequest req) {
        return attributionService.computeExitDiagnostics(req);
    }

    public AlphaRsiDtos.ReconcileResponse reconcileLiveVsBacktest(AlphaRsiDtos.ReconcileRequest req) {
        return attributionService.reconcileLiveVsBacktest(req);
    }

    public Map<String, Object> runFactorMining(AlphaRsiDtos.FactorMiningRequest req) {
        return attributionService.runFactorMining(req);
    }

    public AlphaRsiDtos.DiagnosisRecord runAiDiagnosis(AlphaRsiDtos.AiDiagnoseRequest req, String actor) {
        return attributionService.runAiDiagnosis(req, actor);
    }

    public List<AlphaRsiDtos.DiagnosisRecord> listDiagnoses(String symbol, int limit) {
        return attributionService.listDiagnoses(symbol, limit);
    }

    public AlphaRsiDtos.BackfillShadowResult backfillShadowOutcomes(AlphaRsiDtos.BackfillShadowRequest req) {
        return attributionService.backfillShadowOutcomes(req);
    }

    // --- Policy Guard & Profiles ---

    public List<AlphaRsiDtos.EaProfileRecord> listProfiles() {
        return policyGuard.listProfiles();
    }

    public AlphaRsiDtos.EaProfileRecord saveProfile(AlphaRsiDtos.EaProfileRequest req) {
        return policyGuard.saveProfile(req);
    }

    public List<AlphaRsiDtos.StrategyVersionRecord> listStrategyVersions(String profileId) {
        return policyGuard.listStrategyVersions(profileId);
    }

    public AlphaRsiDtos.StrategyVersionRecord createStrategyVersion(
            String profileId, AlphaRsiDtos.CreateStrategyVersionRequest req) {
        return policyGuard.createStrategyVersion(profileId, req);
    }

    public AlphaRsiDtos.HarnessConfig getHarnessConfig() {
        return policyGuard.getHarnessConfig();
    }

    public AlphaRsiDtos.HarnessConfig updateHarnessConfig(AlphaRsiDtos.HarnessConfig cfg) {
        return policyGuard.updateHarnessConfig(cfg);
    }

    public AlphaRsiDtos.HarnessConfig reloadHarnessConfigFromDisk() {
        return policyGuard.reloadHarnessConfigFromDisk();
    }

    // --- Campaign Orchestration ---

    public List<AlphaRsiDtos.CampaignRecord> listCampaigns() {
        return orchestrator.listCampaigns();
    }

    public AlphaRsiDtos.CampaignRecord createCampaign(AlphaRsiDtos.CreateCampaignRequest req, String actor) {
        return orchestrator.createCampaign(req, actor);
    }

    public AlphaRsiDtos.CampaignControlResponse startCampaign(String campaignId, String actor) {
        return orchestrator.startCampaign(campaignId, actor);
    }

    public AlphaRsiDtos.CampaignControlResponse stopCampaign(String campaignId, String actor) {
        return orchestrator.stopCampaign(campaignId, actor);
    }

    public AlphaRsiDtos.TesterReceiptResponse ingestTesterReceiptAndAdvance(
            String campaignId, AlphaRsiDtos.TesterReceiptRequest req, String actor) {
        return orchestrator.ingestTesterReceiptAndAdvance(campaignId, req, actor);
    }

    public AlphaRsiDtos.MonteCarloResponse runMonteCarlo(AlphaRsiDtos.MonteCarloRequest req) {
        return orchestrator.runMonteCarlo(req);
    }

    public List<AlphaRsiDtos.TrialRecord> listTrials(String campaignId) {
        return orchestrator.listTrials(campaignId);
    }

    public List<AlphaRsiDtos.EvolutionMemoryRecord> listMemories(String campaignId, int limit) {
        return orchestrator.listMemories(campaignId, limit);
    }

    public AlphaRsiDtos.TrialRecord stepCampaign(
            String campaignId, AlphaRsiDtos.StepCampaignRequest req, String actor) {
        return orchestrator.stepCampaign(campaignId, req, actor);
    }

    // --- Promotion, HOLDOUT Slots & Drift Radar ---

    public List<AlphaRsiDtos.HoldoutSlotRecord> listHoldoutSlots(String symbol) {
        return promotionService.listHoldoutSlots(symbol);
    }

    public AlphaRsiDtos.HoldoutSlotRecord registerHoldoutSlot(AlphaRsiDtos.CreateHoldoutSlotRequest req) {
        return promotionService.registerHoldoutSlot(req);
    }

    public AlphaRsiDtos.HoldoutSlotRecord consumeHoldoutSlot(String slotId, String promotionId) {
        return promotionService.consumeHoldoutSlot(slotId, promotionId);
    }

    public List<AlphaRsiDtos.DriftSnapshotRecord> listDriftSnapshots(String promotionId, int limit) {
        return promotionService.listDriftSnapshots(promotionId, limit);
    }

    public AlphaRsiDtos.DriftSnapshotRecord evaluateAndSaveDrift(AlphaRsiDtos.EvaluateDriftRequest req) {
        return promotionService.evaluateAndSaveDrift(req);
    }

    public List<AlphaRsiDtos.CandidatePromotionRecord> listCandidates() {
        return promotionService.listCandidates();
    }

    public AlphaRsiDtos.CandidatePromotionRecord transitionCandidate(
            String promotionId, AlphaRsiDtos.TransitionCandidateRequest req, String actor) {
        return promotionService.transitionCandidate(promotionId, req, actor);
    }

    public AlphaRsiDtos.ExportBundleManifest buildExportBundleManifest(String promotionId, String actor) {
        return promotionService.buildExportBundleManifest(promotionId, actor);
    }
}
