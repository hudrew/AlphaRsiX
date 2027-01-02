package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.*;

@Slf4j
@Service
public class AlphaRsiCampaignOrchestrator {

    private final AlphaRsiStore store;
    private final AlpharsixPortalContext portalContext;
    private final AlphaRsiSidecarClient sidecarClient;
    private final SseEventGateway sseGateway;
    private final AlphaRsiPolicyGuard policyGuard;
    private final AlphaRsiSnapshotImporter snapshotImporter;
    private final CampaignMetricsEvaluator metricsEvaluator;
    private final CampaignCandidatePlanner candidatePlanner;
    private final CampaignReceiptHandler receiptHandler;
    private final CampaignExecutionCoordinator executionCoordinator;

    private final Map<String, java.util.concurrent.atomic.AtomicBoolean> campaignStopFlags =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Object> campaignLocks = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<String> activeOrchestrations = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicInteger orchestratorThreadSeq = new AtomicInteger(1);
    private final ExecutorService campaignExecutor = Executors.newFixedThreadPool(2, runnable -> {
        Thread t = new Thread(runnable, "alpha-rsi-orchestrator-" + orchestratorThreadSeq.getAndIncrement());
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public AlphaRsiCampaignOrchestrator(
            AlphaRsiStore store,
            AlpharsixPortalContext portalContext,
            AlphaRsiSidecarClient sidecarClient,
            ObjectProvider<SseEventGateway> sseGatewayProvider,
            AlphaRsiPolicyGuard policyGuard) {
        this(store, portalContext, sidecarClient,
                sseGatewayProvider != null ? sseGatewayProvider.getIfAvailable() : null, policyGuard);
    }

    public AlphaRsiCampaignOrchestrator(
            AlphaRsiStore store,
            AlpharsixPortalContext portalContext,
            AlphaRsiSidecarClient sidecarClient,
            SseEventGateway sseGateway,
            AlphaRsiPolicyGuard policyGuard) {
        this.store = store;
        this.portalContext = portalContext;
        this.sidecarClient = sidecarClient;
        this.sseGateway = sseGateway;
        this.policyGuard = policyGuard;
        this.snapshotImporter = new AlphaRsiSnapshotImporter(store, portalContext, policyGuard);
        this.metricsEvaluator = new CampaignMetricsEvaluator(store, sidecarClient);
        this.candidatePlanner = new CampaignCandidatePlanner(store, sidecarClient);
        this.receiptHandler = new CampaignReceiptHandler(
                store, sidecarClient, policyGuard, this.snapshotImporter, this.metricsEvaluator);
        this.executionCoordinator = new CampaignExecutionCoordinator(
                store, portalContext, sidecarClient, policyGuard, this.candidatePlanner);
        if (portalContext != null && portalContext.getEventBus() != null) {
            portalContext.getEventBus().addPublishListener((eventType, payload) -> {
                if (!"MT5_BT_STATUS".equals(eventType) || payload == null) {
                    return;
                }
                if (!"ALPHA_RSI_EVOLUTION".equals(String.valueOf(payload.getOrDefault("jobType", "")))) {
                    return;
                }
                String jobStatus = String.valueOf(payload.getOrDefault("status", "")).toUpperCase(Locale.ROOT);
                if (!"FAILED".equals(jobStatus) && !"CANCELLED".equals(jobStatus)) {
                    return;
                }
                String cid = String.valueOf(payload.getOrDefault("campaignId", "")).trim();
                String jid = String.valueOf(payload.getOrDefault("jobId", "")).trim();
                String err = payload.get("error") != null ? String.valueOf(payload.get("error")) : "";
                if (!cid.isEmpty() && !jid.isEmpty()) {
                    handleMt5EvolutionJobTerminal(cid, jid, jobStatus, err);
                }
            });
        }
    }

    void handleMt5EvolutionJobTerminal(String campaignId, String jobId, String jobStatus, String errorMessage) {
        if (campaignId == null || campaignId.isBlank() || jobId == null || jobId.isBlank()) {
            return;
        }
        String targetStatus = null;
        String reason = null;
        long now = System.currentTimeMillis();
        Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
        synchronized (lock) {
            AlphaRsiDtos.CampaignRecord latest = store.getCampaign(campaignId);
            if (latest == null || !"RUNNING".equals(latest.status())) {
                return;
            }
            if (!jobId.equals(latest.activeMt5JobId())) {
                return;
            }
            if (store.findTrialByMt5JobId(campaignId, jobId) != null) {
                return;
            }
            targetStatus = "CANCELLED".equalsIgnoreCase(jobStatus) ? "STOPPED" : "FAILED";
            String detail = (errorMessage != null && !errorMessage.isBlank())
                    ? errorMessage.replaceAll("[\\r\\n]+", " ")
                    : ("MT5 任务终态: " + jobStatus);
            if (detail.length() > 260) {
                detail = detail.substring(0, 260) + "...";
            }
            reason = "MT5 回测任务 " + jobId + " " + ("CANCELLED".equalsIgnoreCase(jobStatus) ? "已取消" : "执行失败")
                    + ": " + detail;
            store.upsertCampaign(latest.withRuntimeState(
                    latest.currentGeneration(), latest.totalTrialsN(), latest.tokenUsageTotal(),
                    latest.bestTrialId(), latest.bestFitnessScore(), targetStatus, reason, now, null
            ));
            cleanupCampaignMemoryState(campaignId);
        }
        broadcastCampaignState(campaignId, targetStatus, reason, now);
    }

    @PostConstruct
    public void reconcileStaleRunningCampaigns() {
        long now = System.currentTimeMillis();
        int recovered = 0;
        for (AlphaRsiDtos.CampaignRecord c : store.listCampaigns()) {
            if (!"RUNNING".equals(c.status())) {
                continue;
            }
            if (activeOrchestrations.contains(c.campaignId())) {
                continue;
            }
            // If an active MT5 job was recorded, keep RUNNING only if MT5 BacktestService still tracks it as active
            boolean jobStillTracked = false;
            if (c.activeMt5JobId() != null && !c.activeMt5JobId().isBlank()
                    && portalContext != null && portalContext.getMt5BacktestService() != null) {
                try {
                    var job = portalContext.getMt5BacktestService().getJob(c.activeMt5JobId());
                    jobStillTracked = job != null && ("QUEUED".equals(job.status) || "RUNNING".equals(job.status));
                } catch (Exception ex) {
                    log.debug("Failed to reconcile MT5 job {} for campaign {}: {}",
                            c.activeMt5JobId(), c.campaignId(), ex.getMessage());
                    jobStillTracked = false;
                }
            }
            if (!jobStillTracked) {
                String reason = "服务重启后检测到未完成的悬空运行态，已自动安全暂停（可手动重启继续迭代）";
                store.upsertCampaign(c.withRuntimeState(
                        c.currentGeneration(), c.totalTrialsN(), c.tokenUsageTotal(),
                        c.bestTrialId(), c.bestFitnessScore(), "STOPPED", reason, now, null
                ));
                recovered++;
            }
        }
        if (recovered > 0) {
            log.info("Recovered {} stale RUNNING α-Rsi campaign(s) on startup into STOPPED state", recovered);
        }
    }

    @PreDestroy
    public void shutdownOrchestrator() {
        campaignStopFlags.values().forEach(flag -> flag.set(true));
        campaignExecutor.shutdownNow();
    }

    private void cleanupCampaignMemoryState(String campaignId) {
        campaignStopFlags.remove(campaignId);
        campaignLocks.remove(campaignId);
    }

    public List<AlphaRsiDtos.CampaignRecord> listCampaigns() {
        return store.listCampaigns();
    }

    private void broadcastCampaignState(String campaignId, String status, String message, long updatedAtUtcMs) {
        if (sseGateway == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("campaignId", campaignId);
        payload.put("status", status);
        payload.put("message", message);
        payload.put("updatedAtUtcMs", updatedAtUtcMs);
        sseGateway.broadcast(new SseEventGateway.PortalEvent("ALPHA_RSI_CAMPAIGN_STATE", payload));
    }

    private void broadcastTrialEvaluated(String campaignId, AlphaRsiDtos.TesterReceiptResponse res) {
        if (sseGateway == null || res == null || res.trial() == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("campaignId", campaignId);
        payload.put("trialId", res.trial().trialId());
        payload.put("generation", res.trial().generation());
        payload.put("finalVerdict", res.trial().finalVerdict());
        payload.put("fitnessScore", res.trial().fitnessScore());
        payload.put("campaignStatus", res.campaignStatus());
        payload.put("autoAdvancedNextGen", res.autoAdvancedNextGen());
        sseGateway.broadcast(new SseEventGateway.PortalEvent("ALPHA_RSI_TRIAL_EVALUATED", payload));
    }

    public AlphaRsiDtos.CampaignControlResponse startCampaign(String campaignId, String actor) {
        Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
        synchronized (lock) {
            AlphaRsiDtos.CampaignRecord c = store.getCampaign(campaignId);
            if (c == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "未找到进化战役: " + campaignId);
            }
            if ("COMPLETED".equals(c.status())) {
                throw new BizException(ErrorCode.BAD_REQUEST, "战役已完成，请创建新战役。");
            }
            if (activeOrchestrations.contains(campaignId)) {
                throw new BizException(ErrorCode.CONFLICT, "战役已在编排执行中，请勿重复启动: " + campaignId);
            }
            if ("RUNNING".equals(c.status()) && c.stopReason() != null && c.stopReason().contains("Job=")) {
                throw new BizException(ErrorCode.CONFLICT, "战役已处于运行态且存在未完成 MT5 回测作业，请等待回执或先中止: " + campaignId);
            }
            long now = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean stopFlag =
                    campaignStopFlags.computeIfAbsent(campaignId, k -> new java.util.concurrent.atomic.AtomicBoolean(false));
            stopFlag.set(false);
            AlphaRsiDtos.CampaignRecord updated = c.withRuntimeState(
                    c.currentGeneration(), c.totalTrialsN(), c.tokenUsageTotal(),
                    c.bestTrialId(), c.bestFitnessScore(), "RUNNING", null, now, null
            );
            store.upsertCampaign(updated);
            activeOrchestrations.add(campaignId);
            try {
                // Launch bounded asynchronous candidate orchestration via managed daemon pool (never fabricates MT5 Tester scores)
                campaignExecutor.submit(() -> runDualLoopOrchestration(campaignId, stopFlag, actor));
            } catch (RuntimeException ex) {
                activeOrchestrations.remove(campaignId);
                throw ex;
            }
            AlphaRsiDtos.CampaignControlResponse res =
                    new AlphaRsiDtos.CampaignControlResponse(campaignId, "RUNNING", "战役已启动 (" + actor + ")", now);
            broadcastCampaignState(campaignId, res.status(), res.message(), res.updatedAtUtcMs());
            return res;
        }
    }

    private void runDualLoopOrchestration(
            String campaignId,
            java.util.concurrent.atomic.AtomicBoolean stopFlag,
            String actor) {
        executionCoordinator.runDualLoopOrchestration(campaignId, stopFlag, actor, new CampaignExecutionCoordinator.OrchestrationCallbacks() {
            @Override
            public AlphaRsiDtos.EaProfileRecord resolveFrozenProfile(AlphaRsiDtos.CampaignRecord campaign) {
                return AlphaRsiCampaignOrchestrator.this.resolveFrozenProfile(campaign);
            }

            @Override
            public void markCampaignTerminalLocked(String cid, String status, String reason, long tokenTotal, long ts) {
                AlphaRsiCampaignOrchestrator.this.markCampaignTerminalLocked(cid, status, reason, tokenTotal, ts);
            }

            @Override
            public void updateCampaignLocked(
                    String cid,
                    java.util.function.UnaryOperator<AlphaRsiDtos.CampaignRecord> updater,
                    boolean cleanupMemory) {
                Object lock = campaignLocks.computeIfAbsent(cid, k -> new Object());
                synchronized (lock) {
                    AlphaRsiDtos.CampaignRecord latest = store.getCampaign(cid);
                    if (latest != null) {
                        AlphaRsiDtos.CampaignRecord updated = updater.apply(latest);
                        if (updated != null) {
                            store.upsertCampaign(updated);
                        }
                    }
                    if (cleanupMemory) {
                        cleanupCampaignMemoryState(cid);
                    }
                }
            }

            @Override
            public void broadcastCampaignState(String cid, String status, String message, long updatedAtUtcMs) {
                AlphaRsiCampaignOrchestrator.this.broadcastCampaignState(cid, status, message, updatedAtUtcMs);
            }

            @Override
            public void scheduleNextGeneration(String cid, java.util.concurrent.atomic.AtomicBoolean flag, String act) {
                campaignExecutor.submit(() -> {
                    if (activeOrchestrations.add(cid)) {
                        runDualLoopOrchestration(cid, flag, act);
                    }
                });
            }

            @Override
            public void onOrchestrationFinished(String cid) {
                activeOrchestrations.remove(cid);
            }
        });
    }

    public AlphaRsiDtos.TesterReceiptResponse ingestTesterReceiptAndAdvance(
            String campaignId,
            AlphaRsiDtos.TesterReceiptRequest req,
            String actor) {
        long started = System.currentTimeMillis();
        CampaignReceiptHandler.validateReceiptHashes(req);

        Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
        AlphaRsiDtos.TesterReceiptResponse response;
        java.util.concurrent.atomic.AtomicBoolean stopFlag;
        synchronized (lock) {
            stopFlag = campaignStopFlags.computeIfAbsent(campaignId, k -> new java.util.concurrent.atomic.AtomicBoolean(false));
            response = receiptHandler.processReceiptLocked(
                    campaignId, req, actor, started, stopFlag, this::resolveFrozenProfile);

            if (response.autoAdvancedNextGen() && activeOrchestrations.add(campaignId)) {
                try {
                    campaignExecutor.submit(() -> runDualLoopOrchestration(campaignId, stopFlag, actor));
                } catch (RuntimeException ex) {
                    activeOrchestrations.remove(campaignId);
                    throw ex;
                }
            } else if (!"RUNNING".equals(response.campaignStatus())) {
                cleanupCampaignMemoryState(campaignId);
            }
        }
        broadcastTrialEvaluated(campaignId, response);
        return response;
    }

    public AlphaRsiDtos.CampaignControlResponse stopCampaign(String campaignId, String actor) {
        AlphaRsiDtos.CampaignRecord c = store.getCampaign(campaignId);
        if (c == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "未找到进化战役: " + campaignId);
        }
        long now = System.currentTimeMillis();
        campaignStopFlags.computeIfAbsent(campaignId, k -> new java.util.concurrent.atomic.AtomicBoolean(true)).set(true);
        String reason = "人工中止 (" + actor + ")";
        AlphaRsiDtos.CampaignRecord updated = c.withRuntimeState(
                c.currentGeneration(), c.totalTrialsN(), c.tokenUsageTotal(),
                c.bestTrialId(), c.bestFitnessScore(), "STOPPED", reason, now, null
        );
        store.upsertCampaign(updated);
        AlphaRsiDtos.CampaignControlResponse res =
                new AlphaRsiDtos.CampaignControlResponse(campaignId, "STOPPED", reason, now);
        broadcastCampaignState(campaignId, res.status(), res.message(), res.updatedAtUtcMs());
        return res;
    }

    public AlphaRsiDtos.MonteCarloResponse runMonteCarlo(AlphaRsiDtos.MonteCarloRequest req) {
        return metricsEvaluator.runMonteCarlo(req);
    }


    private void markCampaignTerminalLocked(
            String campaignId, String status, String reason, long tokenTotal, long ts) {
        Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
        synchronized (lock) {
            AlphaRsiDtos.CampaignRecord latest = store.getCampaign(campaignId);
            if (latest == null) return;
            store.upsertCampaign(latest.withRuntimeState(
                    latest.currentGeneration(), latest.totalTrialsN(), Math.max(latest.tokenUsageTotal(), tokenTotal),
                    latest.bestTrialId(), latest.bestFitnessScore(), status, reason, ts, null
            ));
            cleanupCampaignMemoryState(campaignId);
        }
    }


    public AlphaRsiDtos.CampaignRecord createCampaign(AlphaRsiDtos.CreateCampaignRequest req, String actor) {
        if (req == null || req.campaignName() == null || req.campaignName().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "战役名称不能为空");
        }
        if (req.profileId() == null || req.profileId().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "必须绑定已注册的 EA Profile");
        }
        AlphaRsiDtos.EaProfileRecord profile = store.getProfile(req.profileId().trim());
        if (profile == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "未找到对应的 EA Profile: " + req.profileId());
        }
        if (!"ACTIVE".equalsIgnoreCase(profile.status())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "该 EA Profile 已归档，无法发起新战役: " + profile.eaName());
        }
        String role = (req.datasetRole() == null || req.datasetRole().isBlank())
                ? "TRAIN_VALID" : req.datasetRole().trim().toUpperCase(Locale.ROOT);
        if (FORBIDDEN_ROLES.contains(role) || !"TRAIN_VALID".equals(role)) {
            throw new BizException(ErrorCode.FORBIDDEN, "红线拦截：进化战役仅允许在 TRAIN_VALID 区间执行，严禁触碰 HOLDOUT。");
        }
        AlphaRsiDtos.HarnessConfig cfg = policyGuard.getHarnessConfig();
        int minEmbargo = cfg.minEmbargoSec() != null ? cfg.minEmbargoSec() : 3600;
        int embargoSec = req.embargoSec() != null ? req.embargoSec() : minEmbargo;
        if (embargoSec < minEmbargo) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "隔断期 embargoSec=" + embargoSec + "s 不得低于全局安全下限 " + minEmbargo + "s");
        }
        long embargoMs = (long) embargoSec * 1000L;
        if (req.trainEndUtcMs() <= req.trainStartUtcMs()
                || req.validEndUtcMs() <= req.validStartUtcMs()
                || req.validStartUtcMs() < req.trainEndUtcMs() + embargoMs) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "时间切分非法：需满足 trainStart < trainEnd，validEnd > validStart，且 validStart >= trainEnd + "
                            + embargoSec + "s (Purge/Embargo 隔断期)");
        }
        String level = (req.evolutionLevel() == null || req.evolutionLevel().isBlank())
                ? "L1_SET" : req.evolutionLevel().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("L1_SET", "L2_DSL", "L3_SLOT_CODE").contains(level)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不支持的进化层级: " + level);
        }

        // Freeze campaign-level Harness Policy snapshot at creation (prevents lowering gates mid-campaign)
        Map<String, Object> policyMap = new LinkedHashMap<>();
        policyMap.put("min_oos_trades", cfg.minOosTrades());
        policyMap.put("min_wfa_profitable_fold_ratio", cfg.minWfaProfitableFoldRatio());
        policyMap.put("min_oos_is_expectancy_ratio", cfg.minOosIsExpectancyRatio());
        policyMap.put("min_stress_pf", cfg.minStressPf());
        policyMap.put("min_plateau_retention", cfg.minPlateauRetention());
        policyMap.put("max_mutated_params", cfg.maxMutatedParams());
        policyMap.put("trim_top_fraction", cfg.trimTopFraction() != null ? cfg.trimTopFraction() : 0.02);
        policyMap.put("trim_min_count", cfg.trimMinCount() != null ? cfg.trimMinCount() : 3);
        policyMap.put("max_correlation_existing", cfg.maxCorrelationExisting() != null ? cfg.maxCorrelationExisting() : 0.70);
        policyMap.put("min_embargo_sec", embargoSec);
        policyMap.put("slippage_stress_multiplier", cfg.slippageStressMultiplier() != null ? cfg.slippageStressMultiplier() : 1.50);
        policyMap.put("plateau_perturb_ratio", cfg.plateauPerturbRatio() != null ? cfg.plateauPerturbRatio() : 0.10);

        int defaultWallMin = cfg.maxWallTimeMin() != null ? cfg.maxWallTimeMin() : 120;
        Map<String, Object> reqBudget = req.budgetConfig() != null ? req.budgetConfig() : Map.of();
        int capTokens = Math.min(2_000_000, Math.max(10_000,
                intVal(reqBudget, "maxTotalTokens", cfg.maxTotalTokens())));
        int capPatience = Math.min(20, Math.max(2,
                intVal(reqBudget, "earlyStopPatience", cfg.earlyStopPatience())));
        int capWallMin = Math.min(480, Math.max(10,
                intVal(reqBudget, "maxWallTimeMin", defaultWallMin)));
        Map<String, Object> budgetMap = new LinkedHashMap<>();
        budgetMap.put("maxTotalTokens", capTokens);
        budgetMap.put("earlyStopPatience", capPatience);
        budgetMap.put("maxWallTimeMin", capWallMin);
        if (Boolean.TRUE.equals(reqBudget.get("requireBaselineAnchor"))) {
            budgetMap.put("requireBaselineAnchor", true);
        }
        if (reqBudget.get("minExploreGenerations") instanceof Number n) {
            budgetMap.put("minExploreGenerations", Math.min(15, Math.max(0, n.intValue())));
        }

        long now = System.currentTimeMillis();
        AlphaRsiDtos.StrategyVersionRecord boundVersion;
        if (req.strategyVersionId() != null && !req.strategyVersionId().isBlank()) {
            boundVersion = store.getStrategyVersion(req.strategyVersionId().trim());
            if (boundVersion == null || !profile.profileId().equals(boundVersion.profileId())) {
                throw new BizException(ErrorCode.BAD_REQUEST,
                        "指定的策略版本不存在或不属于该 EA Profile (" + profile.profileId() + "): " + req.strategyVersionId());
            }
        } else {
            boundVersion = policyGuard.ensureVersionForProfile(profile);
        }
        String symbol = (req.symbol() == null || req.symbol().isBlank())
                ? boundVersion.symbol() : AlphaRsiPolicyGuard.normalizeBrokerSymbol(req.symbol());
        if (boundVersion.symbol() != null && !boundVersion.symbol().isBlank()
                && !boundVersion.symbol().equalsIgnoreCase(symbol)) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "战役品种 (" + symbol + ") 与绑定策略版本品种 (" + boundVersion.symbol() + ") 不一致，严禁跨品种混用基线。");
        }
        int wfaFolds = req.wfaFolds() == null ? 4 : Math.max(1, Math.min(12, req.wfaFolds()));
        int maxGen = req.maxGenerations() == null ? cfg.maxGenerations() : Math.max(1, Math.min(100, req.maxGenerations()));

        String datasetSha = (req.datasetVersionSha256() != null && !req.datasetVersionSha256().isBlank())
                ? req.datasetVersionSha256().trim().toLowerCase(Locale.ROOT)
                : null;
        if (datasetSha != null && !datasetSha.matches("^[0-9a-f]{64}$")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "datasetVersionSha256 必须为合法的 64 位 SHA-256 十六进制摘要");
        }
        String regimeFilter = (req.regimeFilter() != null && !req.regimeFilter().isBlank())
                ? req.regimeFilter().trim().toUpperCase(Locale.ROOT)
                : null;

        String defaultVerTf = (boundVersion.defaultTimeframe() != null && !boundVersion.defaultTimeframe().isBlank())
                ? boundVersion.defaultTimeframe()
                : "M15";
        String resolvedTimeframe = normalizeTimeframe(req.timeframe(), defaultVerTf);
        String resolvedResearchMode = normalizeResearchMode(req.researchMode());
        String resolvedResearchPrompt = sanitizePromptText(req.researchPrompt(), 1000);
        if ("GUIDED".equals(resolvedResearchMode) && resolvedResearchPrompt == null) {
            resolvedResearchMode = "AUTO";
        }

        Map<String, Object> baseBounds = boundVersion.paramBounds() != null
                ? new LinkedHashMap<>(boundVersion.paramBounds())
                : new LinkedHashMap<>();
        Map<String, Object> sanitizedOverride = (req.paramBoundsOverride() != null && !req.paramBoundsOverride().isEmpty())
                ? sanitizeParamBounds(req.paramBoundsOverride())
                : Map.of();
        if (!sanitizedOverride.isEmpty() && !baseBounds.isEmpty()) {
            for (String overrideKey : sanitizedOverride.keySet()) {
                if (!baseBounds.containsKey(overrideKey)) {
                    throw new BizException(ErrorCode.BAD_REQUEST,
                            "参数边界覆盖项不在绑定策略版本的已声明参数空间中: " + overrideKey);
                }
            }
        }
        Map<String, Object> mergedBounds = new LinkedHashMap<>(baseBounds);
        mergedBounds.putAll(sanitizedOverride);

        List<String> targetParamKeys = new ArrayList<>();
        if (req.targetParamKeys() != null) {
            for (String rawKey : req.targetParamKeys()) {
                if (rawKey == null || rawKey.isBlank()) continue;
                String key = rawKey.trim();
                if (!key.matches("^[A-Za-z_][A-Za-z0-9_]{0,63}$")) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "目标参数标识符非法: " + key);
                }
                if (!mergedBounds.containsKey(key)) {
                    throw new BizException(ErrorCode.BAD_REQUEST,
                            "目标参数不在绑定策略版本的可调参数边界中: " + key);
                }
                if (!targetParamKeys.contains(key)) {
                    targetParamKeys.add(key);
                }
            }
        }
        List<String> immutableTargetKeys = List.copyOf(targetParamKeys);

        Map<String, Object> effectiveBounds;
        if (!immutableTargetKeys.isEmpty()) {
            effectiveBounds = new LinkedHashMap<>();
            for (String k : immutableTargetKeys) {
                if (mergedBounds.containsKey(k)) {
                    effectiveBounds.put(k, mergedBounds.get(k));
                }
            }
        } else {
            effectiveBounds = mergedBounds;
        }

        Map<String, Object> frozenSnapshot = AlphaRsiPolicyGuard.buildFrozenProfileSnapshot(boundVersion);
        frozenSnapshot.put("timeframe", resolvedTimeframe);
        frozenSnapshot.put("targetParamKeys", immutableTargetKeys);
        String effectiveSearchSpaceSha = boundVersion.searchSpaceSha256();
        if (!immutableTargetKeys.isEmpty() || !sanitizedOverride.isEmpty()) {
            frozenSnapshot.put("paramBounds", effectiveBounds);
            effectiveSearchSpaceSha = policyGuard.computeCanonicalJsonSha256(effectiveBounds);
            frozenSnapshot.put("searchSpaceSha256", effectiveSearchSpaceSha);
        }
        String policySha = policyGuard.computeCanonicalJsonSha256(policyMap);

        AlphaRsiDtos.CampaignRecord rec = new AlphaRsiDtos.CampaignRecord(
                "camp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                req.campaignName().trim(),
                profile.profileId(),
                req.seedDiagnosisId(),
                symbol,
                level,
                "TRAIN_VALID",
                req.trainStartUtcMs(),
                req.trainEndUtcMs(),
                req.validStartUtcMs(),
                req.validEndUtcMs(),
                embargoSec,
                wfaFolds,
                policyMap,
                budgetMap,
                maxGen,
                0,
                0,
                0L,
                null,
                null,
                "CREATED",
                null,
                actor != null ? actor : "admin",
                now,
                now,
                datasetSha,
                regimeFilter,
                null,
                boundVersion.versionId(),
                frozenSnapshot,
                boundVersion.manifestSha256(),
                boundVersion.baseSetSha256(),
                effectiveSearchSpaceSha,
                policySha,
                false,
                resolvedTimeframe,
                immutableTargetKeys,
                resolvedResearchPrompt,
                resolvedResearchMode
        );
        AlphaRsiDtos.CampaignRecord saved = store.upsertCampaign(rec);
        if (Boolean.TRUE.equals(req.autoStart())) {
            startCampaign(saved.campaignId(), actor != null ? actor : "admin");
            AlphaRsiDtos.CampaignRecord started = store.getCampaign(saved.campaignId());
            return started != null ? started : saved;
        }
        return saved;
    }

    public List<AlphaRsiDtos.TrialRecord> listTrials(String campaignId) {
        return store.listTrials(campaignId);
    }

    public List<AlphaRsiDtos.EvolutionMemoryRecord> listMemories(String campaignId, int limit) {
        return store.listMemories(campaignId, Math.max(1, Math.min(200, limit)));
    }

    public AlphaRsiDtos.TrialRecord stepCampaign(String campaignId, AlphaRsiDtos.StepCampaignRequest req, String actor) {
        long started = System.currentTimeMillis();
        Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
        synchronized (lock) {
            AlphaRsiDtos.CampaignRecord campaign = store.getCampaign(campaignId);
            if (campaign == null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "未找到进化战役: " + campaignId);
            }
            if ("COMPLETED".equals(campaign.status()) || "STOPPED".equals(campaign.status()) || "BUDGET_EXCEEDED".equals(campaign.status())) {
                throw new BizException(ErrorCode.BAD_REQUEST, "战役已结束，当前状态: " + campaign.status());
            }
            AlphaRsiDtos.EaProfileRecord profile = resolveFrozenProfile(campaign);
            if (profile == null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "关联 EA Profile / 冻结策略版本不存在: " + campaign.profileId());
            }
            if (req.parentTrialId() != null && !req.parentTrialId().isBlank() && campaign.strategyVersionId() != null) {
                AlphaRsiDtos.TrialRecord parentTrial = store.getTrial(req.parentTrialId().trim());
                if (parentTrial != null && parentTrial.strategyVersionId() != null
                        && !campaign.strategyVersionId().equals(parentTrial.strategyVersionId())) {
                    throw new BizException(ErrorCode.CONFLICT,
                            "红线拦截：严禁跨策略版本继承父代 Trial (" + req.parentTrialId().trim()
                                    + " 属于 " + parentTrial.strategyVersionId()
                                    + "，当前战役冻结版本为 " + campaign.strategyVersionId() + ")");
                }
            }

            int nextGen = campaign.currentGeneration() + 1;
            int nextSeq = campaign.totalTrialsN() + 1;
            int profileCumulativeN = store.countProfileCumulativeTrials(profile.profileId()) + 1;
            // Always evaluate using the campaign's frozen policy snapshot (never allow mid-campaign gate weakening)
            AlphaRsiDtos.HarnessConfig cfg = policyGuard.effectiveCampaignPolicy(campaign);

            // Step 1: L1 bounded mutation proposal (Python sidecar with deterministic Java fallback)
            Map<String, Object> mutation = candidatePlanner.proposeL1Mutation(campaign, profile, nextGen, cfg.maxMutatedParams(), req.hypothesis());
            String diffText = String.valueOf(mutation.getOrDefault("mutation_diff_text", "; no diff"));
            String artifactSha = String.valueOf(mutation.getOrDefault("artifact_sha256", sha256Hex(diffText)));
            if (artifactSha.length() != 64) {
                artifactSha = sha256Hex(artifactSha);
            }

            // Step 2: Optional MQL5 static guardrail audit (when slot source is provided)
            boolean guardrailOk = true;
            Map<String, Object> guardrailReport = Map.of("passed", true, "violations", List.of());
            if (req.slotSourceToAudit() != null && !req.slotSourceToAudit().isBlank()) {
                guardrailReport = policyGuard.runMql5Audit(req.slotSourceToAudit());
                guardrailOk = Boolean.TRUE.equals(guardrailReport.get("passed"));
            }

            String trialId = "trl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            long now = System.currentTimeMillis();

            Map<String, Object> isMetrics = Map.of("expectancy", req.isExpectancy());
            Map<String, Object> oosMetrics = new LinkedHashMap<>();
            oosMetrics.put("trades", req.oosTrades());
            oosMetrics.put("expectancy", req.oosExpectancy());
            oosMetrics.put("calmar", req.oosCalmar());
            oosMetrics.put("pf", req.oosPf());
            oosMetrics.put("wfa_profitable_fold_ratio", req.wfaProfitableFoldRatio());
            if (req.oosTradeReturns() != null && !req.oosTradeReturns().isEmpty()) {
                oosMetrics.put("trade_returns_pct", req.oosTradeReturns());
            }
            Map<String, Object> stressMetrics = Map.of(
                    "expectancy", req.stressExpectancy(),
                    "pf", req.stressPf()
            );
            Map<String, Object> plateauMetrics = Map.of(
                    "center_fitness", req.centerFitness(),
                    "neighbor_avg_fitness", req.plateauNeighborAvgFitness(),
                    "has_cliff_loss", req.plateauHasCliffLoss()
            );

            String finalVerdict;
            String rejectCode = null;
            String rejectDetail = null;
            double fitnessScore = 0.0;
            double deflatedPenalty = round4(1.0 / (1.0 + 0.15 * Math.log(Math.max(1, Math.max(nextSeq, profileCumulativeN)))));
            Map<String, Object> gatesVerdictMap;

            if (!guardrailOk) {
                finalVerdict = "REJECTED_GUARDRAIL";
                rejectCode = "MQL5_GUARDRAIL_VIOLATION";
                rejectDetail = "MQL5 静态安检未通过，已拦截进入回测。";
                gatesVerdictMap = Map.of("passed", false, "reject_code", rejectCode, "reject_detail", rejectDetail);
            } else {
                gatesVerdictMap = metricsEvaluator.evaluateGates(req, nextSeq, profileCumulativeN, cfg);
                boolean passed = Boolean.TRUE.equals(gatesVerdictMap.get("passed"));
                fitnessScore = gatesVerdictMap.get("fitness_score") instanceof Number n ? n.doubleValue() : 0.0;
                deflatedPenalty = gatesVerdictMap.get("deflated_penalty") instanceof Number n ? n.doubleValue() : deflatedPenalty;
                if (passed) {
                    finalVerdict = "REJECTED_GATES";
                    rejectCode = "UNVERIFIED_TESTER_EVIDENCE";
                    rejectDetail = "手填指标仅用于离线评估，尚未核验独立 Tester 证据。";
                    gatesVerdictMap = new LinkedHashMap<>(gatesVerdictMap);
                    gatesVerdictMap.put("passed", false);
                    gatesVerdictMap.put("metrics_passed", true);
                    gatesVerdictMap.put("reject_code", rejectCode);
                    gatesVerdictMap.put("reject_detail", rejectDetail);
                } else {
                    finalVerdict = "REJECTED_GATES";
                    rejectCode = gatesVerdictMap.get("reject_code") != null ? String.valueOf(gatesVerdictMap.get("reject_code")) : "GATE_REJECTED";
                    rejectDetail = gatesVerdictMap.get("reject_detail") != null ? String.valueOf(gatesVerdictMap.get("reject_detail")) : "未通过防过拟合门禁";
                }
            }

            Map<String, Object> hyp = new LinkedHashMap<>(
                    req.hypothesis() != null ? req.hypothesis() : Map.of("rationale", mutation.getOrDefault("rationale", "")));
            hyp.putIfAbsent("dryRun", true);

            AlphaRsiDtos.TrialRecord trial = new AlphaRsiDtos.TrialRecord(
                    trialId,
                    campaignId,
                    nextGen,
                    nextSeq,
                    req.parentTrialId(),
                    hyp,
                    campaign.evolutionLevel(),
                    diffText,
                    artifactSha,
                    null,
                    guardrailOk,
                    guardrailReport,
                    guardrailOk ? "APPROVED" : "REJECTED",
                    guardrailOk ? "Passed deterministic bounds & guardrail" : rejectDetail,
                    null,
                    0,
                    req.mt5JobId(),
                    isMetrics,
                    oosMetrics,
                    stressMetrics,
                    plateauMetrics,
                    gatesVerdictMap,
                    fitnessScore,
                    deflatedPenalty,
                    finalVerdict,
                    rejectCode,
                    rejectDetail,
                    null,
                    0,
                    Math.max(1L, System.currentTimeMillis() - started),
                    now,
                    Map.of(),
                    null,
                    null,
                    campaign.strategyVersionId(),
                    campaign.manifestSha256()
            );

            String lessonType = switch (finalVerdict) {
                case "REJECTED_GUARDRAIL" -> "CODE_PITFALL";
                default -> "GATE_STRESS_COST".equals(rejectCode) ? "FRICTION_FAILURE"
                        : ("GATE_MIN_TRADES".equals(rejectCode) ? "LOW_SAMPLE" : "OVERFIT_TRAP");
            };
            AlphaRsiDtos.EvolutionMemoryRecord memory = new AlphaRsiDtos.EvolutionMemoryRecord(
                    "mem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    campaignId,
                    trialId,
                    campaign.symbol(),
                    lessonType,
                    List.of(campaign.evolutionLevel(), rejectCode != null ? rejectCode : "PASSED"),
                    "Gen " + nextGen + " (" + finalVerdict + "): " + (rejectDetail != null ? rejectDetail : ("fitness=" + round4(fitnessScore))),
                    "UNVERIFIED_TESTER_EVIDENCE".equals(rejectCode)
                            ? "核验独立 Tester 证据后才能进入候选审核。"
                            : "避免触发 " + (rejectCode != null ? rejectCode : finalVerdict) + "，收紧变异幅度或扩大有效样本窗口",
                    0.75,
                    now
            );

            String nextStatus = nextGen >= campaign.maxGenerations() ? "COMPLETED" : campaign.status();
            String stopReason = "COMPLETED".equals(nextStatus) ? "达到最大进化代数 maxGenerations=" + campaign.maxGenerations() : campaign.stopReason();
            AlphaRsiDtos.CampaignRecord nextCampaign = campaign.withRuntimeState(
                    nextGen, nextSeq, campaign.tokenUsageTotal(),
                    campaign.bestTrialId(), campaign.bestFitnessScore(),
                    nextStatus, stopReason, now, campaign.activeMt5JobId()
            );

            // Offline /step dry-run intentionally does NOT increment t_rsi_ea_profile.cumulative_trials_n
            return store.inTransaction(() -> {
                store.appendTrial(trial);
                store.appendMemory(memory);
                store.upsertCampaign(nextCampaign);
                return trial;
            });
        }
    }


    private AlphaRsiDtos.EaProfileRecord resolveFrozenProfile(AlphaRsiDtos.CampaignRecord c) {
        if (c == null) return null;
        if (c.frozenProfileSnapshot() != null && !c.frozenProfileSnapshot().isEmpty()) {
            return AlphaRsiPolicyGuard.reconstructProfileFromFrozenSnapshot(c.profileId(), c.frozenProfileSnapshot());
        }
        if (c.strategyVersionId() != null && !c.strategyVersionId().isBlank()) {
            AlphaRsiDtos.StrategyVersionRecord ver = store.getStrategyVersion(c.strategyVersionId());
            if (ver != null) {
                return new AlphaRsiDtos.EaProfileRecord(
                        ver.profileId(), ver.eaName(), ver.symbol(), ver.magicNumber(),
                        ver.baseMq5Path(), ver.coreManifestSha256(), ver.coreFiles(), ver.evolvableSlots(),
                        ver.paramBounds(), ver.baseSetContent(), ver.baseSetSha256(),
                        "ACTIVE", ver.createdAtUtcMs(), ver.createdAtUtcMs(), ver.versionId(),
                        ver.supportedTimeframes() != null ? ver.supportedTimeframes() : List.of(),
                        ver.defaultTimeframe()
                );
            }
        }
        if (c.legacyUnverified()) {
            throw new BizException(ErrorCode.CONFLICT,
                    "红线拦截：历史未核验战役 (" + c.campaignId() + ", LEGACY_UNVERIFIED) 缺少冻结策略版本快照，仅允许只读审计，禁止自动继承或继续执行。");
        }
        return store.getProfile(c.profileId());
    }

    List<AlphaRsiDtos.TrialRecord> collectCompatibleVersionHistory(
            AlphaRsiDtos.CampaignRecord current,
            List<AlphaRsiDtos.TrialRecord> currentCampaignTrials,
            int limit) {
        return candidatePlanner.collectCompatibleVersionHistory(current, currentCampaignTrials, limit);
    }

    AlphaRsiDtos.TrialRecord selectEliteParentTrial(
            AlphaRsiDtos.CampaignRecord campaign,
            List<AlphaRsiDtos.TrialRecord> historyTrials,
            int consecutiveNoImprove) {
        return candidatePlanner.selectEliteParentTrial(campaign, historyTrials, consecutiveNoImprove);
    }

    static List<AlphaRsiDtos.TrialRecord> computeParetoFront(List<AlphaRsiDtos.TrialRecord> trials) {
        return CampaignCandidatePlanner.computeParetoFront(trials);
    }
}
