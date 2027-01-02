package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.intVal;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.round4;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.strVal;

/**
 * Isolated MT5 Tester receipt validator, deduplicator, gate/reflector processor, and transactional
 * persistence handler extracted from {@link AlphaRsiCampaignOrchestrator} (Architecture Refactoring Plan P1-A3).
 *
 * <p>Does NOT own campaign locks, thread pools, or SSE broadcasting; the orchestrator remains the
 * sole lifecycle & concurrency owner and invokes {@link #processReceiptLocked} under its per-campaign lock.</p>
 */
@Slf4j
final class CampaignReceiptHandler {

    private final AlphaRsiStore store;
    private final AlphaRsiSidecarClient sidecarClient;
    private final AlphaRsiPolicyGuard policyGuard;
    private final AlphaRsiSnapshotImporter snapshotImporter;
    private final CampaignMetricsEvaluator metricsEvaluator;

    CampaignReceiptHandler(
            AlphaRsiStore store,
            AlphaRsiSidecarClient sidecarClient,
            AlphaRsiPolicyGuard policyGuard,
            AlphaRsiSnapshotImporter snapshotImporter,
            CampaignMetricsEvaluator metricsEvaluator) {
        this.store = store;
        this.sidecarClient = sidecarClient;
        this.policyGuard = policyGuard;
        this.snapshotImporter = snapshotImporter;
        this.metricsEvaluator = metricsEvaluator;
    }

    static void validateReceiptHashes(AlphaRsiDtos.TesterReceiptRequest req) {
        if (req == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "回执内容不能为空");
        }
        String artifactSha = req.artifactSha256() != null ? req.artifactSha256().trim().toLowerCase(Locale.ROOT) : "";
        String coreSha = req.coreManifestSha256() != null ? req.coreManifestSha256().trim().toLowerCase(Locale.ROOT) : "";
        if (!artifactSha.matches("^[0-9a-f]{64}$") || !coreSha.matches("^[0-9a-f]{64}$")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "红线拦截：回执必须携带合法的 64 位 artifactSha256 与 coreManifestSha256 哈希摘要。");
        }
    }

    AlphaRsiDtos.TesterReceiptResponse processReceiptLocked(
            String campaignId,
            AlphaRsiDtos.TesterReceiptRequest req,
            String actor,
            long startedMs,
            AtomicBoolean stopFlag,
            Function<AlphaRsiDtos.CampaignRecord, AlphaRsiDtos.EaProfileRecord> frozenProfileResolver) {
        String artifactSha = req.artifactSha256().trim().toLowerCase(Locale.ROOT);
        String coreSha = req.coreManifestSha256().trim().toLowerCase(Locale.ROOT);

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
        AlphaRsiDtos.EaProfileRecord profile = frozenProfileResolver.apply(campaign);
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
            double sumR = 0.0;
            int cntR = 0;
            for (Double rObj : req.oosTradeReturns()) {
                if (rObj != null && Double.isFinite(rObj)) {
                    sumR += rObj;
                    cntR++;
                }
            }
            if (cntR > 0) {
                oosMetrics.put("expectancy_r", round4(sumR / cntR));
            }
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
            resolvedMaxCorr = metricsEvaluator.computeMaxCorrelationWithActiveStrategies(
                    campaign.symbol(), trialId, req.oosTradeReturns());
        }
        double extraCostR = metricsEvaluator.estimateExtraSlippageCostR(campaign.symbol(), profile.magicNumber());
        int ruleComplexity = Math.max(1, resolvedMutatedParams.size());
        boolean isBaselineReceipt = resolvedHypothesis != null && Boolean.TRUE.equals(resolvedHypothesis.get("isBaseline"));
        boolean plateauSkipped = Boolean.TRUE.equals(req.skipPlateau());
        double newRawFitness = 0.0;
        if (isBaselineReceipt) {
            oosMetrics.put("is_baseline", true);
        }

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
        } else if (isBaselineReceipt) {
            double baseRawFit = Math.round(Math.max(0.0, req.oosCalmar())
                    * Math.min(Math.max(0.0, req.oosPf()), 3.0)
                    * Math.max(0.0, req.wfaProfitableFoldRatio()) * 1_000_000.0) / 1_000_000.0;
            finalVerdict = "REJECTED_GATES";
            rejectCode = "BASELINE_ANCHOR";
            rejectDetail = "基线锚点评测完成（仅作为收益增量参照，不自动晋升）";
            Map<String, Object> baseGv = new LinkedHashMap<>();
            baseGv.put("passed", false);
            baseGv.put("is_baseline", true);
            baseGv.put("raw_fitness_score", baseRawFit);
            baseGv.put("fitness_score", 0.0);
            baseGv.put("reject_code", rejectCode);
            baseGv.put("reject_detail", rejectDetail);
            gatesVerdictMap = baseGv;
            fitnessScore = 0.0;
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
            gatesVerdictMap = metricsEvaluator.evaluateGates(evalReq, nextSeq, profileCumulativeN, cfg, extraCostR, ruleComplexity);
            boolean passed = Boolean.TRUE.equals(gatesVerdictMap.get("passed"));
            fitnessScore = gatesVerdictMap.get("fitness_score") instanceof Number n ? n.doubleValue() : 0.0;
            deflatedPenalty = gatesVerdictMap.get("deflated_penalty") instanceof Number n ? n.doubleValue() : deflatedPenalty;
            newRawFitness = gatesVerdictMap.get("raw_fitness_score") instanceof Number n
                    ? n.doubleValue()
                    : (deflatedPenalty > 1e-9 ? round4(fitnessScore / deflatedPenalty) : fitnessScore);

            // Compute baseline-relative deltas when a verified baseline anchor exists in this campaign
            AlphaRsiDtos.TrialRecord baselineTrial = store.listTrials(campaignId).stream()
                    .filter(t -> CampaignCandidatePlanner.isBaselineTrial(t) && Boolean.TRUE.equals(t.compilePassed()))
                    .findFirst()
                    .orElse(null);
            boolean requireBaseline = campaign.budgetConfig() != null
                    && Boolean.TRUE.equals(campaign.budgetConfig().get("requireBaselineAnchor"));
            boolean beatsBaseline = true;
            if (baselineTrial != null && baselineTrial.oosMetrics() != null) {
                Double baseExp = AlphaRsiPolicyGuard.nullableDouble(baselineTrial.oosMetrics(), "expectancy");
                Double baseExpR = AlphaRsiPolicyGuard.nullableDouble(baselineTrial.oosMetrics(), "expectancy_r");
                Double basePf = AlphaRsiPolicyGuard.nullableDouble(baselineTrial.oosMetrics(), "pf");
                Double baseCalmar = AlphaRsiPolicyGuard.nullableDouble(baselineTrial.oosMetrics(), "calmar");
                Double candExpR = AlphaRsiPolicyGuard.nullableDouble(oosMetrics, "expectancy_r");
                if (baseExp != null) {
                    oosMetrics.put("baseline_oos_expectancy", baseExp);
                    oosMetrics.put("oos_expectancy_delta", round4(req.oosExpectancy() - baseExp));
                }
                if (baseExpR != null && candExpR != null) {
                    oosMetrics.put("baseline_oos_expectancy_r", baseExpR);
                    oosMetrics.put("oos_expectancy_r_delta", round4(candExpR - baseExpR));
                }
                if (basePf != null) {
                    oosMetrics.put("baseline_oos_pf", basePf);
                    oosMetrics.put("oos_pf_delta", round4(req.oosPf() - basePf));
                }
                if (baseCalmar != null) {
                    oosMetrics.put("baseline_oos_calmar", baseCalmar);
                    oosMetrics.put("oos_calmar_delta", round4(req.oosCalmar() - baseCalmar));
                }
                boolean expImproved = (baseExpR != null && candExpR != null)
                        ? candExpR > baseExpR + 1e-6
                        : (baseExp != null && req.oosExpectancy() > baseExp + 1e-6);
                boolean riskAdjImproved = baseCalmar != null && basePf != null
                        && req.oosCalmar() > baseCalmar + 1e-6 && req.oosPf() >= basePf;
                beatsBaseline = expImproved || riskAdjImproved;
            }

            if (passed && plateauSkipped) {
                finalVerdict = "REJECTED_GATES";
                rejectCode = "GATE_PLATEAU_SKIPPED";
                rejectDetail = "跳过 Stage C 参数高原测试（未达冠军门槛或显式跳过），禁止晋升 BACKTEST_PASS。";
                Map<String, Object> overrideGv = new LinkedHashMap<>(gatesVerdictMap);
                overrideGv.put("raw_fitness_score", newRawFitness);
                overrideGv.put("passed", false);
                overrideGv.put("plateau_skipped", true);
                overrideGv.put("reject_code", rejectCode);
                overrideGv.put("reject_detail", rejectDetail);
                gatesVerdictMap = overrideGv;
                fitnessScore = 0.0;
                newRawFitness = 0.0;
            } else if (passed && requireBaseline && baselineTrial != null && !beatsBaseline) {
                finalVerdict = "REJECTED_GATES";
                rejectCode = "GATE_NO_BASELINE_IMPROVEMENT";
                rejectDetail = "候选未能相对基线实现正收益/风险调整收益提升，禁止晋升。";
                Map<String, Object> overrideGv = new LinkedHashMap<>(gatesVerdictMap);
                overrideGv.put("raw_fitness_score", newRawFitness);
                overrideGv.put("passed", false);
                overrideGv.put("reject_code", rejectCode);
                overrideGv.put("reject_detail", rejectDetail);
                gatesVerdictMap = overrideGv;
                fitnessScore = 0.0;
                newRawFitness = 0.0;
            } else if (passed) {
                finalVerdict = "PASSED";
            } else {
                finalVerdict = "REJECTED_GATES";
                rejectCode = gatesVerdictMap.get("reject_code") != null ? String.valueOf(gatesVerdictMap.get("reject_code")) : "GATE_REJECTED";
                rejectDetail = gatesVerdictMap.get("reject_detail") != null ? String.valueOf(gatesVerdictMap.get("reject_detail")) : "未通过防过拟合门禁";
            }
        }

        Map<String, Object> guardrailReport = new LinkedHashMap<>();
        guardrailReport.put("passed", req.compilePassed());
        guardrailReport.put("core_manifest_sha256", coreSha);
        if (req.compilePassed() && (req.oosTradeReturns() == null || req.oosTradeReturns().isEmpty())) {
            guardrailReport.put("snapshot_csv_missing", true);
            guardrailReport.put("skipped_checks", List.of(
                    "GATE_TRIMMED_EXPECTANCY", "GATE_CORRELATION", "GATE_OOS_SIGNIFICANCE", "PATH_SMOOTHNESS_EXACT"));
        }
        long measuredDurationMs = Math.max(1L, System.currentTimeMillis() - startedMs);
        if (req.stageTimingsMs() != null && !req.stageTimingsMs().isEmpty()) {
            guardrailReport.put("stage_timings_ms", new LinkedHashMap<>(req.stageTimingsMs()));
            Object totalJob = req.stageTimingsMs().get("totalJobMs");
            Object totalFunnel = req.stageTimingsMs().get("totalFunnelMs");
            if (totalJob instanceof Number n && n.longValue() > 0L) {
                measuredDurationMs = n.longValue();
            } else if (totalFunnel instanceof Number n && n.longValue() > 0L) {
                measuredDurationMs = n.longValue();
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
                guardrailReport,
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
                measuredDurationMs,
                now,
                resolvedMutatedParams,
                resolvedArtifactContent,
                resolvedSlotRelPath,
                campaign.strategyVersionId(),
                campaign.manifestSha256()
        );

        AlphaRsiDtos.EvolutionMemoryRecord memory = buildReflectiveMemory(
                campaign, trialId, nextGen, finalVerdict, rejectCode, rejectDetail,
                fitnessScore, resolvedHypothesis, resolvedDiffText, resolvedMutatedParams, cfg, now);

        String bestTrialId = campaign.bestTrialId();
        Double bestFitnessObj = campaign.bestFitnessScore();
        double prevBestFitness = bestFitnessObj != null ? bestFitnessObj : 0.0;
        double prevBestRawFitness = 0.0;
        if (bestTrialId != null && !bestTrialId.isBlank()) {
            AlphaRsiDtos.TrialRecord prevBestTrial = store.getTrial(bestTrialId);
            if (prevBestTrial != null) {
                prevBestRawFitness = CampaignCandidatePlanner.extractRankingFitness(prevBestTrial);
            }
        }
        boolean useRawCompare = newRawFitness > 0.0 && prevBestRawFitness > 0.0;
        boolean improved = "PASSED".equals(finalVerdict) && !isBaselineReceipt && (
                bestTrialId == null || bestFitnessObj == null
                        || (useRawCompare ? newRawFitness > prevBestRawFitness : fitnessScore > prevBestFitness)
        );
        if (improved) {
            bestTrialId = trialId;
            bestFitnessObj = fitnessScore;
        }
        final String resolvedBestTrialId = bestTrialId;
        final Double resolvedBestFitness = bestFitnessObj;
        final boolean resolvedImproved = improved;

        AlphaRsiDtos.TesterReceiptResponse response = store.inTransaction(() -> {
            if (normalizedJobId != null) {
                AlphaRsiDtos.TrialRecord dup = store.findTrialByMt5JobId(campaignId, normalizedJobId);
                if (dup != null) {
                    return new AlphaRsiDtos.TesterReceiptResponse(dup, campaign.status(), false);
                }
                store.consumePendingDispatch(normalizedJobId);
            }
            store.appendTrial(trial);
            if (!isBaselineReceipt) {
                store.incrementProfileCumulativeTrials(profile.profileId(), now);
            }
            store.appendMemory(memory);

            // WP-2.3: Automatically create/idempotently reuse BACKTEST_PASS candidate for real MT5 Tester PASSED receipts
            if ("PASSED".equals(finalVerdict) && normalizedJobId != null && !plateauSkipped && !isBaselineReceipt) {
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
            int minExplore = intVal(budget, "minExploreGenerations", 0);
            int maxTokens = intVal(budget, "maxTotalTokens", cfg.maxTotalTokens());
            int maxWallMin = intVal(budget, "maxWallTimeMin", cfg.maxWallTimeMin() != null ? cfg.maxWallTimeMin() : 120);
            int consecutiveNoImprove = CampaignCandidatePlanner.computeConsecutiveNoImprove(store.listTrials(campaignId), resolvedBestTrialId);
            double elapsedMin = Math.max(0.0, (now - campaign.createdAtUtcMs()) / 60_000.0);

            boolean stopped = stopFlag.get();
            boolean tokenExceeded = campaign.tokenUsageTotal() >= maxTokens;
            boolean wallExceeded = maxWallMin > 0 && elapsedMin >= maxWallMin;
            boolean earlyStopped = !isBaselineReceipt && !resolvedImproved
                    && nextGen >= minExplore && consecutiveNoImprove >= patience;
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
        return response;
    }

    private AlphaRsiDtos.EvolutionMemoryRecord buildReflectiveMemory(
            AlphaRsiDtos.CampaignRecord campaign,
            String trialId,
            int nextGen,
            String finalVerdict,
            String rejectCode,
            String rejectDetail,
            double fitnessScore,
            Map<String, Object> resolvedHypothesis,
            String resolvedDiffText,
            Map<String, Object> resolvedMutatedParams,
            AlphaRsiDtos.HarnessConfig cfg,
            long now) {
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
        var reflectedOpt = sidecarClient != null ? sidecarClient.reflectTrial(reflectPayload) : java.util.Optional.<Map<String, Object>>empty();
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

        return new AlphaRsiDtos.EvolutionMemoryRecord(
                "mem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                campaign.campaignId(),
                trialId,
                campaign.symbol(),
                memoryLessonType,
                memTags,
                memorySummary,
                memoryRule,
                "PASSED".equals(finalVerdict) ? 0.90 : 0.75,
                now
        );
    }
}
