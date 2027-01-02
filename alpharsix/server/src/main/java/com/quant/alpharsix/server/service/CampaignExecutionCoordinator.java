package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.FORBIDDEN_ROLES;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.asMap;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.intVal;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.longVal;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.sha256Hex;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.strVal;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.toStringList;

/**
 * Dual-loop candidate generation payload builder, Stage-0 prescreen handler, and MT5 Tester job
 * dispatcher extracted from {@link AlphaRsiCampaignOrchestrator} (Architecture Refactoring Plan P1-A4).
 *
 * <p>Does NOT own campaign locks, executor pools, or SSE broadcasting; all lifecycle/lock transitions
 * are routed back to the single orchestrator owner via {@link OrchestrationCallbacks}.</p>
 */
@Slf4j
final class CampaignExecutionCoordinator {

    static final int MAX_CONSECUTIVE_COMPILE_RETRIES = 3;
    static final int MAX_CONSECUTIVE_PRESCREEN_RETRIES = 3;

    interface OrchestrationCallbacks {
        AlphaRsiDtos.EaProfileRecord resolveFrozenProfile(AlphaRsiDtos.CampaignRecord campaign);
        void markCampaignTerminalLocked(String campaignId, String status, String reason, long tokenTotal, long ts);
        void updateCampaignLocked(String campaignId, UnaryOperator<AlphaRsiDtos.CampaignRecord> updater, boolean cleanupMemory);
        void broadcastCampaignState(String campaignId, String status, String message, long updatedAtUtcMs);
        void scheduleNextGeneration(String campaignId, AtomicBoolean stopFlag, String actor);
        void onOrchestrationFinished(String campaignId);
    }

    private final AlphaRsiStore store;
    private final AlpharsixPortalContext portalContext;
    private final AlphaRsiSidecarClient sidecarClient;
    private final AlphaRsiPolicyGuard policyGuard;
    private final CampaignCandidatePlanner candidatePlanner;

    CampaignExecutionCoordinator(
            AlphaRsiStore store,
            AlpharsixPortalContext portalContext,
            AlphaRsiSidecarClient sidecarClient,
            AlphaRsiPolicyGuard policyGuard,
            CampaignCandidatePlanner candidatePlanner) {
        this.store = store;
        this.portalContext = portalContext;
        this.sidecarClient = sidecarClient;
        this.policyGuard = policyGuard;
        this.candidatePlanner = candidatePlanner;
    }

    void runDualLoopOrchestration(
            String campaignId,
            AtomicBoolean stopFlag,
            String actor,
            OrchestrationCallbacks callbacks) {
        try {
            if (stopFlag.get()) {
                return;
            }
            AlphaRsiDtos.CampaignRecord c = store.getCampaign(campaignId);
            if (c == null || "STOPPED".equals(c.status())) {
                return;
            }
            AlphaRsiDtos.EaProfileRecord profile = callbacks.resolveFrozenProfile(c);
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
            int consecutiveNoImprove = CampaignCandidatePlanner.computeConsecutiveNoImprove(historyTrials, c.bestTrialId());
            int consecutiveCompileFails = CampaignCandidatePlanner.computeConsecutiveCompileFailures(historyTrials);
            if (consecutiveCompileFails >= MAX_CONSECUTIVE_COMPILE_RETRIES) {
                long ts = System.currentTimeMillis();
                String reason = "连续 " + consecutiveCompileFails + " 次 MT5 编译自愈失败（上限 "
                        + MAX_CONSECUTIVE_COMPILE_RETRIES + "），停止继续下发以防空耗";
                callbacks.markCampaignTerminalLocked(campaignId, "FAILED", reason, c.tokenUsageTotal(), ts);
                callbacks.broadcastCampaignState(campaignId, "FAILED", reason, ts);
                return;
            }
            double elapsedMin = Math.max(0.0, (System.currentTimeMillis() - c.createdAtUtcMs()) / 60_000.0);
            if (c.tokenUsageTotal() >= maxTokens || (maxWallMin > 0 && elapsedMin >= maxWallMin)) {
                long ts = System.currentTimeMillis();
                String reason = c.tokenUsageTotal() >= maxTokens
                        ? "Token 消耗已达预算上限，停止下发新候选"
                        : "运行耗时已达预算上限，停止下发新候选";
                callbacks.markCampaignTerminalLocked(campaignId, "BUDGET_EXCEEDED", reason, c.tokenUsageTotal(), ts);
                callbacks.broadcastCampaignState(campaignId, "BUDGET_EXCEEDED", reason, ts);
                return;
            }

            AlphaRsiDtos.TrialRecord parentBestTrial = candidatePlanner.selectEliteParentTrial(c, historyTrials, consecutiveNoImprove);
            String effectiveBaseSet = profile.baseSetContent() != null ? profile.baseSetContent() : "";

            // P1-3: Optional unmutated baseline anchor (runs as Gen 1 with isBaseline=true; never mutates or promotes)
            boolean requireBaseline = Boolean.TRUE.equals(budgetCfg.get("requireBaselineAnchor"));
            boolean hasBaseline = historyTrials.stream().anyMatch(CampaignCandidatePlanner::isBaselineTrial);
            if (requireBaseline && !hasBaseline) {
                Map<String, Object> baseHyp = Map.of(
                        "isBaseline", true,
                        "title", "Baseline Anchor (Unmutated Base)",
                        "proposed_change", "Evaluate unmutated base.set as OOS improvement reference"
                );
                String baseJobId = dispatchToMt5Tester(
                        campaignId, c, profile, cfg, null, "L1_SET", effectiveBaseSet,
                        "; Baseline Anchor (unmutated base.set)", Map.of(), baseHyp, null,
                        List.of(), 0L, true);
                String baseMsg = "正在执行未变异基线锚点评测 (Baseline Anchor)"
                        + (baseJobId != null ? " · Job=" + baseJobId : "");
                final long baseTs = System.currentTimeMillis();
                final String finalBaseJobId = baseJobId;
                callbacks.updateCampaignLocked(campaignId, latest -> {
                    if (stopFlag.get() || "STOPPED".equals(latest.status())) {
                        return null;
                    }
                    return latest.withRuntimeState(
                            latest.currentGeneration(), latest.totalTrialsN(), latest.tokenUsageTotal(),
                            latest.bestTrialId(), latest.bestFitnessScore(), "RUNNING", baseMsg, baseTs, finalBaseJobId
                    );
                }, false);
                callbacks.broadcastCampaignState(campaignId, "RUNNING", baseMsg, baseTs);
                return;
            }

            if ("L1_SET".equals(canonicalLevel)
                    && parentBestTrial != null
                    && parentBestTrial.artifactContent() != null
                    && !parentBestTrial.artifactContent().isBlank()) {
                effectiveBaseSet = parentBestTrial.artifactContent();
            }

            Map<String, Object> pyPayload = buildDualLoopPayload(
                    c, profile, canonicalLevel, cfg, historyTrials, parentBestTrial, effectiveBaseSet,
                    consecutiveNoImprove, consecutiveCompileFails, maxTokens, maxWallMin, patience, elapsedMin);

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
                callbacks.markCampaignTerminalLocked(campaignId, "BUDGET_EXCEEDED", reason, updatedTokenTotal, ts);
                callbacks.broadcastCampaignState(campaignId, "BUDGET_EXCEEDED", reason, ts);
                return;
            }

            // Stage 0 counterfactual prescreen / guardrail short-circuit
            if (!m.isEmpty() && Boolean.FALSE.equals(m.get("awaiting_mt5_harness"))) {
                handlePrescreenShortCircuit(
                        campaignId, c, m, parentBestTrial, proposedMutationType, proposedDiffText,
                        proposedArtifact, proposedMutatedParams, proposedHypothesis, proposedTraceSha,
                        addedTokens, updatedTokenTotal, consecutiveNoImprove, patience, stopFlag, actor, callbacks);
                return;
            }

            // P2 Experiment Fingerprint Cache (Doc 24 §4.2): reuse verified TRAIN_VALID MT5 evidence
            // for identical version/manifest/artifact/window/policy while preserving full ledger N discipline.
            String proposedArtifactSha = sha256Hex(proposedArtifact != null ? proposedArtifact : "");
            AlphaRsiDtos.TrialRecord cachedTrial = candidatePlanner.findVerifiedCachedTrial(c, historyTrials, proposedArtifactSha);
            if (cachedTrial != null) {
                handleExperimentCacheHit(
                        campaignId, c, profile, cachedTrial, parentBestTrial, proposedMutationType,
                        proposedDiffText, proposedArtifact, proposedArtifactSha, proposedMutatedParams,
                        proposedHypothesis, proposedTraceSha, addedTokens, updatedTokenTotal,
                        consecutiveNoImprove, patience, stopFlag, actor, callbacks);
                return;
            }

            String activeJobId = dispatchToMt5Tester(
                    campaignId, c, profile, cfg, parentBestTrial, proposedMutationType, proposedArtifact,
                    proposedDiffText, proposedMutatedParams, proposedHypothesis, proposedTraceSha,
                    mutatedParamKeys, addedTokens, false);
            if (activeJobId != null) {
                statusMsg = statusMsg + " · Job=" + activeJobId;
            }

            final long ts = System.currentTimeMillis();
            final long finalAddedTokens = addedTokens;
            final String finalStatusMsg = statusMsg;
            final String finalActiveJobId = activeJobId;
            callbacks.updateCampaignLocked(campaignId, latest -> {
                if (stopFlag.get() || "STOPPED".equals(latest.status())) {
                    return null;
                }
                return latest.withRuntimeState(
                        latest.currentGeneration(), latest.totalTrialsN(), latest.tokenUsageTotal() + finalAddedTokens,
                        latest.bestTrialId(), latest.bestFitnessScore(), "RUNNING", finalStatusMsg, ts, finalActiveJobId
                );
            }, false);
            callbacks.broadcastCampaignState(campaignId, "RUNNING", finalStatusMsg, ts);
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
                callbacks.updateCampaignLocked(campaignId, latest -> {
                    if ("STOPPED".equals(latest.status()) || "COMPLETED".equals(latest.status())) {
                        return null;
                    }
                    return latest.withRuntimeState(
                            latest.currentGeneration(), latest.totalTrialsN(), latest.tokenUsageTotal(),
                            latest.bestTrialId(), latest.bestFitnessScore(), "FAILED", failReason, ts, null
                    );
                }, false);
                callbacks.broadcastCampaignState(campaignId, "FAILED", failReason, ts);
            }
        } finally {
            callbacks.onOrchestrationFinished(campaignId);
        }
    }

    private Map<String, Object> buildDualLoopPayload(
            AlphaRsiDtos.CampaignRecord c,
            AlphaRsiDtos.EaProfileRecord profile,
            String canonicalLevel,
            AlphaRsiDtos.HarnessConfig cfg,
            List<AlphaRsiDtos.TrialRecord> historyTrials,
            AlphaRsiDtos.TrialRecord parentBestTrial,
            String effectiveBaseSet,
            int consecutiveNoImprove,
            int consecutiveCompileFails,
            int maxTokens,
            int maxWallMin,
            int patience,
            double elapsedMin) {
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
        if (c.timeframe() != null && !c.timeframe().isBlank()) {
            pyPayload.put("timeframe", c.timeframe());
        }
        if (c.targetParamKeys() != null && !c.targetParamKeys().isEmpty()) {
            pyPayload.put("target_param_keys", c.targetParamKeys());
        }
        if (c.researchPrompt() != null && !c.researchPrompt().isBlank()) {
            pyPayload.put("research_prompt", c.researchPrompt());
        }
        pyPayload.put("research_mode", c.researchMode() != null && !c.researchMode().isBlank() ? c.researchMode() : "AUTO");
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

        List<AlphaRsiDtos.TrialRecord> compatibleHistory = candidatePlanner.collectCompatibleVersionHistory(c, historyTrials, 30);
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
            if (tr.gatesVerdict() != null && !tr.gatesVerdict().isEmpty()) {
                item.put("gates_verdict", tr.gatesVerdict());
            }
            Map<String, Object> mergedParams = new LinkedHashMap<>();
            if ("L1_SET".equals(canonicalLevel)
                    && tr.artifactContent() != null
                    && !tr.artifactContent().isBlank()
                    && profile.paramBounds() != null
                    && !profile.paramBounds().isEmpty()) {
                mergedParams.putAll(parseFullBoundedParams(tr.artifactContent(), profile.paramBounds()));
            }
            if (tr.mutatedParams() != null && !tr.mutatedParams().isEmpty()) {
                mergedParams.putAll(tr.mutatedParams());
            }
            if (!mergedParams.isEmpty()) {
                item.put("params", mergedParams);
            }
            pastTrialsPayload.add(item);
        }
        if (!pastTrialsPayload.isEmpty()) {
            pyPayload.put("past_trials", pastTrialsPayload);
        }

        Map<String, Object> seedDiag = new LinkedHashMap<>();
        if (c.seedDiagnosisId() != null && !c.seedDiagnosisId().isBlank()) {
            AlphaRsiDtos.DiagnosisRecord diag = store.getDiagnosis(c.seedDiagnosisId());
            if (diag != null) {
                seedDiag.put("diagnosis_id", diag.diagnosisId());
                seedDiag.put("findings", diag.findings());
                seedDiag.put("hypotheses", diag.hypotheses());
            }
        }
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
                pyPayload.put("prescreen_snapshots", snapMaps);
            }
        }
        if (!seedDiag.isEmpty()) {
            pyPayload.put("seed_diagnosis", seedDiag);
        }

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
        for (AlphaRsiDtos.EvolutionMemoryRecord mem : store.listMemories(c.campaignId(), 50)) {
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
        return pyPayload;
    }

    private void handlePrescreenShortCircuit(
            String campaignId,
            AlphaRsiDtos.CampaignRecord c,
            Map<String, Object> m,
            AlphaRsiDtos.TrialRecord parentBestTrial,
            String proposedMutationType,
            String proposedDiffText,
            String proposedArtifact,
            Map<String, Object> proposedMutatedParams,
            Map<String, Object> proposedHypothesis,
            String proposedTraceSha,
            long addedTokens,
            long updatedTokenTotal,
            int consecutiveNoImprove,
            int patience,
            AtomicBoolean stopFlag,
            String actor,
            OrchestrationCallbacks callbacks) {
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
        int consecutivePrescreen = CampaignCandidatePlanner.computeConsecutivePrescreenFailures(store.listTrials(campaignId));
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
        final String finalNextStatus = nextStatus;
        final String finalNote = note;
        callbacks.updateCampaignLocked(campaignId, latest -> latest.withRuntimeState(
                nextGen, nextSeq, Math.max(latest.tokenUsageTotal(), updatedTokenTotal),
                latest.bestTrialId(), latest.bestFitnessScore(), finalNextStatus, finalNote, ts, null
        ), !shouldContinue);
        callbacks.broadcastCampaignState(campaignId, finalNextStatus, finalNote, ts);
        if (shouldContinue) {
            callbacks.scheduleNextGeneration(campaignId, stopFlag, actor);
        }
    }

    private void handleExperimentCacheHit(
            String campaignId,
            AlphaRsiDtos.CampaignRecord c,
            AlphaRsiDtos.EaProfileRecord profile,
            AlphaRsiDtos.TrialRecord cached,
            AlphaRsiDtos.TrialRecord parentBestTrial,
            String proposedMutationType,
            String proposedDiffText,
            String proposedArtifact,
            String proposedArtifactSha,
            Map<String, Object> proposedMutatedParams,
            Map<String, Object> proposedHypothesis,
            String proposedTraceSha,
            long addedTokens,
            long updatedTokenTotal,
            int consecutiveNoImprove,
            int patience,
            AtomicBoolean stopFlag,
            String actor,
            OrchestrationCallbacks callbacks) {
        long ts = System.currentTimeMillis();
        int nextGen = c.currentGeneration() + 1;
        int nextSeq = c.totalTrialsN() + 1;
        String trialId = "trl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String fingerprint = CampaignCandidatePlanner.computeExperimentFingerprint(c, profile, proposedArtifactSha);
        Map<String, Object> guardrailReport = new LinkedHashMap<>();
        guardrailReport.put("passed", true);
        guardrailReport.put("core_manifest_sha256", profile.coreManifestSha256() != null ? profile.coreManifestSha256() : "");
        guardrailReport.put("cache_hit", true);
        guardrailReport.put("cached_from_trial_id", cached.trialId());
        guardrailReport.put("experiment_fingerprint", fingerprint);
        guardrailReport.put("independent_statistical_sample", false);
        guardrailReport.put("stage_timings_ms", Map.of(
                "cacheHit", true,
                "savedBacktestMs", Math.max(0L, cached.durationMs()),
                "totalJobMs", 1L
        ));
        String slotRel = "L2_DSL".equals(proposedMutationType)
                ? "Slots/AlphaEntryFilter.mqh"
                : ("L3_SLOT_CODE".equals(proposedMutationType) ? "Slots/AlphaExitRule.mqh" : null);
        // Ledger discipline: record cached trial with exact verified evidence; never fabricate a new independent win
        AlphaRsiDtos.TrialRecord cachedRecord = new AlphaRsiDtos.TrialRecord(
                trialId,
                campaignId,
                nextGen,
                nextSeq,
                parentBestTrial != null ? parentBestTrial.trialId() : null,
                proposedHypothesis,
                proposedMutationType,
                proposedDiffText,
                proposedArtifactSha,
                cached.artifactRelPath(),
                true,
                guardrailReport,
                "APPROVED",
                "实验指纹命中已验证证据缓存 (source=" + cached.trialId() + ", 不计作新增独立统计样本)",
                true,
                0,
                null,
                cached.isMetrics() != null ? cached.isMetrics() : Map.of(),
                cached.oosMetrics() != null ? cached.oosMetrics() : Map.of(),
                cached.stressMetrics() != null ? cached.stressMetrics() : Map.of(),
                cached.plateauMetrics() != null ? cached.plateauMetrics() : Map.of(),
                cached.gatesVerdict() != null ? cached.gatesVerdict() : Map.of(),
                cached.fitnessScore(),
                cached.deflatedPenalty(),
                cached.finalVerdict(),
                cached.rejectCode(),
                cached.rejectDetail(),
                proposedTraceSha,
                (int) Math.min(Integer.MAX_VALUE, addedTokens),
                1L,
                ts,
                proposedMutatedParams,
                proposedArtifact,
                slotRel,
                c.strategyVersionId(),
                c.manifestSha256()
        );
        store.appendTrial(cachedRecord);
        int nextNoImprove = consecutiveNoImprove + 1;
        boolean shouldContinue = !stopFlag.get()
                && nextGen < c.maxGenerations()
                && nextNoImprove < patience;
        String nextStatus;
        String note;
        if (stopFlag.get()) {
            nextStatus = "STOPPED";
            note = "检测到人工中止指令，已停止缓存复用后推进";
        } else if (nextGen >= c.maxGenerations()) {
            nextStatus = "COMPLETED";
            note = "已达到最大代数，战役自动完成（Gen " + nextGen + " 命中已验证实验指纹缓存）";
        } else if (nextNoImprove >= patience) {
            nextStatus = "EARLY_STOPPED";
            note = "连续 " + nextNoImprove + " 代无新增 OOS Fitness 提升（含重复候选缓存命中），自动早停收敛";
        } else {
            nextStatus = "RUNNING";
            note = "Gen " + nextGen + " 命中已验证实验指纹缓存（复用 " + cached.trialId()
                    + "，节省约 " + Math.max(0L, cached.durationMs()) + "ms MT5 回测），自动推进下一代";
        }
        final String finalNextStatus = nextStatus;
        final String finalNote = note;
        callbacks.updateCampaignLocked(campaignId, latest -> latest.withRuntimeState(
                nextGen, nextSeq, Math.max(latest.tokenUsageTotal(), updatedTokenTotal),
                latest.bestTrialId(), latest.bestFitnessScore(), finalNextStatus, finalNote, ts, null
        ), !shouldContinue);
        callbacks.broadcastCampaignState(campaignId, finalNextStatus, finalNote, ts);
        if (shouldContinue) {
            callbacks.scheduleNextGeneration(campaignId, stopFlag, actor);
        }
    }

    static Map<String, Object> parseFullBoundedParams(String setContent, Map<String, Object> paramBounds) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (setContent == null || setContent.isBlank() || paramBounds == null || paramBounds.isEmpty()) {
            return out;
        }
        for (String rawLine : setContent.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith(";") || !line.contains("=")) {
                continue;
            }
            int eq = line.indexOf('=');
            String key = line.substring(0, eq).trim();
            if (!paramBounds.containsKey(key)) {
                continue;
            }
            String rawVal = line.substring(eq + 1).trim();
            int bar = rawVal.indexOf("||");
            if (bar >= 0) {
                rawVal = rawVal.substring(0, bar).trim();
            }
            if (rawVal.isEmpty()) {
                continue;
            }
            try {
                double parsed = Double.parseDouble(rawVal);
                if (Double.isFinite(parsed)) {
                    out.put(key, parsed);
                }
            } catch (NumberFormatException ignored) {
                // Skip non-numeric values (booleans/enums handled via mutatedParams overlay)
            }
        }
        return out;
    }

    private String dispatchToMt5Tester(
            String campaignId,
            AlphaRsiDtos.CampaignRecord c,
            AlphaRsiDtos.EaProfileRecord profile,
            AlphaRsiDtos.HarnessConfig cfg,
            AlphaRsiDtos.TrialRecord parentBestTrial,
            String proposedMutationType,
            String proposedArtifact,
            String proposedDiffText,
            Map<String, Object> proposedMutatedParams,
            Map<String, Object> proposedHypothesis,
            String proposedTraceSha,
            List<String> mutatedParamKeys,
            long addedTokens,
            boolean isBaselineAnchor) {
        String slotRel = isBaselineAnchor ? "" : ("L2_DSL".equals(proposedMutationType)
                ? "Slots/AlphaEntryFilter.mqh"
                : ("L3_SLOT_CODE".equals(proposedMutationType) ? "Slots/AlphaExitRule.mqh" : ""));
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
        if (portalContext == null || portalContext.getMt5BacktestService() == null) {
            return null;
        }
        String slotSrc = slotRel.isEmpty() ? "" : proposedArtifact;
        String setContent = slotRel.isEmpty() ? proposedArtifact : (profile.baseSetContent() != null ? profile.baseSetContent() : "");
        double stressMult = cfg.slippageStressMultiplier() != null ? cfg.slippageStressMultiplier() : 1.5;
        double plateauRatio = cfg.plateauPerturbRatio() != null ? cfg.plateauPerturbRatio() : 0.10;
        Double plateauFloor = null;
        if (!isBaselineAnchor && parentBestTrial != null && parentBestTrial.plateauMetrics() != null) {
            Double rawCenter = AlphaRsiPolicyGuard.nullableDouble(parentBestTrial.plateauMetrics(), "center_fitness");
            if (rawCenter != null && Double.isFinite(rawCenter) && rawCenter > 0.0) {
                plateauFloor = Math.round(rawCenter * 0.90 * 1_000_000.0) / 1_000_000.0;
            }
        }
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
                        plateauFloor,
                        isBaselineAnchor,
                        c.timeframe() != null && !c.timeframe().isBlank() ? c.timeframe() : "M15"
                )
        );
        String activeJobId = queuedJob.jobId;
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
        return activeJobId;
    }
}
