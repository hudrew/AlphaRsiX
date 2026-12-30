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

    private static final int MAX_CONSECUTIVE_COMPILE_RETRIES = 3;
    private static final int MAX_CONSECUTIVE_PRESCREEN_RETRIES = 3;

    private final AlphaRsiStore store;
    private final AlpharsixPortalContext portalContext;
    private final AlphaRsiSidecarClient sidecarClient;
    private final SseEventGateway sseGateway;
    private final AlphaRsiPolicyGuard policyGuard;
    private final AlphaRsiSnapshotImporter snapshotImporter;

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
                } catch (Exception ignored) {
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
        try {
            if (stopFlag.get()) {
                return;
            }
            AlphaRsiDtos.CampaignRecord c = store.getCampaign(campaignId);
            if (c == null || "STOPPED".equals(c.status())) {
                return;
            }
            AlphaRsiDtos.EaProfileRecord profile = resolveFrozenProfile(c);
            if (profile == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "关联 EA Profile / 冻结策略版本不存在: " + c.profileId());
            }
            String canonicalLevel = c.evolutionLevel() != null ? c.evolutionLevel().trim().toUpperCase(Locale.ROOT) : "L1_SET";
            AlphaRsiDtos.HarnessConfig cfg = policyGuard.effectiveCampaignPolicy(c);
            Map<String, Object> budgetCfg = c.budgetConfig() != null ? c.budgetConfig() : Map.of();
            int maxTokens = intVal(budgetCfg, "maxTotalTokens", cfg.maxTotalTokens());
            int maxWallMin = intVal(budgetCfg, "maxWallTimeMin", cfg.maxWallTimeMin() != null ? cfg.maxWallTimeMin() : 120);
            int patience = intVal(budgetCfg, "earlyStopPatience", cfg.earlyStopPatience());

            List<AlphaRsiDtos.TrialRecord> historyTrials = store.listTrials(campaignId);
            int consecutiveNoImprove = computeConsecutiveNoImprove(historyTrials, c.bestTrialId());
            int consecutiveCompileFails = computeConsecutiveCompileFailures(historyTrials);
            if (consecutiveCompileFails >= MAX_CONSECUTIVE_COMPILE_RETRIES) {
                long ts = System.currentTimeMillis();
                String reason = "连续 " + consecutiveCompileFails + " 次 MT5 编译自愈失败（上限 "
                        + MAX_CONSECUTIVE_COMPILE_RETRIES + "），停止继续下发以防空耗";
                markCampaignTerminalLocked(campaignId, "FAILED", reason, c.tokenUsageTotal(), ts);
                broadcastCampaignState(campaignId, "FAILED", reason, ts);
                return;
            }
            double elapsedMin = Math.max(0.0, (System.currentTimeMillis() - c.createdAtUtcMs()) / 60_000.0);
            if (c.tokenUsageTotal() >= maxTokens || (maxWallMin > 0 && elapsedMin >= maxWallMin)) {
                long ts = System.currentTimeMillis();
                String reason = c.tokenUsageTotal() >= maxTokens
                        ? "Token 消耗已达预算上限，停止下发新候选"
                        : "运行耗时已达预算上限，停止下发新候选";
                markCampaignTerminalLocked(campaignId, "BUDGET_EXCEEDED", reason, c.tokenUsageTotal(), ts);
                broadcastCampaignState(campaignId, "BUDGET_EXCEEDED", reason, ts);
                return;
            }

            // Elite-pool parent selection (Top-3 PASSED trials by fitness; rotates when stalled >= 2 gens to avoid local optima)
            AlphaRsiDtos.TrialRecord parentBestTrial = selectEliteParentTrial(c, historyTrials, consecutiveNoImprove);
            String effectiveBaseSet = profile.baseSetContent() != null ? profile.baseSetContent() : "";
            if ("L1_SET".equals(canonicalLevel)
                    && parentBestTrial != null
                    && parentBestTrial.artifactContent() != null
                    && !parentBestTrial.artifactContent().isBlank()) {
                effectiveBaseSet = parentBestTrial.artifactContent();
            }

            Map<String, Object> pyPayload = new LinkedHashMap<>();
            pyPayload.put("symbol", c.symbol());
            pyPayload.put("dataset_role", c.datasetRole());
            pyPayload.put("evolution_level", canonicalLevel);
            pyPayload.put("current_generation", c.currentGeneration());
            pyPayload.put("max_generations", 1);
            pyPayload.put("base_set_content", effectiveBaseSet);
            pyPayload.put("param_bounds", profile.paramBounds() != null ? profile.paramBounds() : Map.of());
            pyPayload.put("max_mutated_params", cfg.maxMutatedParams());
            pyPayload.put("provider", cfg.defaultProvider());
            if (c.strategyVersionId() != null && !c.strategyVersionId().isBlank()) {
                pyPayload.put("strategy_version_id", c.strategyVersionId());
            }
            if (c.manifestSha256() != null && !c.manifestSha256().isBlank()) {
                pyPayload.put("manifest_sha256", c.manifestSha256());
            }
            if (c.baseSetSha256() != null && !c.baseSetSha256().isBlank()) {
                pyPayload.put("base_set_sha256", c.baseSetSha256());
            }
            if (c.searchSpaceSha256() != null && !c.searchSpaceSha256().isBlank()) {
                pyPayload.put("search_space_sha256", c.searchSpaceSha256());
            }
            if (c.policySha256() != null && !c.policySha256().isBlank()) {
                pyPayload.put("policy_sha256", c.policySha256());
            }
            if (c.datasetVersionSha256() != null && !c.datasetVersionSha256().isBlank()) {
                pyPayload.put("dataset_version_sha256", c.datasetVersionSha256());
            }
            if (cfg.roleModels() != null && !cfg.roleModels().isEmpty()) {
                pyPayload.put("role_models", cfg.roleModels());
            }
            if (consecutiveCompileFails > 0 && !historyTrials.isEmpty()) {
                String lastCompileErr = historyTrials.get(0).rejectDetail();
                if (lastCompileErr != null && !lastCompileErr.isBlank()) {
                    pyPayload.put("compile_error_feedback", lastCompileErr);
                    pyPayload.put("compile_retry_count", consecutiveCompileFails);
                }
            }

            // Pass compatible same-version historical trial summaries + structured mutated params
            // (Strictly isolated by strategyVersionId + compatible search space / dataset / level)
            List<AlphaRsiDtos.TrialRecord> compatibleHistory = collectCompatibleVersionHistory(c, historyTrials, 30);
            List<Map<String, Object>> pastTrialsPayload = new ArrayList<>();
            for (AlphaRsiDtos.TrialRecord tr : compatibleHistory) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("trial_id", tr.trialId());
                item.put("generation", tr.generation());
                item.put("final_verdict", tr.finalVerdict());
                item.put("reject_code", tr.rejectCode());
                item.put("fitness_score", tr.fitnessScore());
                item.put("mutation_diff_text", tr.mutationDiffText());
                if (tr.oosMetrics() != null && !tr.oosMetrics().isEmpty()) {
                    item.put("oos_metrics", tr.oosMetrics());
                }
                if (tr.stressMetrics() != null && !tr.stressMetrics().isEmpty()) {
                    item.put("stress_metrics", tr.stressMetrics());
                }
                if (tr.mutatedParams() != null && !tr.mutatedParams().isEmpty()) {
                    item.put("params", tr.mutatedParams());
                }
                pastTrialsPayload.add(item);
            }
            if (!pastTrialsPayload.isEmpty()) {
                pyPayload.put("past_trials", pastTrialsPayload);
            }

            // Pass seed diagnosis findings & hypotheses + fresh deterministic factor mining summary (strictly non-HOLDOUT)
            Map<String, Object> seedDiag = new LinkedHashMap<>();
            if (c.seedDiagnosisId() != null && !c.seedDiagnosisId().isBlank()) {
                AlphaRsiDtos.DiagnosisRecord diag = store.getDiagnosis(c.seedDiagnosisId());
                if (diag != null) {
                    seedDiag.put("diagnosis_id", diag.diagnosisId());
                    seedDiag.put("findings", diag.findings());
                    seedDiag.put("hypotheses", diag.hypotheses());
                }
            }
            // Strictly isolate factor mining & Stage-0 prescreen to PURGED TRAIN window only (zero VALID/HOLDOUT leakage)
            long embargoMs = Math.max(0L, (long) c.embargoSec()) * 1000L;
            long trainEndMs = c.trainEndUtcMs() > 0 ? c.trainEndUtcMs() : c.validEndUtcMs();
            long purgedTrainCutoff = c.trainEndUtcMs() > 0
                    ? Math.max(c.trainStartUtcMs(), c.trainEndUtcMs() - embargoMs)
                    : trainEndMs;
            List<AlphaRsiDtos.SnapshotRecord> allTrainOnlySnaps = store.querySnapshots(
                            c.symbol(), "ALL", profile.magicNumber(), "ALL", c.trainStartUtcMs(), trainEndMs)
                    .stream()
                    .filter(s -> {
                        String role = s.datasetRole() == null ? "" : s.datasetRole().trim().toUpperCase(Locale.ROOT);
                        if (FORBIDDEN_ROLES.contains(role) || "VALID".equals(role)) {
                            return false;
                        }
                        if (s.openTimeUtcMs() > purgedTrainCutoff) {
                            return false;
                        }
                        return s.closeTimeUtcMs() == null || s.closeTimeUtcMs() <= trainEndMs;
                    })
                    .toList();
            // Prefer TRAIN-period residual snapshots from parentBestTrial (Boosting-style residual mining without VALID bleed)
            List<AlphaRsiDtos.SnapshotRecord> residualSnaps = List.of();
            if (parentBestTrial != null && parentBestTrial.trialId() != null) {
                String pId = parentBestTrial.trialId();
                residualSnaps = allTrainOnlySnaps.stream()
                        .filter(s -> pId.equals(s.sourceRefId()))
                        .toList();
            }
            List<AlphaRsiDtos.SnapshotRecord> activeMiningSnaps =
                    residualSnaps.size() >= 20 ? residualSnaps : allTrainOnlySnaps;
            if (activeMiningSnaps.size() >= 20) {
                List<Map<String, Object>> snapMaps = activeMiningSnaps.stream()
                        .limit(600)
                        .map(AlphaRsiLocalAnalytics::toPythonSnapshotMap)
                        .toList();
                Map<String, Object> fmPayload = new LinkedHashMap<>();
                fmPayload.put("symbol", c.symbol());
                fmPayload.put("snapshots", snapMaps);
                fmPayload.put("max_rules", 6);
                fmPayload.put("embargo_sec", Math.max(0, c.embargoSec()));
                sidecarClient.runFactorMining(fmPayload).ifPresent(fm -> seedDiag.put("factor_mining", fm));
                if ("L2_DSL".equals(canonicalLevel) || "L3_SLOT_CODE".equals(canonicalLevel)) {
                    // Stage 0 millisecond counterfactual prescreen before spending MT5 Model=4 compute
                    pyPayload.put("prescreen_snapshots", snapMaps);
                }
            }
            if (!seedDiag.isEmpty()) {
                pyPayload.put("seed_diagnosis", seedDiag);
            }

            // Pass L2/L3 slot context + inherited parent best artifact so Strategist evolves incrementally
            if ("L2_DSL".equals(canonicalLevel)) {
                Map<String, Object> l2Ctx = new LinkedHashMap<>();
                l2Ctx.put("allowed_slots", profile.evolvableSlots());
                l2Ctx.put("blocked_sessions", List.of("ROLLOVER"));
                if (c.regimeFilter() != null && !c.regimeFilter().isBlank()) {
                    l2Ctx.put("allowed_regimes", List.of(c.regimeFilter()));
                }
                if (parentBestTrial != null && parentBestTrial.artifactContent() != null && !parentBestTrial.artifactContent().isBlank()) {
                    l2Ctx.put("parent_trial_id", parentBestTrial.trialId());
                    l2Ctx.put("parent_artifact", parentBestTrial.artifactContent());
                    if (parentBestTrial.mutatedParams() != null && !parentBestTrial.mutatedParams().isEmpty()) {
                        l2Ctx.put("parent_params", parentBestTrial.mutatedParams());
                    }
                }
                pyPayload.put("l2_dsl_context", l2Ctx);
            } else if ("L3_SLOT_CODE".equals(canonicalLevel)) {
                Map<String, Object> l3Ctx = new LinkedHashMap<>();
                l3Ctx.put("allowed_slots", profile.evolvableSlots());
                l3Ctx.put("max_hold_duration_sec", 2400);
                if (parentBestTrial != null && parentBestTrial.artifactContent() != null && !parentBestTrial.artifactContent().isBlank()) {
                    l3Ctx.put("parent_trial_id", parentBestTrial.trialId());
                    l3Ctx.put("parent_artifact", parentBestTrial.artifactContent());
                    if (parentBestTrial.mutatedParams() != null && !parentBestTrial.mutatedParams().isEmpty()) {
                        l3Ctx.put("parent_params", parentBestTrial.mutatedParams());
                    }
                }
                pyPayload.put("l3_slot_context", l3Ctx);
            }

            Map<String, Object> budgetRemaining = new LinkedHashMap<>();
            budgetRemaining.put("remaining_tokens", Math.max(0L, maxTokens - c.tokenUsageTotal()));
            budgetRemaining.put("consecutive_no_improve", consecutiveNoImprove);
            budgetRemaining.put("early_stop_patience", patience);
            budgetRemaining.put("remaining_wall_min", Math.max(0.0, maxWallMin - elapsedMin));
            pyPayload.put("budget_remaining", budgetRemaining);

            List<Map<String, String>> failedLessons = new ArrayList<>();
            for (AlphaRsiDtos.EvolutionMemoryRecord mem : store.listMemories(campaignId, 50)) {
                if ("SUCCESS_PATTERN".equals(mem.lessonType())) {
                    continue;
                }
                Map<String, String> item = new LinkedHashMap<>();
                item.put("target_slot", canonicalLevel);
                item.put("summary_text", mem.summaryText() != null ? mem.summaryText() : "");
                item.put("actionable_rule", mem.actionableRule() != null ? mem.actionableRule() : "");
                failedLessons.add(item);
            }
            if (!failedLessons.isEmpty()) {
                pyPayload.put("failed_lessons", failedLessons);
            }

            Map<String, Object> m = sidecarClient.runDualLoopStrict(pyPayload);
            if (stopFlag.get()) {
                return;
            }
            String statusMsg = "候选已通过静态安检与红队审校，等待隔离 MT5 Tester 执行真实回测 (" + actor + ")";
            String proposedArtifact = effectiveBaseSet;
            String proposedDiffText = "; no diff";
            String proposedMutationType = canonicalLevel;
            List<String> mutatedParamKeys = List.of();
            Map<String, Object> proposedMutatedParams = Map.of();
            Map<String, Object> proposedHypothesis = Map.of();
            String proposedTraceSha = null;
            long addedTokens = 0L;
            if (!m.isEmpty()) {
                String sha = String.valueOf(m.getOrDefault("artifact_sha256", ""));
                if (!sha.isBlank()) {
                    statusMsg = statusMsg + " · SHA=" + sha.substring(0, Math.min(12, sha.length()));
                }
                Object artObj = m.get("proposed_artifact_content");
                if (artObj instanceof String s && !s.isBlank()) {
                    proposedArtifact = s;
                }
                Object diffObj = m.get("proposed_diff_text");
                if (diffObj instanceof String s && !s.isBlank()) {
                    proposedDiffText = s;
                }
                Object mutTypeObj = m.get("proposed_mutation_type");
                if (mutTypeObj instanceof String s && !s.isBlank()) {
                    proposedMutationType = s;
                }
                mutatedParamKeys = toStringList(m.get("mutated_param_keys"));
                proposedMutatedParams = asMap(m.get("mutated_params"));
                proposedHypothesis = asMap(m.get("hypothesis"));
                Object traceObj = m.get("llm_trace_sha256");
                if (traceObj instanceof String s && !s.isBlank()) {
                    proposedTraceSha = s;
                }
                addedTokens = Math.max(0L, longVal(m, "token_usage", 0L));
            }
            long updatedTokenTotal = c.tokenUsageTotal() + addedTokens;
            if (updatedTokenTotal >= maxTokens) {
                long ts = System.currentTimeMillis();
                String reason = "Token 消耗达到上限 (" + updatedTokenTotal + " / " + maxTokens + ")，触发预算熔断";
                markCampaignTerminalLocked(campaignId, "BUDGET_EXCEEDED", reason, updatedTokenTotal, ts);
                broadcastCampaignState(campaignId, "BUDGET_EXCEEDED", reason, ts);
                return;
            }
            // Stage 0 counterfactual prescreen / guardrail short-circuit: do NOT spend MT5 Model=4 compute;
            // persist lesson and auto-advance next generation so unattended campaigns keep evolving.
            if (!m.isEmpty() && Boolean.FALSE.equals(m.get("awaiting_mt5_harness"))) {
                long ts = System.currentTimeMillis();
                Map<String, Object> psRep = asMap(m.get("prescreen_report"));
                String pyFinalStatus = strVal(m, "final_status", "REJECTED_PRESCREEN").toUpperCase(Locale.ROOT);
                String psReason = strVal(psRep, "reason", strVal(m, "fallback_reason", pyFinalStatus));
                String psCode = strVal(psRep, "reject_code",
                        "REJECTED_GUARDRAIL".equals(pyFinalStatus) ? "MQL5_GUARDRAIL_VIOLATION"
                                : ("REJECTED_CRITIC".equals(pyFinalStatus) ? "CRITIC_REJECTED" : "PRESCREEN_REJECTED"));
                String trialVerdict = switch (pyFinalStatus) {
                    case "REJECTED_GUARDRAIL" -> "REJECTED_GUARDRAIL";
                    case "REJECTED_CRITIC" -> "REJECTED_CRITIC";
                    default -> "REJECTED_GATES";
                };
                boolean guardPassed = !"REJECTED_GUARDRAIL".equals(trialVerdict);
                String criticVerdict = "REJECTED_CRITIC".equals(trialVerdict)
                        ? "REJECTED"
                        : ("REJECTED_GUARDRAIL".equals(trialVerdict) ? "SKIPPED" : "APPROVED");
                int nextGen = c.currentGeneration() + 1;
                int nextSeq = c.totalTrialsN() + 1;
                String trialId = "trl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                String slotRelRejected = "L2_DSL".equals(proposedMutationType)
                        ? "Slots/AlphaEntryFilter.mqh"
                        : ("L3_SLOT_CODE".equals(proposedMutationType) ? "Slots/AlphaExitRule.mqh" : null);
                AlphaRsiDtos.TrialRecord rejectedTrial = new AlphaRsiDtos.TrialRecord(
                        trialId, campaignId, nextGen, nextSeq,
                        parentBestTrial != null ? parentBestTrial.trialId() : null,
                        proposedHypothesis, proposedMutationType, proposedDiffText,
                        strVal(m, "artifact_sha256", sha256Hex(proposedArtifact)), null,
                        guardPassed, Map.of("prescreen_report", psRep, "py_final_status", pyFinalStatus),
                        criticVerdict, psReason,
                        null, 0, null,
                        Map.of(), Map.of(), Map.of(), Map.of(),
                        Map.of("passed", false, "reject_code", psCode, "reject_detail", psReason),
                        0.0, 1.0, trialVerdict, psCode, psReason,
                        proposedTraceSha, (int) Math.min(Integer.MAX_VALUE, addedTokens), 1L, ts,
                        proposedMutatedParams, proposedArtifact, slotRelRejected,
                        c.strategyVersionId(), c.manifestSha256()
                );
                store.appendTrial(rejectedTrial);
                store.appendMemory(new AlphaRsiDtos.EvolutionMemoryRecord(
                        "mem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                        campaignId, trialId, c.symbol(), "OVERFIT_TRAP",
                        List.of(proposedMutationType, psCode),
                        "Gen " + nextGen + " Stage-0 Prescreen Rejected: " + psReason,
                        "规避 " + psCode + "，调整阈值保留样本并提升净救回 Value-Add R",
                        0.80, ts
                ));
                int consecutivePrescreen = computeConsecutivePrescreenFailures(store.listTrials(campaignId));
                int nextNoImprove = consecutiveNoImprove + 1;
                boolean shouldContinue = !stopFlag.get()
                        && nextGen < c.maxGenerations()
                        && nextNoImprove < patience
                        && consecutivePrescreen < MAX_CONSECUTIVE_PRESCREEN_RETRIES;
                String nextStatus;
                String note;
                if (stopFlag.get()) {
                    nextStatus = "STOPPED";
                    note = "检测到人工中止指令，已停止 Stage 0 自动推进";
                } else if (nextGen >= c.maxGenerations()) {
                    nextStatus = "COMPLETED";
                    note = "已达到最大代数，战役自动完成";
                } else if (nextNoImprove >= patience) {
                    nextStatus = "EARLY_STOPPED";
                    note = "连续 " + nextNoImprove + " 代无 OOS Fitness 提升，自动早停收敛";
                } else if (consecutivePrescreen >= MAX_CONSECUTIVE_PRESCREEN_RETRIES) {
                    nextStatus = "EARLY_STOPPED";
                    note = "连续 " + consecutivePrescreen + " 次 Stage 0 预筛拦截（已节省 MT5 算力），自动收敛以防空耗：" + psReason;
                } else {
                    nextStatus = "RUNNING";
                    note = "Gen " + nextGen + " Stage 0 预筛拦截（已节省 MT5 算力），自动推进下一代：" + psReason;
                }
                Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
                synchronized (lock) {
                    AlphaRsiDtos.CampaignRecord latest = store.getCampaign(campaignId);
                    if (latest != null) {
                        store.upsertCampaign(latest.withRuntimeState(
                                nextGen, nextSeq, Math.max(latest.tokenUsageTotal(), updatedTokenTotal),
                                latest.bestTrialId(), latest.bestFitnessScore(), nextStatus, note, ts, null
                        ));
                    }
                    if (!shouldContinue) {
                        cleanupCampaignMemoryState(campaignId);
                    }
                }
                broadcastCampaignState(campaignId, nextStatus, note, ts);
                if (shouldContinue) {
                    campaignExecutor.submit(() -> {
                        if (activeOrchestrations.add(campaignId)) {
                            runDualLoopOrchestration(campaignId, stopFlag, actor);
                        }
                    });
                }
                return;
            }
            String activeJobId = null;
            String slotRel = "L2_DSL".equals(proposedMutationType)
                    ? "Slots/AlphaEntryFilter.mqh"
                    : ("L3_SLOT_CODE".equals(proposedMutationType) ? "Slots/AlphaExitRule.mqh" : "");
            if (!slotRel.isEmpty()) {
                Map<String, Object> boundaryReq = new LinkedHashMap<>();
                boundaryReq.put("modified_files", List.of(slotRel));
                boundaryReq.put("allowed_slots", profile.evolvableSlots() != null ? profile.evolvableSlots() : List.of());
                boundaryReq.put("mutated_param_count", mutatedParamKeys.size());
                boundaryReq.put("max_mutated_params", cfg.maxMutatedParams());
                var boundaryOpt = sidecarClient.verifySlotBoundary(boundaryReq);
                if (boundaryOpt.isPresent() && !Boolean.TRUE.equals(boundaryOpt.get().get("passed"))) {
                    throw new BizException(ErrorCode.FORBIDDEN,
                            "红线拦截：插槽边界校验未通过: " + boundaryOpt.get().get("violations"));
                }
            }
            if (portalContext != null && portalContext.getMt5BacktestService() != null) {
                String slotSrc = slotRel.isEmpty() ? "" : proposedArtifact;
                String setContent = slotRel.isEmpty() ? proposedArtifact : (profile.baseSetContent() != null ? profile.baseSetContent() : "");
                double stressMult = cfg.slippageStressMultiplier() != null ? cfg.slippageStressMultiplier() : 1.5;
                double plateauRatio = cfg.plateauPerturbRatio() != null ? cfg.plateauPerturbRatio() : 0.10;
                var queuedJob = portalContext.getMt5BacktestService().enqueueAlphaRsiJob(
                        new Mt5BacktestService.AlphaRsiBacktestJobSpec(
                                c.campaignId(),
                                profile.eaName(),
                                profile.baseMq5Path(),
                                c.symbol(),
                                c.trainStartUtcMs(),
                                c.trainEndUtcMs(),
                                c.validStartUtcMs(),
                                c.validEndUtcMs(),
                                c.wfaFolds(),
                                c.embargoSec(),
                                stressMult,
                                plateauRatio,
                                cfg.minOosTrades(),
                                profile.coreFiles(),
                                slotRel,
                                slotSrc,
                                setContent,
                                mutatedParamKeys,
                                profile.paramBounds(),
                                "MQL5/Files/alpha_rsi_snapshots_" + c.symbol() + ".csv",
                                c.currentGeneration() + 1,
                                c.bestFitnessScore(),
                                false
                        )
                );
                activeJobId = queuedJob.jobId;
                String expectedArtSha = sha256Hex(proposedArtifact != null ? proposedArtifact : "");
                store.savePendingDispatch(new AlphaRsiDtos.PendingDispatchRecord(
                        activeJobId,
                        campaignId,
                        parentBestTrial != null ? parentBestTrial.trialId() : null,
                        proposedHypothesis,
                        proposedDiffText,
                        proposedMutatedParams,
                        proposedArtifact,
                        slotRel,
                        proposedTraceSha,
                        (int) Math.min(Integer.MAX_VALUE, addedTokens),
                        System.currentTimeMillis(),
                        c.strategyVersionId(),
                        c.manifestSha256(),
                        expectedArtSha
                ));
                statusMsg = statusMsg + " · Job=" + queuedJob.jobId;
            }
            long ts = System.currentTimeMillis();
            Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
            synchronized (lock) {
                AlphaRsiDtos.CampaignRecord latest = store.getCampaign(campaignId);
                if (latest == null || stopFlag.get() || "STOPPED".equals(latest.status())) {
                    return;
                }
                AlphaRsiDtos.CampaignRecord waiting = latest.withRuntimeState(
                        latest.currentGeneration(), latest.totalTrialsN(), latest.tokenUsageTotal() + addedTokens,
                        latest.bestTrialId(), latest.bestFitnessScore(), "RUNNING", statusMsg, ts, activeJobId
                );
                store.upsertCampaign(waiting);
            }
            broadcastCampaignState(campaignId, "RUNNING", statusMsg, ts);
        } catch (Exception ex) {
            log.warn("α-Rsi dual-loop orchestration failed for campaign {}: {}", campaignId, ex.getMessage());
            if (!stopFlag.get()) {
                long ts = System.currentTimeMillis();
                String rawErr = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                String safeErr = rawErr.replaceAll("[\\r\\n]+", " ");
                if (safeErr.length() > 260) {
                    safeErr = safeErr.substring(0, 260) + "...";
                }
                String failReason = "编排执行失败 [" + Instant.ofEpochMilli(ts) + "]: " + safeErr;
                Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
                synchronized (lock) {
                    AlphaRsiDtos.CampaignRecord latest = store.getCampaign(campaignId);
                    if (latest != null && !"STOPPED".equals(latest.status()) && !"COMPLETED".equals(latest.status())) {
                        AlphaRsiDtos.CampaignRecord failed = latest.withRuntimeState(
                                latest.currentGeneration(), latest.totalTrialsN(), latest.tokenUsageTotal(),
                                latest.bestTrialId(), latest.bestFitnessScore(), "FAILED", failReason, ts, null
                        );
                        store.upsertCampaign(failed);
                    }
                }
                broadcastCampaignState(campaignId, "FAILED", failReason, ts);
            }
        } finally {
            activeOrchestrations.remove(campaignId);
        }
    }

    public AlphaRsiDtos.TesterReceiptResponse ingestTesterReceiptAndAdvance(
            String campaignId,
            AlphaRsiDtos.TesterReceiptRequest req,
            String actor) {
        long started = System.currentTimeMillis();
        if (req == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "回执内容不能为空");
        }
        String artifactSha = req.artifactSha256() != null ? req.artifactSha256().trim().toLowerCase(Locale.ROOT) : "";
        String coreSha = req.coreManifestSha256() != null ? req.coreManifestSha256().trim().toLowerCase(Locale.ROOT) : "";
        if (!artifactSha.matches("^[0-9a-f]{64}$") || !coreSha.matches("^[0-9a-f]{64}$")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "红线拦截：回执必须携带合法的 64 位 artifactSha256 与 coreManifestSha256 哈希摘要。");
        }

        Object lock = campaignLocks.computeIfAbsent(campaignId, k -> new Object());
        AlphaRsiDtos.TesterReceiptResponse response;
        java.util.concurrent.atomic.AtomicBoolean stopFlag;
        synchronized (lock) {
            AlphaRsiDtos.CampaignRecord campaign = store.getCampaign(campaignId);
            if (campaign == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "未找到进化战役: " + campaignId);
            }
            // Idempotency check by mt5_job_id before state validation / mutation
            String normalizedJobId = (req.jobId() != null && !req.jobId().isBlank()) ? req.jobId().trim() : null;
            if (normalizedJobId != null) {
                AlphaRsiDtos.TrialRecord existingTrial = store.findTrialByMt5JobId(campaignId, normalizedJobId);
                if (existingTrial != null) {
                    return new AlphaRsiDtos.TesterReceiptResponse(existingTrial, campaign.status(), false);
                }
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
            if (profile.coreManifestSha256() != null
                    && !profile.coreManifestSha256().isBlank()
                    && !coreSha.equalsIgnoreCase(profile.coreManifestSha256())) {
                throw new BizException(ErrorCode.FORBIDDEN,
                        "红线拦截：Core/ 只读底座 SHA-256 与冻结策略版本基线不一致，拒绝接收可能被篡改的回测回执。");
            }

            // Peek pending dispatch BEFORE mutating or consuming; verify campaign/version/artifact binding (fail-closed)
            AlphaRsiDtos.PendingDispatchRecord dispatched = normalizedJobId != null
                    ? store.getPendingDispatch(normalizedJobId)
                    : null;
            if (dispatched != null) {
                if (dispatched.campaignId() != null && !dispatched.campaignId().equals(campaignId)) {
                    throw new BizException(ErrorCode.CONFLICT,
                            "红线拦截：回执 Job (" + normalizedJobId + ") 归属战役 (" + dispatched.campaignId()
                                    + ") 与目标战役 (" + campaignId + ") 不一致。");
                }
                if (dispatched.strategyVersionId() != null
                        && campaign.strategyVersionId() != null
                        && !dispatched.strategyVersionId().equals(campaign.strategyVersionId())) {
                    throw new BizException(ErrorCode.CONFLICT,
                            "红线拦截：回执策略版本 (" + dispatched.strategyVersionId()
                                    + ") 与战役冻结版本 (" + campaign.strategyVersionId() + ") 不一致。");
                }
                if (dispatched.expectedArtifactSha256() != null
                        && !dispatched.expectedArtifactSha256().isBlank()
                        && !dispatched.expectedArtifactSha256().equalsIgnoreCase(artifactSha)) {
                    throw new BizException(ErrorCode.FORBIDDEN,
                            "红线拦截：回执 artifactSha256 与派发冻结候选不一致，拒绝入账。");
                }
            }

            int nextGen = campaign.currentGeneration() + 1;
            int nextSeq = campaign.totalTrialsN() + 1;
            int profileCumulativeN = store.countProfileCumulativeTrials(profile.profileId()) + 1;
            AlphaRsiDtos.HarnessConfig cfg = policyGuard.effectiveCampaignPolicy(campaign);

            String trialId = (req.trialId() != null && !req.trialId().isBlank())
                    ? req.trialId().trim()
                    : "trl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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

            String resolvedParentTrialId = (req.parentTrialId() != null && !req.parentTrialId().isBlank())
                    ? req.parentTrialId().trim()
                    : (dispatched != null ? dispatched.parentTrialId() : campaign.bestTrialId());
            if (resolvedParentTrialId != null && campaign.strategyVersionId() != null) {
                AlphaRsiDtos.TrialRecord parentTrial = store.getTrial(resolvedParentTrialId);
                if (parentTrial != null
                        && parentTrial.strategyVersionId() != null
                        && !campaign.strategyVersionId().equals(parentTrial.strategyVersionId())) {
                    throw new BizException(ErrorCode.FORBIDDEN,
                            "红线拦截：严禁跨策略版本继承父代 Trial (" + resolvedParentTrialId
                                    + " 属于 " + parentTrial.strategyVersionId()
                                    + "，当前战役冻结版本为 " + campaign.strategyVersionId() + ")。");
                }
            }
            Map<String, Object> resolvedHypothesis = (req.hypothesis() != null && !req.hypothesis().isEmpty())
                    ? req.hypothesis()
                    : (dispatched != null && dispatched.hypothesis() != null && !dispatched.hypothesis().isEmpty()
                    ? dispatched.hypothesis()
                    : Map.of("source", "mt5-tester-agent", "jobId", String.valueOf(normalizedJobId)));
            String resolvedDiffText = (dispatched != null && dispatched.mutationDiffText() != null && !dispatched.mutationDiffText().isBlank())
                    ? dispatched.mutationDiffText()
                    : "; reported artifact sha=" + artifactSha.substring(0, 12);
            Map<String, Object> resolvedMutatedParams = (dispatched != null && dispatched.mutatedParams() != null)
                    ? dispatched.mutatedParams()
                    : Map.of();
            String resolvedArtifactContent = dispatched != null ? dispatched.artifactContent() : null;
            String resolvedSlotRelPath = (dispatched != null && dispatched.slotRelPath() != null && !dispatched.slotRelPath().isBlank())
                    ? dispatched.slotRelPath()
                    : null;
            String resolvedTraceSha = dispatched != null ? dispatched.llmTraceSha256() : null;
            int resolvedTokenUsage = dispatched != null ? dispatched.tokenUsage() : 0;

            Double resolvedMaxCorr = req.maxCorrExisting();
            if (resolvedMaxCorr == null && req.oosTradeReturns() != null && req.oosTradeReturns().size() >= 10) {
                resolvedMaxCorr = computeMaxCorrelationWithActiveStrategies(
                        campaign.symbol(), trialId, req.oosTradeReturns());
            }
            double extraCostR = estimateExtraSlippageCostR(campaign.symbol(), profile.magicNumber());
            int ruleComplexity = Math.max(1, resolvedMutatedParams.size());

            if (!req.compilePassed()) {
                finalVerdict = "FAILED_COMPILE";
                rejectCode = "MT5_COMPILE_ERROR";
                rejectDetail = (req.compileLog() != null && !req.compileLog().isBlank())
                        ? req.compileLog().substring(0, Math.min(400, req.compileLog().length()))
                        : "MetaEditor 编译失败，已回传错误日志待自愈重试。";
                gatesVerdictMap = Map.of("passed", false, "reject_code", rejectCode, "reject_detail", rejectDetail);
            } else if (Boolean.FALSE.equals(req.causalCheckPassed())) {
                finalVerdict = "REJECTED_GUARDRAIL";
                rejectCode = "CAUSAL_LEAKAGE_DETECTED";
                rejectDetail = "动态因果前缀自检未通过：截断点前历史信号在截断窗口回测中出现漂移（疑似未来函数/重绘指标）。";
                gatesVerdictMap = Map.of("passed", false, "reject_code", rejectCode, "reject_detail", rejectDetail);
            } else {
                AlphaRsiDtos.StepCampaignRequest evalReq = new AlphaRsiDtos.StepCampaignRequest(
                        resolvedParentTrialId, null, normalizedJobId,
                        req.oosTrades(), req.isExpectancy(), req.oosExpectancy(),
                        req.wfaProfitableFoldRatio(), req.stressExpectancy(), req.stressPf(),
                        req.centerFitness(), req.plateauNeighborAvgFitness(), req.plateauHasCliffLoss(),
                        req.oosCalmar(), req.oosPf(), req.ddPenalty(),
                        req.oosTradeReturns(), resolvedMaxCorr, req.skipPlateau(),
                        resolvedHypothesis
                );
                gatesVerdictMap = evaluateGates(evalReq, nextSeq, profileCumulativeN, cfg, extraCostR, ruleComplexity);
                boolean passed = Boolean.TRUE.equals(gatesVerdictMap.get("passed"));
                fitnessScore = gatesVerdictMap.get("fitness_score") instanceof Number n ? n.doubleValue() : 0.0;
                deflatedPenalty = gatesVerdictMap.get("deflated_penalty") instanceof Number n ? n.doubleValue() : deflatedPenalty;
                if (passed) {
                    finalVerdict = "PASSED";
                } else {
                    finalVerdict = "REJECTED_GATES";
                    rejectCode = gatesVerdictMap.get("reject_code") != null ? String.valueOf(gatesVerdictMap.get("reject_code")) : "GATE_REJECTED";
                    rejectDetail = gatesVerdictMap.get("reject_detail") != null ? String.valueOf(gatesVerdictMap.get("reject_detail")) : "未通过防过拟合门禁";
                }
            }

            AlphaRsiDtos.TrialRecord trial = new AlphaRsiDtos.TrialRecord(
                    trialId,
                    campaignId,
                    nextGen,
                    nextSeq,
                    resolvedParentTrialId,
                    resolvedHypothesis,
                    campaign.evolutionLevel(),
                    resolvedDiffText,
                    artifactSha,
                    req.reportSha256(),
                    req.compilePassed(),
                    Map.of("passed", req.compilePassed(), "core_manifest_sha256", coreSha),
                    "APPROVED",
                    "MT5 Tester receipt recorded for offline assessment from " + actor,
                    req.compilePassed(),
                    req.compilePassed() ? 0 : 1,
                    normalizedJobId,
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
                    resolvedTraceSha,
                    resolvedTokenUsage,
                    Math.max(1L, System.currentTimeMillis() - started),
                    now,
                    resolvedMutatedParams,
                    resolvedArtifactContent,
                    resolvedSlotRelPath,
                    campaign.strategyVersionId(),
                    campaign.manifestSha256()
            );

            // Invoke Python Reflector node when online so EvolutionMemory captures actionable factor/param lessons
            String proposedChangeStr = resolvedHypothesis.get("proposed_change") != null
                    ? String.valueOf(resolvedHypothesis.get("proposed_change"))
                    : resolvedDiffText;
            String memoryLessonType = switch (finalVerdict) {
                case "FAILED_COMPILE" -> "CODE_PITFALL";
                case "PASSED" -> "SUCCESS_PATTERN";
                default -> "GATE_STRESS_COST".equals(rejectCode) ? "FRICTION_FAILURE"
                        : ("GATE_MIN_TRADES".equals(rejectCode) ? "LOW_SAMPLE" : "OVERFIT_TRAP");
            };
            String paramsNote = !resolvedMutatedParams.isEmpty() ? (" params=" + resolvedMutatedParams) : "";
            String memorySummary = "Gen " + nextGen + " (" + finalVerdict + ", MT5-Receipt): "
                    + (rejectDetail != null ? rejectDetail : ("fitness=" + round4(fitnessScore))) + paramsNote;
            String memoryRule = "PASSED".equals(finalVerdict)
                    ? "保留该有效结构并继续邻域稳健性探索" + paramsNote
                    : "规避 " + (rejectCode != null ? rejectCode : finalVerdict) + paramsNote;
            Map<String, Object> reflectPayload = new LinkedHashMap<>();
            reflectPayload.put("target_slot", campaign.evolutionLevel());
            reflectPayload.put("final_verdict", finalVerdict);
            if (rejectCode != null) reflectPayload.put("reject_code", rejectCode);
            if (rejectDetail != null) reflectPayload.put("reject_detail", rejectDetail);
            reflectPayload.put("proposed_change", proposedChangeStr);
            reflectPayload.put("mutated_params", resolvedMutatedParams);
            reflectPayload.put("provider", cfg.defaultProvider());
            if (cfg.roleModels() != null && !cfg.roleModels().isEmpty()) {
                reflectPayload.put("role_models", cfg.roleModels());
            }
            var reflectedOpt = sidecarClient.reflectTrial(reflectPayload);
            if (reflectedOpt.isPresent()) {
                Map<String, Object> rm = reflectedOpt.get();
                String rType = strVal(rm, "lesson_type", memoryLessonType);
                String rSum = strVal(rm, "summary_text", memorySummary);
                String rRule = strVal(rm, "actionable_rule", memoryRule);
                if (!rType.isBlank()) memoryLessonType = rType;
                if (!rSum.isBlank()) memorySummary = rSum;
                if (!rRule.isBlank()) memoryRule = rRule;
            }
            List<String> memTags = new ArrayList<>();
            memTags.add(campaign.evolutionLevel());
            memTags.add(rejectCode != null ? rejectCode : "PASSED");
            resolvedMutatedParams.keySet().stream().limit(3).forEach(memTags::add);

            AlphaRsiDtos.EvolutionMemoryRecord memory = new AlphaRsiDtos.EvolutionMemoryRecord(
                    "mem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    campaignId,
                    trialId,
                    campaign.symbol(),
                    memoryLessonType,
                    memTags,
                    memorySummary,
                    memoryRule,
                    "PASSED".equals(finalVerdict) ? 0.90 : 0.75,
                    now
            );

            String bestTrialId = campaign.bestTrialId();
            Double bestFitnessObj = campaign.bestFitnessScore();
            double prevBestFitness = bestFitnessObj != null ? bestFitnessObj : 0.0;
            boolean improved = "PASSED".equals(finalVerdict) && (bestFitnessObj == null || fitnessScore > prevBestFitness);
            if (improved) {
                bestTrialId = trialId;
                bestFitnessObj = fitnessScore;
            }
            final String resolvedBestTrialId = bestTrialId;
            final Double resolvedBestFitness = bestFitnessObj;
            final boolean resolvedImproved = improved;

            stopFlag = campaignStopFlags.computeIfAbsent(campaignId, k -> new java.util.concurrent.atomic.AtomicBoolean(false));

            response = store.inTransaction(() -> {
                if (normalizedJobId != null) {
                    AlphaRsiDtos.TrialRecord dup = store.findTrialByMt5JobId(campaignId, normalizedJobId);
                    if (dup != null) {
                        return new AlphaRsiDtos.TesterReceiptResponse(dup, campaign.status(), false);
                    }
                    store.consumePendingDispatch(normalizedJobId);
                }
                store.appendTrial(trial);
                store.incrementProfileCumulativeTrials(profile.profileId(), now);
                store.appendMemory(memory);

                // WP-2.3: Automatically create/idempotently reuse BACKTEST_PASS candidate for real MT5 Tester PASSED receipts
                if ("PASSED".equals(finalVerdict) && normalizedJobId != null) {
                    if (store.findPromotionByTrialId(trialId) == null) {
                        String promoId = "promo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                                promoId,
                                trialId,
                                profile.profileId(),
                                campaign.symbol(),
                                "BACKTEST_PASS",
                                null,
                                null,
                                Map.of(),
                                null,
                                null,
                                0,
                                null,
                                "通过隔离 MT5 四道硬闸门 (Job=" + normalizedJobId + ")",
                                null,
                                null,
                                now,
                                now,
                                null,
                                null,
                                campaign.strategyVersionId()
                        ));
                    }
                }

                Map<String, Object> budget = campaign.budgetConfig() != null ? campaign.budgetConfig() : Map.of();
                int patience = intVal(budget, "earlyStopPatience", cfg.earlyStopPatience());
                int maxTokens = intVal(budget, "maxTotalTokens", cfg.maxTotalTokens());
                int maxWallMin = intVal(budget, "maxWallTimeMin", cfg.maxWallTimeMin() != null ? cfg.maxWallTimeMin() : 120);
                int consecutiveNoImprove = computeConsecutiveNoImprove(store.listTrials(campaignId), resolvedBestTrialId);
                double elapsedMin = Math.max(0.0, (now - campaign.createdAtUtcMs()) / 60_000.0);

                boolean stopped = stopFlag.get();
                boolean tokenExceeded = campaign.tokenUsageTotal() >= maxTokens;
                boolean wallExceeded = maxWallMin > 0 && elapsedMin >= maxWallMin;
                boolean earlyStopped = !resolvedImproved && consecutiveNoImprove >= patience;
                boolean reachedMax = nextGen >= campaign.maxGenerations();

                String nextStatus;
                String statusNote;
                if (stopped) {
                    nextStatus = "STOPPED";
                    statusNote = "检测到人工中止指令，已停止推进下一代";
                } else if (tokenExceeded || wallExceeded) {
                    nextStatus = "BUDGET_EXCEEDED";
                    statusNote = tokenExceeded ? "Token 消耗已达预算上限，触发熔断" : "运行耗时已达预算上限，触发超时熔断";
                } else if (earlyStopped) {
                    nextStatus = "EARLY_STOPPED";
                    statusNote = "连续 " + consecutiveNoImprove + " 代无 OOS Fitness 提升（阈值 " + patience + "），自动早停收敛";
                } else if (reachedMax) {
                    nextStatus = "COMPLETED";
                    statusNote = "已达到最大代数，战役自动完成";
                } else {
                    nextStatus = "RUNNING";
                    statusNote = "已接收回执并自动推进下一代";
                }

                AlphaRsiDtos.CampaignRecord updated = campaign.withRuntimeState(
                        nextGen, nextSeq, campaign.tokenUsageTotal(),
                        resolvedBestTrialId, resolvedBestFitness, nextStatus, statusNote, now, null
                );
                store.upsertCampaign(updated);
                return new AlphaRsiDtos.TesterReceiptResponse(trial, nextStatus, "RUNNING".equals(nextStatus));
            });

            // Auto-ingest trade-level OOS feature snapshot CSV returned by MT5 Tester for next-gen residual factor mining
            if (req.oosSnapshotCsv() != null && !req.oosSnapshotCsv().isBlank()) {
                try {
                    snapshotImporter.importSnapshots(new AlphaRsiDtos.ImportSnapshotsRequest(
                            "BACKTEST", "VALID", trialId, profile.profileId(), "CSV", req.oosSnapshotCsv()));
                } catch (Exception ex) {
                    log.debug("Optional OOS snapshot CSV auto-ingest skipped for trial {}: {}", trialId, ex.getMessage());
                }
            }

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
        if (req == null || req.oosTradeReturnsPct() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "oosTradeReturnsPct is required");
        }
        int iterations = req.iterations() != null ? Math.min(5000, Math.max(100, req.iterations())) : 1000;
        int blockSize = req.blockSize() != null ? Math.min(50, Math.max(1, req.blockSize())) : 5;
        double dropProb = req.missedFillProb() != null ? Math.min(0.50, Math.max(0.0, req.missedFillProb())) : 0.05;
        double dailyLimit = (req.dailyLossLimitPct() != null && req.dailyLossLimitPct() > 0) ? req.dailyLossLimitPct() : 3.0;
        double baseRisk = (req.baseRiskPerTradePct() != null && req.baseRiskPerTradePct() > 0) ? req.baseRiskPerTradePct() : 1.0;
        double targetDd99 = (req.targetDd99Pct() != null && req.targetDd99Pct() > 0) ? req.targetDd99Pct() : 12.0;
        int tradesPerDay = req.approxTradesPerDay() != null ? Math.min(200, Math.max(1, req.approxTradesPerDay())) : 4;
        int seed = req.seed() != null ? req.seed() : 42;

        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("oos_trade_returns_pct", req.oosTradeReturnsPct());
        pyPayload.put("iterations", iterations);
        pyPayload.put("block_size", blockSize);
        pyPayload.put("missed_fill_prob", dropProb);
        pyPayload.put("daily_loss_limit_pct", dailyLimit);
        pyPayload.put("base_risk_per_trade_pct", baseRisk);
        pyPayload.put("target_dd99_pct", targetDd99);
        pyPayload.put("approx_trades_per_day", tradesPerDay);
        pyPayload.put("seed", seed);
        var remoteMc = sidecarClient.runMonteCarlo(pyPayload);
        if (remoteMc.isPresent()) {
            Map<String, Object> m = remoteMc.get();
            return new AlphaRsiDtos.MonteCarloResponse(
                    intVal(m, "iterations", iterations),
                    intVal(m, "sample_trades", req.oosTradeReturnsPct().size()),
                    intVal(m, "block_size", blockSize),
                    nullableDouble(m, "missed_fill_prob") != null ? nullableDouble(m, "missed_fill_prob") : dropProb,
                    nullableDouble(m, "dd50_pct") != null ? nullableDouble(m, "dd50_pct") : 0.0,
                    nullableDouble(m, "dd95_pct") != null ? nullableDouble(m, "dd95_pct") : 0.0,
                    nullableDouble(m, "dd99_pct") != null ? nullableDouble(m, "dd99_pct") : 0.0,
                    nullableDouble(m, "max_dd_pct") != null ? nullableDouble(m, "max_dd_pct") : 0.0,
                    nullableDouble(m, "daily_loss_breach_prob") != null ? nullableDouble(m, "daily_loss_breach_prob") : 0.0,
                    nullableDouble(m, "prob_profitable") != null ? nullableDouble(m, "prob_profitable") : 0.0,
                    nullableDouble(m, "recommended_risk_per_trade_pct") != null ? nullableDouble(m, "recommended_risk_per_trade_pct") : 0.0,
                    "python-sidecar"
            );
        }

        List<Double> returns = req.oosTradeReturnsPct().stream().filter(v -> v != null && Double.isFinite(v)).toList();
        int n = returns.size();
        if (n == 0) {
            return new AlphaRsiDtos.MonteCarloResponse(iterations, 0, blockSize, dropProb, 0, 0, 0, 0, 0, 0, 0, "java-local");
        }
        java.util.Random rng = new java.util.Random(seed);
        int block = Math.min(blockSize, n);
        int numBlocks = Math.max(1, (int) Math.ceil((double) n / block));
        List<Double> maxDds = new ArrayList<>(iterations);
        int breachRuns = 0;
        int profitRuns = 0;

        for (int it = 0; it < iterations; it++) {
            double eq = 0, peak = 0, maxDd = 0, daily = 0;
            boolean breached = false;
            int emitted = 0;
            for (int b = 0; b < numBlocks && emitted < n; b++) {
                int start = rng.nextInt(n);
                for (int off = 0; off < block && emitted < n; off++) {
                    if (dropProb > 0 && rng.nextDouble() < dropProb) continue;
                    double r = returns.get((start + off) % n);
                    eq += r;
                    if (eq > peak) peak = eq;
                    if (peak - eq > maxDd) maxDd = peak - eq;
                    daily += r;
                    if (daily <= -dailyLimit) breached = true;
                    emitted++;
                    if (emitted % tradesPerDay == 0) daily = 0;
                }
            }
            maxDds.add(maxDd);
            if (breached) breachRuns++;
            if (eq > 0) profitRuns++;
        }
        maxDds.sort(Double::compareTo);
        double dd50 = quantile(maxDds, 0.50);
        double dd95 = quantile(maxDds, 0.95);
        double dd99 = quantile(maxDds, 0.99);
        double worst = round4(maxDds.get(maxDds.size() - 1));
        double recRisk = dd99 > 1e-6
                ? round4(Math.min(2.0, Math.max(0.10, baseRisk * (targetDd99 / dd99))))
                : round4(baseRisk);
        return new AlphaRsiDtos.MonteCarloResponse(
                iterations, n, block, dropProb, dd50, dd95, dd99, worst,
                round4((double) breachRuns / iterations),
                round4((double) profitRuns / iterations),
                recRisk, "java-local"
        );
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
                ? boundVersion.symbol() : req.symbol().trim().toUpperCase(Locale.ROOT);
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

        Map<String, Object> frozenSnapshot = AlphaRsiPolicyGuard.buildFrozenProfileSnapshot(boundVersion);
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
                boundVersion.searchSpaceSha256(),
                policySha,
                false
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
            Map<String, Object> mutation = proposeL1Mutation(campaign, profile, nextGen, cfg.maxMutatedParams(), req.hypothesis());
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
                gatesVerdictMap = evaluateGates(req, nextSeq, profileCumulativeN, cfg);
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


    private Map<String, Object> proposeL1Mutation(
            AlphaRsiDtos.CampaignRecord campaign,
            AlphaRsiDtos.EaProfileRecord profile,
            int generation,
            int maxMutatedParams,
            Map<String, Object> hypothesis) {
        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("symbol", campaign.symbol());
        pyPayload.put("dataset_role", campaign.datasetRole());
        pyPayload.put("generation", generation);
        pyPayload.put("base_set_content", profile.baseSetContent());
        pyPayload.put("param_bounds", profile.paramBounds());
        pyPayload.put("max_mutated_params", maxMutatedParams);
        if (hypothesis != null) pyPayload.put("hypothesis", hypothesis);

        var remote = sidecarClient.proposeL1(pyPayload);
        if (remote.isPresent()) {
            return remote.get();
        }
        log.warn("Python AI Harness unavailable for propose-l1, using deterministic Java fallback");
        String fallbackDiff = "--- base.set (" + campaign.symbol() + ")\n+++ gen_" + generation + ".set\n; java deterministic fallback";
        return Map.of(
                "mutation_diff_text", fallbackDiff,
                "artifact_sha256", sha256Hex(profile.baseSetContent() + "\n;gen=" + generation),
                "rationale", "Java deterministic L1 fallback for gen " + generation
        );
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
                        "ACTIVE", ver.createdAtUtcMs(), ver.createdAtUtcMs(), ver.versionId()
                );
            }
        }
        if (c.legacyUnverified()) {
            throw new BizException(ErrorCode.CONFLICT,
                    "红线拦截：历史未核验战役 (" + c.campaignId() + ", LEGACY_UNVERIFIED) 缺少冻结策略版本快照，仅允许只读审计，禁止自动继承或继续执行。");
        }
        return store.getProfile(c.profileId());
    }

    /**
     * Collects history trials for optimizer guidance strictly within the SAME immutable strategyVersionId
     * and compatible search space / baseSet / symbol / level / datasetVersion (Doc 23 §4.1–§4.2).
     */
    List<AlphaRsiDtos.TrialRecord> collectCompatibleVersionHistory(
            AlphaRsiDtos.CampaignRecord current,
            List<AlphaRsiDtos.TrialRecord> currentCampaignTrials,
            int limit) {
        List<AlphaRsiDtos.TrialRecord> out = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        if (currentCampaignTrials != null) {
            for (AlphaRsiDtos.TrialRecord t : currentCampaignTrials) {
                if (out.size() >= limit) return out;
                if (seen.add(t.trialId())) {
                    out.add(t);
                }
            }
        }
        if (current == null
                || current.legacyUnverified()
                || current.strategyVersionId() == null
                || current.strategyVersionId().isBlank()
                || out.size() >= limit) {
            return out;
        }
        for (AlphaRsiDtos.CampaignRecord sibling : store.listCampaignsByVersion(current.strategyVersionId())) {
            if (sibling.campaignId().equals(current.campaignId()) || sibling.legacyUnverified()) {
                continue;
            }
            if (!isCompatibleSiblingCampaign(current, sibling)) {
                continue;
            }
            for (AlphaRsiDtos.TrialRecord tr : store.listTrials(sibling.campaignId())) {
                if (out.size() >= limit) return out;
                if (tr.strategyVersionId() != null && !current.strategyVersionId().equals(tr.strategyVersionId())) {
                    continue;
                }
                if (seen.add(tr.trialId())) {
                    out.add(tr);
                }
            }
        }
        return out;
    }

    private static boolean isCompatibleSiblingCampaign(
            AlphaRsiDtos.CampaignRecord a,
            AlphaRsiDtos.CampaignRecord b) {
        if (a == null || b == null) return false;
        if (!java.util.Objects.equals(a.strategyVersionId(), b.strategyVersionId())) return false;
        if (!java.util.Objects.equals(a.symbol(), b.symbol())) return false;
        if (!java.util.Objects.equals(a.evolutionLevel(), b.evolutionLevel())) return false;
        if (!java.util.Objects.equals(a.baseSetSha256(), b.baseSetSha256())) return false;
        if (!java.util.Objects.equals(a.searchSpaceSha256(), b.searchSpaceSha256())) return false;
        if (!java.util.Objects.equals(a.policySha256(), b.policySha256())) return false;
        return java.util.Objects.equals(a.datasetVersionSha256(), b.datasetVersionSha256());
    }

    private static int computeConsecutiveNoImprove(List<AlphaRsiDtos.TrialRecord> trialsDesc, String bestTrialId) {
        if (trialsDesc == null || trialsDesc.isEmpty()) return 0;
        int count = 0;
        for (AlphaRsiDtos.TrialRecord t : trialsDesc) {
            if (bestTrialId != null && bestTrialId.equals(t.trialId())) {
                break;
            }
            count++;
        }
        return count;
    }

    private static int computeConsecutiveCompileFailures(List<AlphaRsiDtos.TrialRecord> trialsDesc) {
        if (trialsDesc == null || trialsDesc.isEmpty()) return 0;
        int count = 0;
        for (AlphaRsiDtos.TrialRecord t : trialsDesc) {
            if ("FAILED_COMPILE".equals(t.finalVerdict())) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }

    private static int computeConsecutivePrescreenFailures(List<AlphaRsiDtos.TrialRecord> trialsDesc) {
        if (trialsDesc == null || trialsDesc.isEmpty()) return 0;
        int count = 0;
        for (AlphaRsiDtos.TrialRecord t : trialsDesc) {
            if (t.rejectCode() != null && t.rejectCode().startsWith("PRESCREEN_")) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }

    private Map<String, Object> evaluateGates(
            AlphaRsiDtos.StepCampaignRequest req,
            int totalTrialsN,
            int profileCumulativeN,
            AlphaRsiDtos.HarnessConfig cfg) {
        return evaluateGates(req, totalTrialsN, profileCumulativeN, cfg, 0.0, 1);
    }

    private Map<String, Object> evaluateGates(
            AlphaRsiDtos.StepCampaignRequest req,
            int totalTrialsN,
            int profileCumulativeN,
            AlphaRsiDtos.HarnessConfig cfg,
            double extraCostRPerTrade,
            int ruleComplexityCount) {
        double pathSmoothness = computePathSmoothness(req.oosTradeReturns());
        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("oos_trades", req.oosTrades());
        pyPayload.put("is_expectancy", req.isExpectancy());
        pyPayload.put("oos_expectancy", req.oosExpectancy());
        pyPayload.put("wfa_profitable_fold_ratio", req.wfaProfitableFoldRatio());
        pyPayload.put("stress_expectancy", req.stressExpectancy());
        pyPayload.put("stress_pf", req.stressPf());
        pyPayload.put("center_fitness", req.centerFitness());
        pyPayload.put("plateau_neighbor_avg_fitness", req.plateauNeighborAvgFitness());
        pyPayload.put("plateau_has_cliff_loss", req.plateauHasCliffLoss());
        pyPayload.put("oos_calmar", req.oosCalmar());
        pyPayload.put("oos_pf", req.oosPf());
        pyPayload.put("dd_penalty", req.ddPenalty() != null ? req.ddPenalty() : 1.0);
        pyPayload.put("total_trials_n", totalTrialsN);
        pyPayload.put("profile_cumulative_trials_n", profileCumulativeN);
        pyPayload.put("path_smoothness", pathSmoothness);
        pyPayload.put("extra_cost_r_per_trade", Math.max(0.0, extraCostRPerTrade));
        pyPayload.put("rule_complexity_count", Math.max(1, ruleComplexityCount));
        if (req.oosTradeReturns() != null) pyPayload.put("oos_trade_returns", req.oosTradeReturns());
        if (req.maxCorrExisting() != null) pyPayload.put("max_corr_existing", req.maxCorrExisting());
        if (req.skipPlateau() != null) pyPayload.put("skip_plateau", req.skipPlateau());
        Map<String, Object> policyPayload = new LinkedHashMap<>();
        policyPayload.put("min_oos_trades", cfg.minOosTrades());
        policyPayload.put("min_wfa_profitable_fold_ratio", cfg.minWfaProfitableFoldRatio());
        policyPayload.put("min_oos_is_expectancy_ratio", cfg.minOosIsExpectancyRatio());
        policyPayload.put("min_stress_pf", cfg.minStressPf());
        policyPayload.put("min_plateau_retention", cfg.minPlateauRetention());
        policyPayload.put("max_mutated_params", cfg.maxMutatedParams());
        policyPayload.put("trim_top_fraction", cfg.trimTopFraction() != null ? cfg.trimTopFraction() : 0.02);
        policyPayload.put("trim_min_count", cfg.trimMinCount() != null ? cfg.trimMinCount() : 3);
        policyPayload.put("max_correlation_existing", cfg.maxCorrelationExisting() != null ? cfg.maxCorrelationExisting() : 0.70);
        policyPayload.put("min_embargo_sec", cfg.minEmbargoSec() != null ? cfg.minEmbargoSec() : 3600);
        pyPayload.put("policy", policyPayload);

        var remoteGates = sidecarClient.evaluateGates(pyPayload);
        if (remoteGates.isPresent()) {
            return remoteGates.get();
        }
        log.warn("Python AI Harness unavailable for evaluate-gates, using Java deterministic gate fallback");

        // Deterministic Java fallback equivalent to gates.py
        String rejectCode = null;
        String rejectDetail = null;
        if (req.oosTrades() < cfg.minOosTrades()) {
            rejectCode = "GATE_MIN_TRADES";
            rejectDetail = "Insufficient OOS trades: " + req.oosTrades() + " < " + cfg.minOosTrades();
        }
        if (rejectCode == null && req.oosTradeReturns() != null) {
            double trimFrac = cfg.trimTopFraction() != null ? cfg.trimTopFraction() : 0.02;
            int trimMin = cfg.trimMinCount() != null ? cfg.trimMinCount() : 3;
            double trimmed = computeTrimmedExpectancy(req.oosTradeReturns(), trimFrac, trimMin);
            if (trimmed <= 0.0) {
                rejectCode = "GATE_TRIMMED_EXPECTANCY";
                rejectDetail = "Outlier-dependent OOS returns: trimmed expectancy=" + round4(trimmed) + " <= 0";
            }
        }
        double decay = req.isExpectancy() > 1e-9 ? (req.oosExpectancy() / req.isExpectancy()) : 0.0;
        if (rejectCode == null && (req.wfaProfitableFoldRatio() < cfg.minWfaProfitableFoldRatio()
                || decay < cfg.minOosIsExpectancyRatio())) {
            rejectCode = "GATE_WFA_DECAY";
            rejectDetail = "WFA decay failed";
        }
        double effStressExp = req.stressExpectancy();
        double effStressPf = req.stressPf();
        if (extraCostRPerTrade > 1e-6 && req.oosTradeReturns() != null && !req.oosTradeReturns().isEmpty()) {
            double gw = 0.0, gl = 0.0, sum = 0.0;
            int cnt = 0;
            for (Double rObj : req.oosTradeReturns()) {
                if (rObj == null || !Double.isFinite(rObj)) continue;
                double adj = rObj - extraCostRPerTrade;
                sum += adj;
                if (adj > 0.0) gw += adj;
                else if (adj < 0.0) gl += Math.abs(adj);
                cnt++;
            }
            if (cnt > 0) {
                double cExp = sum / cnt;
                double cPf = gl > 1e-9 ? (gw / gl) : (gw > 0.0 ? 9.99 : 0.0);
                effStressExp = Math.min(effStressExp, cExp);
                effStressPf = Math.min(effStressPf, cPf);
            }
        }
        if (rejectCode == null && (effStressExp <= 0.0 || effStressPf < cfg.minStressPf())) {
            rejectCode = "GATE_STRESS_COST";
            rejectDetail = "Stress test failed";
        }
        boolean skipPlateau = Boolean.TRUE.equals(req.skipPlateau());
        double retention = req.centerFitness() > 1e-9 ? (req.plateauNeighborAvgFitness() / req.centerFitness()) : 0.0;
        if (rejectCode == null && !skipPlateau && (req.plateauHasCliffLoss() || retention < cfg.minPlateauRetention())) {
            rejectCode = "GATE_PLATEAU";
            rejectDetail = "Parameter plateau check failed";
        }
        double maxAllowedCorr = cfg.maxCorrelationExisting() != null ? cfg.maxCorrelationExisting() : 0.70;
        if (rejectCode == null && req.maxCorrExisting() != null && req.maxCorrExisting() > maxAllowedCorr) {
            rejectCode = "GATE_CORRELATION";
            rejectDetail = "Excessive correlation with active strategies: " + round4(req.maxCorrExisting()) + " > " + maxAllowedCorr;
        }
        int effN = Math.max(1, Math.max(totalTrialsN, profileCumulativeN));
        double deflated = Math.round((1.0 / (1.0 + 0.15 * Math.log(effN))) * 1_000_000.0) / 1_000_000.0;
        double ddPen = req.ddPenalty() != null ? Math.max(0.0, req.ddPenalty()) : 1.0;
        double corrPenalty = computeCorrelationPenalty(req.maxCorrExisting(), maxAllowedCorr);
        double compPenalty = 1.0 / (1.0 + 0.05 * Math.max(0, ruleComplexityCount - 3));
        double raw = Math.max(0.0, req.oosCalmar()) * Math.min(Math.max(0.0, req.oosPf()), 3.0)
                * Math.max(0.0, req.wfaProfitableFoldRatio()) * ddPen * pathSmoothness * corrPenalty * compPenalty;
        double fitness = rejectCode == null ? Math.round(raw * deflated * 1_000_000.0) / 1_000_000.0 : 0.0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", rejectCode == null);
        out.put("reject_code", rejectCode);
        out.put("reject_detail", rejectDetail);
        out.put("fitness_score", fitness);
        out.put("deflated_penalty", deflated);
        out.put("corr_penalty", corrPenalty);
        out.put("path_smoothness", pathSmoothness);
        Double oosTStat = computeOosTStat(req.oosTradeReturns());
        if (oosTStat != null) {
            out.put("oos_t_stat", oosTStat);
        }
        out.put("computed_by", "java-deterministic-fallback");
        return out;
    }

    private static Double computeOosTStat(List<Double> returns) {
        if (returns == null) return null;
        List<Double> xs = returns.stream().filter(v -> v != null && Double.isFinite(v)).toList();
        int n = xs.size();
        if (n < 6) return null;
        double mean = xs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double sumSq = 0.0;
        for (double x : xs) {
            double d = x - mean;
            sumSq += d * d;
        }
        double var = sumSq / Math.max(1, n - 1);
        if (var <= 1e-12) {
            return Math.abs(mean) <= 1e-12 ? 0.0 : (mean > 0 ? 9.99 : -9.99);
        }
        return round4((mean / Math.sqrt(var)) * Math.sqrt(n));
    }

    private static double computeCorrelationPenalty(Double maxCorrExisting, double maxAllowedCorr) {
        if (maxCorrExisting == null || maxCorrExisting <= maxAllowedCorr) return 1.0;
        if (maxCorrExisting >= 1.0 || maxAllowedCorr >= 1.0) return 0.0;
        return Math.round(Math.max(0.0, 1.0 - (maxCorrExisting - maxAllowedCorr) / (1.0 - maxAllowedCorr)) * 1_000_000.0) / 1_000_000.0;
    }

    private static double computePathSmoothness(List<Double> returns) {
        if (returns == null || returns.size() < 4) return 1.0;
        double eq = 0.0;
        List<Double> curve = new ArrayList<>(returns.size());
        for (Double r : returns) {
            if (r != null && Double.isFinite(r)) {
                eq += r;
                curve.add(eq);
            }
        }
        int n = curve.size();
        if (n < 4) return 1.0;
        double meanX = (n - 1) / 2.0;
        double meanY = curve.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double cov = 0.0, varX = 0.0, varY = 0.0;
        for (int i = 0; i < n; i++) {
            double dx = i - meanX;
            double dy = curve.get(i) - meanY;
            cov += dx * dy;
            varX += dx * dx;
            varY += dy * dy;
        }
        if (varX <= 1e-12 || varY <= 1e-12) return 1.0;
        double r = cov / Math.sqrt(varX * varY);
        return Math.round(Math.max(0.25, Math.min(1.0, r > 0 ? r * r : 0.25)) * 1_000_000.0) / 1_000_000.0;
    }


    private static double computeTrimmedExpectancy(List<Double> returns, double trimFraction, int minTrimCount) {
        if (returns == null || returns.isEmpty()) return 0.0;
        int trimK = Math.max(minTrimCount, (int) Math.ceil(returns.size() * trimFraction));
        if (trimK >= returns.size()) return 0.0;
        List<Double> sorted = new ArrayList<>(returns);
        sorted.sort(Double::compareTo);
        double sum = 0.0;
        int kept = sorted.size() - trimK;
        for (int i = 0; i < kept; i++) sum += sorted.get(i);
        return sum / kept;
    }

    AlphaRsiDtos.TrialRecord selectEliteParentTrial(
            AlphaRsiDtos.CampaignRecord campaign,
            List<AlphaRsiDtos.TrialRecord> historyTrials,
            int consecutiveNoImprove) {
        List<AlphaRsiDtos.TrialRecord> passed = historyTrials.stream()
                .filter(t -> "PASSED".equals(t.finalVerdict())
                        && t.artifactContent() != null && !t.artifactContent().isBlank()
                        && t.fitnessScore() != null && Double.isFinite(t.fitnessScore()) && t.fitnessScore() > 0.0)
                .toList();
        if (!passed.isEmpty()) {
            List<AlphaRsiDtos.TrialRecord> paretoFront = computeParetoFront(passed);
            List<AlphaRsiDtos.TrialRecord> pool = !paretoFront.isEmpty() ? paretoFront : passed;
            if (consecutiveNoImprove >= 2 && pool.size() > 1) {
                // Escape local optima by rotating across Pareto front ordered by crowding distance (+1 step per stalled gen)
                List<AlphaRsiDtos.TrialRecord> diverse = orderByCrowdingDistanceDesc(pool);
                int idx = Math.floorMod(consecutiveNoImprove - 2, diverse.size());
                return diverse.get(idx);
            }
            return pool.stream()
                    .max(java.util.Comparator.comparingDouble(t -> t.fitnessScore() != null ? t.fitnessScore() : 0.0))
                    .orElse(pool.get(0));
        }
        return (campaign.bestTrialId() != null && !campaign.bestTrialId().isBlank())
                ? store.getTrial(campaign.bestTrialId())
                : null;
    }

    private static double[] extractObjectives3d(AlphaRsiDtos.TrialRecord t) {
        double fit = (t.fitnessScore() != null && Double.isFinite(t.fitnessScore())) ? t.fitnessScore() : 0.0;
        Double wfaVal = t.oosMetrics() != null ? nullableDouble(t.oosMetrics(), "wfa_profitable_fold_ratio") : null;
        double wfa = (wfaVal != null && Double.isFinite(wfaVal)) ? wfaVal : 0.0;
        Double spfVal = t.stressMetrics() != null ? nullableDouble(t.stressMetrics(), "pf") : null;
        double spf = (spfVal != null && Double.isFinite(spfVal)) ? spfVal : 0.0;
        return new double[]{fit, wfa, spf};
    }

    static List<AlphaRsiDtos.TrialRecord> computeParetoFront(List<AlphaRsiDtos.TrialRecord> trials) {
        if (trials == null || trials.isEmpty()) return List.of();
        List<double[]> objs = new ArrayList<>(trials.size());
        for (AlphaRsiDtos.TrialRecord t : trials) {
            objs.add(extractObjectives3d(t));
        }
        List<AlphaRsiDtos.TrialRecord> front = new ArrayList<>();
        for (int i = 0; i < trials.size(); i++) {
            double[] a = objs.get(i);
            boolean dominated = false;
            for (int j = 0; j < trials.size(); j++) {
                if (i == j) continue;
                double[] b = objs.get(j);
                if (b[0] >= a[0] && b[1] >= a[1] && b[2] >= a[2]
                        && (b[0] > a[0] || b[1] > a[1] || b[2] > a[2])) {
                    dominated = true;
                    break;
                }
            }
            if (!dominated) {
                front.add(trials.get(i));
            }
        }
        return front;
    }

    private static List<AlphaRsiDtos.TrialRecord> orderByCrowdingDistanceDesc(List<AlphaRsiDtos.TrialRecord> front) {
        int m = front.size();
        if (m <= 2) return front;
        double[][] objs = new double[m][3];
        for (int i = 0; i < m; i++) {
            objs[i] = extractObjectives3d(front.get(i));
        }
        double[] dist = new double[m];
        for (int dim = 0; dim < 3; dim++) {
            final int d = dim;
            List<Integer> idxOrder = new ArrayList<>(m);
            for (int i = 0; i < m; i++) idxOrder.add(i);
            idxOrder.sort(java.util.Comparator.comparingDouble(i -> objs[i][d]));
            dist[idxOrder.get(0)] = Double.POSITIVE_INFINITY;
            dist[idxOrder.get(m - 1)] = Double.POSITIVE_INFINITY;
            double span = objs[idxOrder.get(m - 1)][d] - objs[idxOrder.get(0)][d];
            if (span <= 1e-12) continue;
            for (int k = 1; k < m - 1; k++) {
                int cur = idxOrder.get(k);
                if (Double.isFinite(dist[cur])) {
                    dist[cur] += (objs[idxOrder.get(k + 1)][d] - objs[idxOrder.get(k - 1)][d]) / span;
                }
            }
        }
        List<Integer> ranked = new ArrayList<>(m);
        for (int i = 0; i < m; i++) ranked.add(i);
        ranked.sort((a, b) -> {
            int cmp = Double.compare(dist[b], dist[a]);
            return cmp != 0 ? cmp : Double.compare(objs[b][0], objs[a][0]);
        });
        List<AlphaRsiDtos.TrialRecord> out = new ArrayList<>(m);
        for (int i : ranked) out.add(front.get(i));
        return out;
    }

    private Double computeMaxCorrelationWithActiveStrategies(
            String symbol, String currentTrialId, List<Double> candidateReturns) {
        if (candidateReturns == null || candidateReturns.size() < 10) {
            return null;
        }
        double maxCorr = -1.0;
        boolean compared = false;
        for (AlphaRsiDtos.CandidatePromotionRecord promo : store.listPromotions()) {
            if (!symbol.equalsIgnoreCase(promo.symbol()) || currentTrialId.equals(promo.trialId())) {
                continue;
            }
            if (!Set.of("OOS_PASS", "DEMO_OBSERVE", "APPROVED_EXPORT").contains(promo.stage())) {
                continue;
            }
            AlphaRsiDtos.TrialRecord other = store.getTrial(promo.trialId());
            if (other == null || other.oosMetrics() == null) {
                continue;
            }
            Object rawList = other.oosMetrics().get("trade_returns_pct");
            if (!(rawList instanceof List<?> list) || list.size() < 10) {
                continue;
            }
            List<Double> otherReturns = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Number n && Double.isFinite(n.doubleValue())) {
                    otherReturns.add(n.doubleValue());
                }
            }
            int len = Math.min(candidateReturns.size(), otherReturns.size());
            if (len < 10) continue;
            double corr = pearsonCorrelation(candidateReturns.subList(0, len), otherReturns.subList(0, len));
            maxCorr = Math.max(maxCorr, corr);
            compared = true;
        }
        return compared ? round4(Math.max(0.0, maxCorr)) : null;
    }

    private static double pearsonCorrelation(List<Double> a, List<Double> b) {
        int n = Math.min(a.size(), b.size());
        if (n < 3) return 0.0;
        double ma = 0.0, mb = 0.0;
        for (int i = 0; i < n; i++) {
            ma += a.get(i);
            mb += b.get(i);
        }
        ma /= n;
        mb /= n;
        double cov = 0.0, va = 0.0, vb = 0.0;
        for (int i = 0; i < n; i++) {
            double da = a.get(i) - ma;
            double db = b.get(i) - mb;
            cov += da * db;
            va += da * da;
            vb += db * db;
        }
        if (va <= 1e-12 || vb <= 1e-12) return 0.0;
        return Math.max(-1.0, Math.min(1.0, cov / Math.sqrt(va * vb)));
    }

    private double estimateExtraSlippageCostR(String symbol, Long magicNumber) {
        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(symbol, "ALL", magicNumber, "EXECUTED", null, null);
        if (snaps.size() < 10) return 0.0;
        AlphaRsiDtos.AttributionSummary summary = AlphaRsiLocalAnalytics.computeSummary(snaps);
        Double deltaPips = summary.liveVsBacktestSlippageDeltaPips();
        if (deltaPips == null || deltaPips <= 0.0) return 0.0;
        double avgAtrM1 = snaps.stream()
                .map(AlphaRsiDtos.SnapshotRecord::atrM1Pips)
                .filter(v -> v != null && Double.isFinite(v) && v > 0.1)
                .mapToDouble(Double::doubleValue)
                .average()
                .orElse(0.0);
        if (avgAtrM1 <= 0.1) return 0.0;
        // Convert extra round-trip slippage pips into conservative R-multiple cost capped at 0.35R
        return round4(Math.min(0.35, deltaPips / Math.max(1.0, avgAtrM1 * 2.0)));
    }
}
