package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.*;

@Slf4j
@Service
public class AlphaRsiPromotionService {

    private static final int MIN_PSI_FEATURE_SAMPLES = 10;

    private final AlphaRsiStore store;
    private final AlpharsixPortalContext portalContext;
    private final AlphaRsiSidecarClient sidecarClient;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();
    private final ConcurrentHashMap<String, Object> retrainQueueLocks = new ConcurrentHashMap<>();

    @Autowired
    public AlphaRsiPromotionService(
            AlphaRsiStore store,
            AlpharsixPortalContext portalContext,
            AlphaRsiSidecarClient sidecarClient) {
        this.store = store;
        this.portalContext = portalContext;
        this.sidecarClient = sidecarClient;
        if (portalContext != null && portalContext.getEventBus() != null) {
            portalContext.getEventBus().addPublishListener((eventType, payload) -> {
                if (!"MT5_BT_STATUS".equals(eventType) || payload == null) {
                    return;
                }
                if (!"ALPHA_RSI_HOLDOUT".equals(String.valueOf(payload.getOrDefault("jobType", "")))) {
                    return;
                }
                if (!"COMPLETED".equalsIgnoreCase(String.valueOf(payload.getOrDefault("status", "")))) {
                    return;
                }
                String promoId = String.valueOf(payload.getOrDefault("promotionId", "")).trim();
                String archId = String.valueOf(payload.getOrDefault("archiveId", "")).trim();
                if (!promoId.isEmpty() && !archId.isEmpty()) {
                    try {
                        onHoldoutArchiveCompleted(promoId, archId);
                    } catch (Exception ex) {
                        log.warn("Auto HOLDOUT verification failed for promotion {} / archive {}: {}",
                                promoId, archId, ex.getMessage());
                    }
                }
            });
        }
    }

    void onHoldoutArchiveCompleted(String promotionId, String archiveId) {
        if (promotionId == null || promotionId.isBlank() || archiveId == null || archiveId.isBlank()) {
            return;
        }
        AlphaRsiDtos.CandidatePromotionRecord cur = store.getPromotion(promotionId.trim());
        if (cur == null || !"OOS_REQUESTED".equals(cur.stage())) {
            return;
        }
        if (portalContext == null || portalContext.getMt5BacktestService() == null) {
            return;
        }
        var summary = portalContext.getMt5BacktestService().getArchiveSummary(archiveId.trim());
        if (summary == null || summary.metrics == null
                || summary.contentSha256 == null
                || !summary.contentSha256.matches("^[0-9a-fA-F]{64}$")) {
            log.warn("HOLDOUT archive {} missing metrics or valid SHA-256; leaving promotion {} in OOS_REQUESTED",
                    archiveId, promotionId);
            return;
        }

        int minOosTrades = 100;
        double minStressPf = 1.15;
        AlphaRsiDtos.TrialRecord trial = store.getTrial(cur.trialId());
        if (trial != null && trial.campaignId() != null && !trial.campaignId().isBlank()) {
            AlphaRsiDtos.CampaignRecord camp = store.getCampaign(trial.campaignId());
            if (camp != null && camp.harnessPolicy() != null) {
                minOosTrades = intVal(camp.harnessPolicy(), "min_oos_trades", minOosTrades);
                Double pfCfg = nullableDouble(camp.harnessPolicy(), "min_stress_pf");
                if (pfCfg != null && Double.isFinite(pfCfg) && pfCfg > 0.0) {
                    minStressPf = pfCfg;
                }
            }
        }
        int minHoldoutTrades = Math.max(10, minOosTrades / 3);
        double minHoldoutPf = Math.max(1.05, Math.round(minStressPf * 0.90 * 100.0) / 100.0);

        var m = summary.metrics;
        boolean passed = m.totalTrades() >= minHoldoutTrades
                && m.netProfit() > 0.0
                && m.expectedPayoff() > 0.0
                && m.profitFactor() >= minHoldoutPf;

        Map<String, Object> holdoutSummary = new LinkedHashMap<>();
        holdoutSummary.put("archiveId", archiveId.trim());
        holdoutSummary.put("jobId", summary.jobId != null ? summary.jobId : "");
        holdoutSummary.put("symbol", summary.symbol != null ? summary.symbol : cur.symbol());
        holdoutSummary.put("timeframe", summary.timeframe != null ? summary.timeframe : "");
        holdoutSummary.put("totalTrades", m.totalTrades());
        holdoutSummary.put("netProfit", m.netProfit());
        holdoutSummary.put("expectedPayoff", m.expectedPayoff());
        holdoutSummary.put("profitFactor", m.profitFactor());
        holdoutSummary.put("maxEquityDrawdownPct", m.maxEquityDrawdownPct());
        holdoutSummary.put("winRatePct", m.winRatePct());
        holdoutSummary.put("sharpeRatio", m.sharpeRatio());
        holdoutSummary.put("minHoldoutTrades", minHoldoutTrades);
        holdoutSummary.put("minHoldoutPf", minHoldoutPf);
        holdoutSummary.put("evaluatedBy", "mt5-holdout-auto-verifier");

        String targetStage = passed ? "OOS_PASS" : "OOS_FAILED";
        String note = passed
                ? String.format(Locale.ROOT,
                        "一次性 HOLDOUT 盲测自动核验通过 (trades=%d>=%d, net=%.2f, pf=%.2f>=%.2f)，待人工推进至 DEMO_OBSERVE",
                        m.totalTrades(), minHoldoutTrades, m.netProfit(), m.profitFactor(), minHoldoutPf)
                : String.format(Locale.ROOT,
                        "一次性 HOLDOUT 盲测自动核验未通过 (trades=%d/%d, net=%.2f, payoff=%.2f, pf=%.2f/%.2f)",
                        m.totalTrades(), minHoldoutTrades, m.netProfit(), m.expectedPayoff(), m.profitFactor(), minHoldoutPf);

        transitionCandidate(
                cur.promotionId(),
                new AlphaRsiDtos.TransitionCandidateRequest(
                        targetStage, null, passed, holdoutSummary,
                        null, null, null, note,
                        null, summary.contentSha256.toLowerCase(Locale.ROOT), null),
                "mt5-holdout-verifier"
        );
    }

    void onLiveOrDemoSnapshotsImported(String runMode) {
        String mode = "LIVE".equalsIgnoreCase(runMode) ? "LIVE"
                : ("DEMO".equalsIgnoreCase(runMode) ? "DEMO" : null);
        if (mode == null) {
            return;
        }
        String targetStage = "DEMO".equals(mode) ? "DEMO_OBSERVE" : "APPROVED_EXPORT";
        long now = System.currentTimeMillis();
        for (AlphaRsiDtos.CandidatePromotionRecord promo : store.listPromotions()) {
            if (!targetStage.equals(promo.stage())) {
                continue;
            }
            try {
                AlphaRsiDtos.EaProfileRecord profile = store.getProfile(promo.profileId());
                Long magic = profile != null ? profile.magicNumber() : null;
                List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(
                        promo.symbol(), mode, magic, "EXECUTED", null, null);
                if ("DEMO".equals(mode) && snaps.size() > promo.demoTradesCount()) {
                    store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                            promo.promotionId(), promo.trialId(), promo.profileId(), promo.symbol(),
                            promo.stage(), promo.holdoutPreregId(), promo.holdoutPass(), promo.holdoutSummary(),
                            promo.demoAccountId(), promo.demoStartUtcMs(), snaps.size(),
                            promo.exportBundleSha256(), promo.reviewerNote(), promo.approvedBy(), promo.approvedAtUtcMs(),
                            promo.createdAtUtcMs(), now, promo.holdoutSlotId(), promo.exportManifestJson(),
                            promo.strategyVersionId()
                    ));
                }
                if (snaps.size() >= 10) {
                    String accountId = (promo.demoAccountId() != null && !promo.demoAccountId().isBlank())
                            ? promo.demoAccountId()
                            : (mode.toLowerCase(Locale.ROOT) + "_auto");
                    evaluateAndSaveDrift(new AlphaRsiDtos.EvaluateDriftRequest(
                            promo.promotionId(), mode, accountId,
                            0.0, List.of(), List.of(), List.of(), null, null));
                }
            } catch (Exception ex) {
                log.warn("Auto drift evaluation skipped for promotion {} ({}): {}",
                        promo.promotionId(), mode, ex.getMessage());
            }
        }
    }

    public List<AlphaRsiDtos.HoldoutSlotRecord> listHoldoutSlots(String symbol) {
        return store.listHoldoutSlots(symbol);
    }

    public AlphaRsiDtos.HoldoutSlotRecord registerHoldoutSlot(AlphaRsiDtos.CreateHoldoutSlotRequest req) {
        if (req == null || req.symbol() == null || req.symbol().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "symbol is required");
        }
        if (req.windowEndUtcMs() <= req.windowStartUtcMs()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "windowEndUtcMs must be greater than windowStartUtcMs");
        }
        String sha = req.datasetSha256() != null ? req.datasetSha256().trim().toLowerCase(Locale.ROOT) : "";
        if (!sha.matches("^[0-9a-f]{64}$")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "datasetSha256 must be a valid 64-char SHA-256 hex digest");
        }
        String slotId = "holdout_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        AlphaRsiDtos.HoldoutSlotRecord rec = new AlphaRsiDtos.HoldoutSlotRecord(
                slotId, req.symbol().trim().toUpperCase(Locale.ROOT),
                req.windowStartUtcMs(), req.windowEndUtcMs(), sha,
                "AVAILABLE", null, null, System.currentTimeMillis()
        );
        return store.insertHoldoutSlot(rec);
    }


    public AlphaRsiDtos.HoldoutSlotRecord consumeHoldoutSlot(String slotId, String promotionId) {
        if (slotId == null || slotId.isBlank() || promotionId == null || promotionId.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "slotId and promotionId are required");
        }
        String trimmedSlotId = slotId.trim();
        String trimmedPromoId = promotionId.trim();
        long now = System.currentTimeMillis();
        return store.inTransaction(() -> {
            AlphaRsiDtos.HoldoutSlotRecord existingSlot = store.getHoldoutSlot(trimmedSlotId);
            if (existingSlot == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "未找到 HOLDOUT 封存槽位: " + trimmedSlotId);
            }
            if (!"AVAILABLE".equals(existingSlot.status())) {
                throw new BizException(ErrorCode.CONFLICT, "红线拦截：该 HOLDOUT 盲测槽位已被一次性消耗锁定，严禁二次消费。");
            }
            AlphaRsiDtos.CandidatePromotionRecord promo = store.getPromotion(trimmedPromoId);
            AlphaRsiDtos.EaProfileRecord dispatchProfile = null;
            AlphaRsiDtos.TrialRecord dispatchTrial = null;
            boolean shouldDispatchMt5 = promo != null
                    && portalContext != null
                    && portalContext.getMt5BacktestService() != null;
            if (promo != null) {
                if (!"BACKTEST_PASS".equals(promo.stage())) {
                    throw new BizException(ErrorCode.BAD_REQUEST,
                            "仅 BACKTEST_PASS 阶段候选允许消耗 HOLDOUT 槽位，当前阶段: " + promo.stage());
                }
                if (!promo.symbol().equalsIgnoreCase(existingSlot.symbol())) {
                    throw new BizException(ErrorCode.BAD_REQUEST,
                            "HOLDOUT 槽位品种 (" + existingSlot.symbol() + ") 与候选策略品种 (" + promo.symbol() + ") 不匹配");
                }
                if (shouldDispatchMt5) {
                    dispatchTrial = store.getTrial(promo.trialId());
                    if (dispatchTrial == null
                            || dispatchTrial.artifactContent() == null
                            || dispatchTrial.artifactContent().isBlank()) {
                        throw new BizException(ErrorCode.BAD_REQUEST,
                                "红线拦截：候选试验 (" + promo.trialId() + ") 缺少冻结的变异 artifact 源码/参数，严禁回退原始 Profile 执行 HOLDOUT 盲测");
                    }
                    if (dispatchTrial.strategyVersionId() != null
                            && dispatchTrial.artifactSha256() != null
                            && dispatchTrial.artifactSha256().matches("^[0-9a-f]{64}$")) {
                        String computedSha = sha256Hex(dispatchTrial.artifactContent());
                        if (!computedSha.equalsIgnoreCase(dispatchTrial.artifactSha256())) {
                            throw new BizException(ErrorCode.CONFLICT,
                                    "红线拦截：候选试验 (" + promo.trialId() + ") artifact 内容与登记 SHA-256 不一致，拒绝消耗一次性 HOLDOUT 槽位");
                        }
                    }
                    dispatchProfile = resolveFrozenProfileForHoldout(promo, dispatchTrial);
                    if (dispatchProfile == null) {
                        throw new BizException(ErrorCode.BAD_REQUEST,
                                "红线拦截：未找到候选关联的冻结策略版本或 EA Profile (" + promo.profileId() + ")，拒绝消耗一次性 HOLDOUT 槽位");
                    }
                    if (!promo.symbol().equalsIgnoreCase(dispatchProfile.symbol())) {
                        throw new BizException(ErrorCode.BAD_REQUEST,
                                "红线拦截：EA Profile 品种 (" + dispatchProfile.symbol() + ") 与候选策略品种 (" + promo.symbol() + ") 不一致，拒绝消耗 HOLDOUT 槽位");
                    }
                }
            }
            AlphaRsiDtos.HoldoutSlotRecord consumed = store.consumeHoldoutSlot(trimmedSlotId, trimmedPromoId, now);
            if (consumed == null) {
                throw new BizException(ErrorCode.CONFLICT, "红线拦截：该 HOLDOUT 盲测槽位并发消耗冲突，已被锁定。");
            }
            if (promo != null) {
                String preregId = "prereg_" + trimmedSlotId;
                store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                        promo.promotionId(), promo.trialId(), promo.profileId(), promo.symbol(),
                        "OOS_REQUESTED", preregId, null, promo.holdoutSummary(),
                        promo.demoAccountId(), promo.demoStartUtcMs(), promo.demoTradesCount(),
                        promo.exportBundleSha256(),
                        "已绑定一次性 HOLDOUT 槽位 " + trimmedSlotId + "，等待隔离盲测结果",
                        promo.approvedBy(), promo.approvedAtUtcMs(),
                        promo.createdAtUtcMs(), now, trimmedSlotId, promo.exportManifestJson(),
                        promo.strategyVersionId()
                ));
                if (shouldDispatchMt5 && dispatchProfile != null && dispatchTrial != null) {
                    String holdoutSetContent = dispatchProfile.baseSetContent();
                    String holdoutSlotRel = "";
                    String holdoutSlotSource = "";
                    boolean isSlotCode = dispatchTrial.slotRelPath() != null && !dispatchTrial.slotRelPath().isBlank();
                    if (isSlotCode) {
                        holdoutSlotRel = dispatchTrial.slotRelPath();
                        holdoutSlotSource = dispatchTrial.artifactContent();
                    } else {
                        holdoutSetContent = dispatchTrial.artifactContent();
                    }
                    String holdoutTimeframe = "M15";
                    if (dispatchTrial.campaignId() != null && !dispatchTrial.campaignId().isBlank()) {
                        AlphaRsiDtos.CampaignRecord srcCamp = store.getCampaign(dispatchTrial.campaignId());
                        if (srcCamp != null && srcCamp.timeframe() != null && !srcCamp.timeframe().isBlank()) {
                            holdoutTimeframe = srcCamp.timeframe().trim().toUpperCase(Locale.ROOT);
                        }
                    } else if (dispatchProfile.defaultTimeframe() != null && !dispatchProfile.defaultTimeframe().isBlank()) {
                        holdoutTimeframe = dispatchProfile.defaultTimeframe().trim().toUpperCase(Locale.ROOT);
                    }
                    portalContext.getMt5BacktestService().enqueueAlphaRsiHoldoutJob(
                            promo.promotionId(),
                            trimmedSlotId,
                            dispatchProfile.eaName(),
                            dispatchProfile.baseMq5Path(),
                            promo.symbol(),
                            consumed.windowStartUtcMs(),
                            consumed.windowEndUtcMs(),
                            dispatchProfile.coreFiles(),
                            holdoutSetContent,
                            holdoutSlotRel,
                            holdoutSlotSource,
                            holdoutTimeframe
                    );
                }
            }
            return consumed;
        });
    }

    public List<AlphaRsiDtos.DriftSnapshotRecord> listDriftSnapshots(String promotionId, int limit) {
        return store.listDriftSnapshots(promotionId, Math.min(100, Math.max(1, limit)));
    }

    public AlphaRsiDtos.DriftSnapshotRecord evaluateAndSaveDrift(AlphaRsiDtos.EvaluateDriftRequest req) {
        if (req == null || req.promotionId() == null || req.promotionId().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "promotionId is required");
        }
        String promoId = req.promotionId().trim();
        String runMode = "LIVE".equalsIgnoreCase(req.runMode()) ? "LIVE" : "DEMO";
        String accountId = (req.accountId() == null || req.accountId().isBlank()) ? "demo_default" : req.accountId().trim();

        List<Double> liveRs = req.liveRMultiples() != null
                ? req.liveRMultiples().stream().filter(v -> v != null && Double.isFinite(v)).toList()
                : List.of();
        List<Double> baselineFeatures = req.baselineFeatureValues() != null ? req.baselineFeatureValues() : List.of();
        List<Double> liveFeatures = req.liveFeatureValues() != null ? req.liveFeatureValues() : List.of();
        double oosBaselineExp = req.oosBaselineExpectancyR();
        Double expectedSlip = req.expectedSlippagePips();
        Double liveAvgSlip = req.liveAvgSlippagePips();

        // WP-2.4 auto-query mode: pull recent LIVE/DEMO EXECUTED snapshots, multi-factor worst-case PSI, & trial OOS baseline
        String worstPsiFeature = null;
        AlphaRsiDtos.CandidatePromotionRecord promo = store.getPromotion(promoId);
        if (liveRs.isEmpty() && promo != null) {
            AlphaRsiDtos.EaProfileRecord profile = store.getProfile(promo.profileId());
            Long magic = profile != null ? profile.magicNumber() : null;
            List<AlphaRsiDtos.SnapshotRecord> recent = store.querySnapshots(
                    promo.symbol(), runMode, magic, "EXECUTED", null, null);
            int windowSize = Math.min(30, recent.size());
            List<AlphaRsiDtos.SnapshotRecord> tail = windowSize > 0
                    ? recent.subList(recent.size() - windowSize, recent.size())
                    : List.of();
            liveRs = tail.stream()
                    .map(AlphaRsiDtos.SnapshotRecord::rMultiple)
                    .filter(v -> v != null && Double.isFinite(v))
                    .toList();
            if (liveAvgSlip == null) {
                var slips = tail.stream()
                        .map(AlphaRsiDtos.SnapshotRecord::expectedSlippagePips)
                        .filter(v -> v != null && Double.isFinite(v))
                        .toList();
                if (!slips.isEmpty()) {
                    liveAvgSlip = round4(slips.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
                }
            }
            List<AlphaRsiDtos.SnapshotRecord> btSnaps = (baselineFeatures.isEmpty() || expectedSlip == null)
                    ? store.querySnapshots(promo.symbol(), "BACKTEST", magic, "EXECUTED", null, null)
                    : List.of();
            if (expectedSlip == null && !btSnaps.isEmpty()) {
                var btSlips = btSnaps.stream()
                        .map(AlphaRsiDtos.SnapshotRecord::expectedSlippagePips)
                        .filter(v -> v != null && Double.isFinite(v))
                        .toList();
                if (!btSlips.isEmpty()) {
                    expectedSlip = round4(btSlips.stream().mapToDouble(Double::doubleValue).average().orElse(0.5));
                }
            }
            if (liveFeatures.isEmpty() && baselineFeatures.isEmpty() && !tail.isEmpty() && !btSnaps.isEmpty()) {
                // Evaluate 3 orthogonal feature dimensions (ATR rank, spread ratio, 5s impulse) and monitor worst-drifted dimension
                List<Map.Entry<String, Function<AlphaRsiDtos.SnapshotRecord, Double>>> extractors = List.of(
                        Map.entry("atrPctRank60m", AlphaRsiDtos.SnapshotRecord::atrPctRank60m),
                        Map.entry("spreadAtrRatio", AlphaRsiDtos.SnapshotRecord::spreadAtrRatio),
                        Map.entry("move5sAtrRatio", AlphaRsiDtos.SnapshotRecord::move5sAtrRatio)
                );
                double worstPsi = -1.0;
                for (var entry : extractors) {
                    var ext = entry.getValue();
                    List<Double> bVals = btSnaps.stream().map(ext).filter(v -> v != null && Double.isFinite(v)).toList();
                    List<Double> lVals = tail.stream().map(ext).filter(v -> v != null && Double.isFinite(v)).toList();
                    if (bVals.size() < MIN_PSI_FEATURE_SAMPLES || lVals.size() < MIN_PSI_FEATURE_SAMPLES) {
                        continue;
                    }
                    double candPsi = computePsiLocally(bVals, lVals);
                    if (candPsi > worstPsi) {
                        worstPsi = candPsi;
                        worstPsiFeature = entry.getKey();
                        baselineFeatures = bVals;
                        liveFeatures = lVals;
                    }
                }
                if (worstPsiFeature == null) {
                    baselineFeatures = btSnaps.stream()
                            .map(AlphaRsiDtos.SnapshotRecord::atrPctRank60m)
                            .filter(v -> v != null && Double.isFinite(v))
                            .toList();
                    liveFeatures = tail.stream()
                            .map(AlphaRsiDtos.SnapshotRecord::atrPctRank60m)
                            .filter(v -> v != null && Double.isFinite(v))
                            .toList();
                    if (!baselineFeatures.isEmpty() && !liveFeatures.isEmpty()) {
                        worstPsiFeature = "atrPctRank60m";
                    }
                }
            } else {
                if (liveFeatures.isEmpty()) {
                    liveFeatures = tail.stream()
                            .map(AlphaRsiDtos.SnapshotRecord::atrPctRank60m)
                            .filter(v -> v != null && Double.isFinite(v))
                            .toList();
                }
                if (baselineFeatures.isEmpty()) {
                    baselineFeatures = btSnaps.stream()
                            .map(AlphaRsiDtos.SnapshotRecord::atrPctRank60m)
                            .filter(v -> v != null && Double.isFinite(v))
                            .toList();
                }
            }
            AlphaRsiDtos.TrialRecord trial = store.getTrial(promo.trialId());
            if (Math.abs(oosBaselineExp) < 1e-9) {
                Double expRVal = null;
                if (trial != null && trial.oosMetrics() != null) {
                    expRVal = nullableDouble(trial.oosMetrics(), "expectancy_r");
                    if (expRVal == null && trial.oosMetrics().get("trade_returns_pct") instanceof List<?> rawRet && !rawRet.isEmpty()) {
                        double sum = 0.0;
                        int cnt = 0;
                        for (Object item : rawRet) {
                            if (item instanceof Number n && Double.isFinite(n.doubleValue())) {
                                sum += n.doubleValue();
                                cnt++;
                            }
                        }
                        if (cnt > 0) {
                            expRVal = round4(sum / cnt);
                        }
                    }
                }
                if (expRVal == null && !btSnaps.isEmpty()) {
                    var btRs = btSnaps.stream()
                            .map(AlphaRsiDtos.SnapshotRecord::rMultiple)
                            .filter(v -> v != null && Double.isFinite(v))
                            .toList();
                    if (!btRs.isEmpty()) {
                        expRVal = round4(btRs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
                    }
                }
                if (expRVal != null) {
                    oosBaselineExp = expRVal;
                }
            }
        }

        int n = Math.max(1, liveRs.size());
        double liveExp = liveRs.isEmpty() ? 0.0 : round4(liveRs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
        double psi = 0.0;
        double cusum = 0.0;
        double slipRatio = (expectedSlip != null && expectedSlip > 1e-6 && liveAvgSlip != null)
                ? round4(Math.max(0.0, liveAvgSlip / expectedSlip)) : 1.0;
        String state = "HEALTHY";

        boolean usedPython = false;
        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("oos_baseline_expectancy_r", oosBaselineExp);
        pyPayload.put("live_r_multiples", liveRs);
        pyPayload.put("baseline_feature_values", baselineFeatures);
        pyPayload.put("live_feature_values", liveFeatures);
        pyPayload.put("expected_slippage_pips", expectedSlip != null ? expectedSlip : 0.5);
        if (liveAvgSlip != null) pyPayload.put("live_avg_slippage_pips", liveAvgSlip);
        var remoteDrift = sidecarClient.evaluateDrift(pyPayload);
        if (remoteDrift.isPresent()) {
            Map<String, Object> m = remoteDrift.get();
            psi = nullableDouble(m, "psi_score") != null ? nullableDouble(m, "psi_score") : 0.0;
            cusum = nullableDouble(m, "cusum_stat") != null ? nullableDouble(m, "cusum_stat") : 0.0;
            liveExp = nullableDouble(m, "live_expectancy_r") != null ? nullableDouble(m, "live_expectancy_r") : liveExp;
            slipRatio = nullableDouble(m, "slippage_overrun_ratio") != null ? nullableDouble(m, "slippage_overrun_ratio") : slipRatio;
            state = strVal(m, "drift_state", "HEALTHY");
            usedPython = true;
        }

        if (!usedPython) {
            psi = computePsiLocally(baselineFeatures, liveFeatures);
            double s = 0.0, maxS = 0.0;
            for (double r : liveRs) {
                s = Math.max(0.0, s + (oosBaselineExp - r) - 0.10);
                if (s > maxS) maxS = s;
            }
            cusum = round4(maxS);
            if (psi >= 0.25 || cusum >= 4.0 || slipRatio >= 1.8 || (liveRs.size() >= 30 && oosBaselineExp > 0 && liveExp < 0)) {
                state = "RETIRE_SUGGESTED";
            } else if (psi >= 0.10 || cusum >= 2.0 || slipRatio >= 1.3) {
                state = "WARN";
            }
        }

        AlphaRsiDtos.DriftSnapshotRecord rec = new AlphaRsiDtos.DriftSnapshotRecord(
                "drift_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                promoId, accountId, runMode, n,
                psi, cusum, liveExp, oosBaselineExp, slipRatio, state, System.currentTimeMillis()
        );
        AlphaRsiDtos.DriftSnapshotRecord saved = store.insertDriftSnapshot(rec);

        // Online decay -> idempotently queue OFFLINE retrain campaign in CREATED state (NEVER auto-starts or touches LIVE)
        String queuedRetrainCampaignId = null;
        if ("RETIRE_SUGGESTED".equals(state) && promo != null) {
            queuedRetrainCampaignId = ensureOfflineRetrainQueued(promo, saved);
        }

        // Read-only drift alert notification via AdminEventBus (NEVER modifies live parameters or disables trading)
        if (("WARN".equals(state) || "RETIRE_SUGGESTED".equals(state)) && portalContext != null) {
            Map<String, Object> alertPayload = new LinkedHashMap<>();
            alertPayload.put("driftId", saved.driftId());
            alertPayload.put("promotionId", saved.promotionId());
            alertPayload.put("accountId", saved.accountId());
            alertPayload.put("runMode", saved.runMode());
            alertPayload.put("driftState", saved.driftState());
            alertPayload.put("psiScore", saved.psiScore());
            alertPayload.put("cusumStat", saved.cusumStat());
            alertPayload.put("slippageOverrunRatio", saved.slippageOverrunRatio());
            alertPayload.put("autoLiveChangeAllowed", false);
            if (worstPsiFeature != null) {
                alertPayload.put("worstPsiFeature", worstPsiFeature);
            }
            if (queuedRetrainCampaignId != null) {
                alertPayload.put("queuedRetrainCampaignId", queuedRetrainCampaignId);
            }
            portalContext.publishEvent("ALPHA_RSI_DRIFT_ALERT", alertPayload);
        }
        return saved;
    }

    private String ensureOfflineRetrainQueued(
            AlphaRsiDtos.CandidatePromotionRecord promo,
            AlphaRsiDtos.DriftSnapshotRecord drift) {
        if (promo == null || promo.profileId() == null || promo.profileId().isBlank()) {
            return null;
        }
        Object lock = retrainQueueLocks.computeIfAbsent(promo.profileId(), k -> new Object());
        synchronized (lock) {
            AlphaRsiDtos.EaProfileRecord profile = store.getProfile(promo.profileId());
            if (profile == null) {
                return null;
            }
            for (AlphaRsiDtos.CampaignRecord existing : store.listCampaigns()) {
                if (promo.profileId().equals(existing.profileId())
                        && ("CREATED".equals(existing.status()) || "RUNNING".equals(existing.status()))
                        && ("drift-radar-auto-queue".equals(existing.createdBy())
                                || (existing.campaignName() != null && existing.campaignName().startsWith("[Auto-Retrain]")))) {
                    return existing.campaignId();
                }
            }
            long now = System.currentTimeMillis();
            long dayMs = 86_400_000L;
            long validEnd = now;
            long validStart = validEnd - 14 * dayMs;
            int embargoSec = 3600;
            long trainEnd = validStart - (long) embargoSec * 1000L;
            long trainStart = trainEnd - 30 * dayMs;
            String campId = "camp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            String reason = "在线漂移衰退 (" + drift.driftId() + ", PSI=" + drift.psiScore()
                    + ", CUSUM=" + drift.cusumStat() + ") 自动排队离线再进化（CREATED 待审，严禁自动热改实盘）";
            AlphaRsiDtos.StrategyVersionRecord ver = (profile.activeVersionId() != null)
                    ? store.getStrategyVersion(profile.activeVersionId())
                    : null;
            Map<String, Object> frozenSnap = ver != null ? AlphaRsiPolicyGuard.buildFrozenProfileSnapshot(ver) : null;
            AlphaRsiDtos.CampaignRecord queued = new AlphaRsiDtos.CampaignRecord(
                    campId,
                    "[Auto-Retrain] " + promo.symbol() + " (" + drift.driftId() + ")",
                    promo.profileId(),
                    null,
                    promo.symbol(),
                    "L2_DSL",
                    "TRAIN_VALID",
                    trainStart,
                    trainEnd,
                    validStart,
                    validEnd,
                    embargoSec,
                    4,
                    Map.of(),
                    Map.of("maxTotalTokens", 200_000, "earlyStopPatience", 5, "maxWallTimeMin", 120),
                    10,
                    0,
                    0,
                    0L,
                    null,
                    null,
                    "CREATED",
                    reason,
                    "drift-radar-auto-queue",
                    now,
                    now,
                    null,
                    null,
                    null,
                    ver != null ? ver.versionId() : null,
                    frozenSnap,
                    ver != null ? ver.manifestSha256() : null,
                    ver != null ? ver.baseSetSha256() : null,
                    ver != null ? ver.searchSpaceSha256() : null,
                    null,
                    false
            );
            store.upsertCampaign(queued);
            log.info("Queued offline α-Rsi retrain campaign {} for profile {} after RETIRE_SUGGESTED drift {}",
                    campId, promo.profileId(), drift.driftId());
            return campId;
        }
    }

    private AlphaRsiDtos.EaProfileRecord resolveFrozenProfileForHoldout(
            AlphaRsiDtos.CandidatePromotionRecord promo,
            AlphaRsiDtos.TrialRecord trial) {
        if (trial != null && trial.campaignId() != null && !trial.campaignId().isBlank()) {
            AlphaRsiDtos.CampaignRecord camp = store.getCampaign(trial.campaignId());
            if (camp != null && camp.frozenProfileSnapshot() != null && !camp.frozenProfileSnapshot().isEmpty()) {
                return AlphaRsiPolicyGuard.reconstructProfileFromFrozenSnapshot(promo.profileId(), camp.frozenProfileSnapshot());
            }
            if (camp != null && camp.legacyUnverified()) {
                throw new BizException(ErrorCode.CONFLICT,
                        "红线拦截：历史未核验战役 (" + camp.campaignId() + ", LEGACY_UNVERIFIED) 禁止执行 HOLDOUT 盲测与自动晋升。");
            }
        }
        String verId = (trial != null && trial.strategyVersionId() != null)
                ? trial.strategyVersionId()
                : promo.strategyVersionId();
        if (verId != null && !verId.isBlank()) {
            AlphaRsiDtos.StrategyVersionRecord ver = store.getStrategyVersion(verId);
            if (ver != null) {
                return new AlphaRsiDtos.EaProfileRecord(
                        ver.profileId(), ver.eaName(), ver.symbol(), ver.magicNumber(),
                        ver.baseMq5Path(), ver.coreManifestSha256(), ver.coreFiles(), ver.evolvableSlots(),
                        ver.paramBounds(), ver.baseSetContent(), ver.baseSetSha256(),
                        "ACTIVE", ver.createdAtUtcMs(), ver.createdAtUtcMs(), ver.versionId()
                );
            }
        }
        return store.getProfile(promo.profileId());
    }

    private static double computePsiLocally(List<Double> expectedRaw, List<Double> actualRaw) {
        if (expectedRaw == null || actualRaw == null) return 0.0;
        List<Double> exp = expectedRaw.stream().filter(v -> v != null && Double.isFinite(v)).toList();
        List<Double> act = actualRaw.stream().filter(v -> v != null && Double.isFinite(v)).toList();
        if (exp.size() < 5 || act.size() < 5) return 0.0;
        double lo = Math.min(exp.stream().mapToDouble(Double::doubleValue).min().orElse(0), act.stream().mapToDouble(Double::doubleValue).min().orElse(0));
        double hi = Math.max(exp.stream().mapToDouble(Double::doubleValue).max().orElse(0), act.stream().mapToDouble(Double::doubleValue).max().orElse(0));
        if (Math.abs(hi - lo) < 1e-9) return 0.0;
        int distinctExp = (int) exp.stream().distinct().count();
        int k = Math.max(2, Math.min(10, Math.max(2, distinctExp / 2)));
        double step = (hi - lo) / k;
        int[] ec = new int[k], ac = new int[k];
        for (double v : exp) ec[Math.min(k - 1, Math.max(0, (int) ((v - lo) / step)))]++;
        for (double v : act) ac[Math.min(k - 1, Math.max(0, (int) ((v - lo) / step)))]++;
        double psi = 0.0;
        for (int i = 0; i < k; i++) {
            double p = Math.max(1e-6, (double) ec[i] / exp.size());
            double q = Math.max(1e-6, (double) ac[i] / act.size());
            psi += (q - p) * Math.log(q / p);
        }
        return round4(Math.max(0.0, psi));
    }


    public List<AlphaRsiDtos.CandidatePromotionRecord> listCandidates() {
        return store.listPromotions();
    }

    private static final int MIN_DEMO_TRADES_FOR_APPROVAL = 30;

    public AlphaRsiDtos.CandidatePromotionRecord transitionCandidate(
            String promotionId, AlphaRsiDtos.TransitionCandidateRequest req, String actor) {
        if (req == null || req.targetStage() == null || req.targetStage().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "targetStage 不能为空");
        }
        String target = req.targetStage().trim().toUpperCase(Locale.ROOT);
        long now = System.currentTimeMillis();

        return store.inTransaction(() -> {
            AlphaRsiDtos.CandidatePromotionRecord cur = store.getPromotion(promotionId);
            if (cur == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "未找到候选晋升记录: " + promotionId);
            }
            if ("RETIRED".equals(cur.stage())) {
                if ("RETIRED".equals(target)) return cur;
                throw new BizException(ErrorCode.FORBIDDEN, "已退役候选不可恢复或重新晋升");
            }

            // RETIRED allowed from any non-terminal state; preserves all prior evidence
            if ("RETIRED".equals(target)) {
                return store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                        cur.promotionId(), cur.trialId(), cur.profileId(), cur.symbol(),
                        "RETIRED", cur.holdoutPreregId(), cur.holdoutPass(), cur.holdoutSummary(),
                        cur.demoAccountId(), cur.demoStartUtcMs(), cur.demoTradesCount(),
                        cur.exportBundleSha256(),
                        req.reviewerNote() != null ? req.reviewerNote().trim() : cur.reviewerNote(),
                        cur.approvedBy(), cur.approvedAtUtcMs(),
                        cur.createdAtUtcMs(), now, cur.holdoutSlotId(), cur.exportManifestJson(), cur.strategyVersionId()
                ));
            }

            // Stage 1 -> 2: BACKTEST_PASS -> OOS_REQUESTED (binds & atomically consumes AVAILABLE HOLDOUT slot)
            if ("BACKTEST_PASS".equals(cur.stage()) && "OOS_REQUESTED".equals(target)) {
                String slotId = req.holdoutSlotId() != null ? req.holdoutSlotId().trim() : "";
                if (slotId.isEmpty()) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "推进至 OOS_REQUESTED 必须指定有效的 holdoutSlotId");
                }
                consumeHoldoutSlot(slotId, cur.promotionId());
                AlphaRsiDtos.CandidatePromotionRecord updated = store.getPromotion(cur.promotionId());
                if (updated != null && req.holdoutPreregId() != null && !req.holdoutPreregId().isBlank()) {
                    updated = store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                            updated.promotionId(), updated.trialId(), updated.profileId(), updated.symbol(),
                            updated.stage(), req.holdoutPreregId().trim(), updated.holdoutPass(), updated.holdoutSummary(),
                            updated.demoAccountId(), updated.demoStartUtcMs(), updated.demoTradesCount(),
                            updated.exportBundleSha256(),
                            req.reviewerNote() != null ? req.reviewerNote().trim() : updated.reviewerNote(),
                            updated.approvedBy(), updated.approvedAtUtcMs(),
                            updated.createdAtUtcMs(), now, updated.holdoutSlotId(), updated.exportManifestJson(),
                            updated.strategyVersionId()
                    ));
                }
                return updated != null ? updated : cur;
            }

            // Stage 2 -> 3: OOS_REQUESTED -> OOS_PASS | OOS_FAILED (requires immutable report SHA-256 & consumed slot)
            if ("OOS_REQUESTED".equals(cur.stage()) && ("OOS_PASS".equals(target) || "OOS_FAILED".equals(target))) {
                String repSha = req.holdoutReportSha256() != null ? req.holdoutReportSha256().trim().toLowerCase(Locale.ROOT) : "";
                if (!repSha.matches("^[0-9a-f]{64}$")) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "盲测核验必须携带 64 位不可篡改报告摘要 holdoutReportSha256");
                }
                if (req.holdoutSummary() == null || req.holdoutSummary().isEmpty()) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "盲测核验必须附带 holdoutSummary 指标摘要");
                }
                if (cur.holdoutSlotId() != null && !cur.holdoutSlotId().isBlank()) {
                    AlphaRsiDtos.HoldoutSlotRecord slot = store.getHoldoutSlot(cur.holdoutSlotId());
                    if (slot == null || !"CONSUMED".equals(slot.status())) {
                        throw new BizException(ErrorCode.CONFLICT, "关联 HOLDOUT 槽位未处于已消耗锁定态");
                    }
                }
                Map<String, Object> mergedSummary = new LinkedHashMap<>(req.holdoutSummary());
                mergedSummary.put("holdoutReportSha256", repSha);
                boolean passed = "OOS_PASS".equals(target);
                return store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                        cur.promotionId(), cur.trialId(), cur.profileId(), cur.symbol(),
                        target, cur.holdoutPreregId(), passed, mergedSummary,
                        cur.demoAccountId(), cur.demoStartUtcMs(), cur.demoTradesCount(),
                        cur.exportBundleSha256(),
                        req.reviewerNote() != null ? req.reviewerNote().trim() : cur.reviewerNote(),
                        cur.approvedBy(), cur.approvedAtUtcMs(),
                        cur.createdAtUtcMs(), now, cur.holdoutSlotId(), cur.exportManifestJson(),
                        cur.strategyVersionId()
                ));
            }

            // Stage 3 -> 4: OOS_PASS -> DEMO_OBSERVE (requires demoAccountId)
            if ("OOS_PASS".equals(cur.stage()) && "DEMO_OBSERVE".equals(target)) {
                if (!Boolean.TRUE.equals(cur.holdoutPass())) {
                    throw new BizException(ErrorCode.FORBIDDEN, "未通过一次性 HOLDOUT 盲测，禁止进入模拟盘观察");
                }
                String demoAcc = req.demoAccountId() != null ? req.demoAccountId().trim() : "";
                if (demoAcc.isEmpty()) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "进入 DEMO_OBSERVE 必须填写模拟盘账户 demoAccountId");
                }
                long demoStart = (req.demoStartUtcMs() != null && req.demoStartUtcMs() > 0) ? req.demoStartUtcMs() : now;
                int demoTrades = req.demoTradesCount() != null ? Math.max(0, req.demoTradesCount()) : cur.demoTradesCount();
                return store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                        cur.promotionId(), cur.trialId(), cur.profileId(), cur.symbol(),
                        "DEMO_OBSERVE", cur.holdoutPreregId(), cur.holdoutPass(), cur.holdoutSummary(),
                        demoAcc, demoStart, demoTrades,
                        cur.exportBundleSha256(),
                        req.reviewerNote() != null ? req.reviewerNote().trim() : cur.reviewerNote(),
                        cur.approvedBy(), cur.approvedAtUtcMs(),
                        cur.createdAtUtcMs(), now, cur.holdoutSlotId(), cur.exportManifestJson(),
                        cur.strategyVersionId()
                ));
            }

            // Stage 4 -> 5: DEMO_OBSERVE -> APPROVED_EXPORT (ADMIN manual sign-off, 4 hard gates + frozen manifest hash)
            if ("DEMO_OBSERVE".equals(cur.stage()) && "APPROVED_EXPORT".equals(target)) {
                if (actor == null || actor.isBlank() || "viewer".equalsIgnoreCase(actor.trim())) {
                    throw new BizException(ErrorCode.FORBIDDEN, "红线拦截：仅 ADMIN 角色允许人工签发 APPROVED_EXPORT");
                }
                if (!Boolean.TRUE.equals(cur.holdoutPass())
                        || cur.holdoutPreregId() == null || cur.holdoutPreregId().isBlank()) {
                    throw new BizException(ErrorCode.FORBIDDEN, "红线拦截：缺少已通过的一次性 HOLDOUT 盲测证据，禁止签发");
                }
                int effectiveDemoTrades = req.demoTradesCount() != null
                        ? Math.max(cur.demoTradesCount(), req.demoTradesCount())
                        : cur.demoTradesCount();
                if (effectiveDemoTrades < MIN_DEMO_TRADES_FOR_APPROVAL) {
                    throw new BizException(ErrorCode.BAD_REQUEST,
                            "模拟盘观察样本不足：" + effectiveDemoTrades + " < " + MIN_DEMO_TRADES_FOR_APPROVAL + " 笔，禁止人工签发");
                }
                List<AlphaRsiDtos.DriftSnapshotRecord> recentDrifts = store.listDriftSnapshots(cur.promotionId(), 1);
                if (!recentDrifts.isEmpty() && "RETIRE_SUGGESTED".equals(recentDrifts.get(0).driftState())) {
                    throw new BizException(ErrorCode.FORBIDDEN, "红线拦截：该候选最新漂移雷达状态为 RETIRE_SUGGESTED，禁止签发");
                }
                String note = req.reviewerNote() != null ? req.reviewerNote().trim() : "";
                if (note.isEmpty()) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "人工签发 APPROVED_EXPORT 必须填写审核说明 reviewerNote");
                }

                AlphaRsiDtos.TrialRecord trial = store.getTrial(cur.trialId());
                AlphaRsiDtos.EaProfileRecord profile = resolveFrozenProfileForHoldout(cur, trial);
                AlphaRsiDtos.CampaignRecord camp = trial != null ? store.getCampaign(trial.campaignId()) : null;
                AlphaRsiDtos.HoldoutSlotRecord slot = (cur.holdoutSlotId() != null && !cur.holdoutSlotId().isBlank())
                        ? store.getHoldoutSlot(cur.holdoutSlotId()) : null;

                Map<String, Object> manifest = new LinkedHashMap<>();
                manifest.put("promotionId", cur.promotionId());
                manifest.put("trialId", cur.trialId());
                manifest.put("profileId", cur.profileId());
                manifest.put("strategyVersionId", cur.strategyVersionId() != null ? cur.strategyVersionId() : (camp != null ? camp.strategyVersionId() : null));
                manifest.put("manifestSha256", camp != null ? camp.manifestSha256() : null);
                manifest.put("symbol", cur.symbol());
                manifest.put("stage", "APPROVED_EXPORT");
                manifest.put("holdoutPreregId", cur.holdoutPreregId());
                manifest.put("holdoutSlotId", cur.holdoutSlotId());
                manifest.put("holdoutDatasetSha256", slot != null ? slot.datasetSha256() : null);
                manifest.put("trialArtifactSha256", trial != null ? trial.artifactSha256() : null);
                manifest.put("coreManifestSha256", profile != null ? profile.coreManifestSha256() : "");
                manifest.put("baseSetSha256", profile != null ? profile.baseSetSha256() : "");
                manifest.put("datasetVersionSha256", camp != null ? camp.datasetVersionSha256() : null);
                manifest.put("demoAccountId", cur.demoAccountId());
                manifest.put("demoTradesCount", effectiveDemoTrades);
                manifest.put("reviewerNote", note);
                manifest.put("approvedBy", actor);
                manifest.put("approvedAtUtcMs", now);
                manifest.put("autoLiveDeployAllowed", false);

                String manifestJson;
                try {
                    manifestJson = mapper.writeValueAsString(manifest);
                } catch (Exception ex) {
                    throw new BizException(ErrorCode.INTERNAL_ERROR, "无法序列化冻结签发清单: " + ex.getMessage());
                }
                String frozenBundleSha = sha256Hex(manifestJson);

                return store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                        cur.promotionId(), cur.trialId(), cur.profileId(), cur.symbol(),
                        "APPROVED_EXPORT", cur.holdoutPreregId(), cur.holdoutPass(), cur.holdoutSummary(),
                        cur.demoAccountId(), cur.demoStartUtcMs(), effectiveDemoTrades,
                        frozenBundleSha, note, actor, now,
                        cur.createdAtUtcMs(), now, cur.holdoutSlotId(), manifestJson,
                        cur.strategyVersionId()
                ));
            }

            throw new BizException(ErrorCode.FORBIDDEN,
                    "非法晋升状态转移: " + cur.stage() + " -> " + target + "（必须严格遵循 BACKTEST_PASS → OOS_REQUESTED → OOS_PASS → DEMO_OBSERVE → APPROVED_EXPORT）");
        });
    }

    public AlphaRsiDtos.ExportBundleManifest buildExportBundleManifest(String promotionId, String actor) {
        AlphaRsiDtos.CandidatePromotionRecord cur = store.getPromotion(promotionId);
        if (cur == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "未找到候选晋升记录: " + promotionId);
        }
        if (!"APPROVED_EXPORT".equals(cur.stage())
                || !Boolean.TRUE.equals(cur.holdoutPass())
                || cur.holdoutPreregId() == null
                || cur.holdoutPreregId().isBlank()
                || cur.exportBundleSha256() == null
                || cur.exportBundleSha256().isBlank()
                || cur.exportManifestJson() == null
                || cur.exportManifestJson().isBlank()) {
            throw new BizException(ErrorCode.FORBIDDEN,
                    "红线拦截：仅在一次性 HOLDOUT 核验通过、具备冻结签发清单与摘要并人工批准至 APPROVED_EXPORT 后允许导出制品包。");
        }
        String verifiedSha = sha256Hex(cur.exportManifestJson());
        if (!verifiedSha.equalsIgnoreCase(cur.exportBundleSha256())) {
            throw new BizException(ErrorCode.CONFLICT,
                    "防篡改告警：落库签发清单 export_manifest_json 计算摘要与锁定 export_bundle_sha256 不一致，已拒绝导出。");
        }
        AlphaRsiDtos.TrialRecord trial = store.getTrial(cur.trialId());
        AlphaRsiDtos.EaProfileRecord profile = resolveFrozenProfileForHoldout(cur, trial);
        String coreSha = profile != null && profile.coreManifestSha256() != null ? profile.coreManifestSha256() : "";
        String setSha = profile != null && profile.baseSetSha256() != null ? profile.baseSetSha256() : "";
        long approvedAt = cur.approvedAtUtcMs() != null ? cur.approvedAtUtcMs() : cur.updatedAtUtcMs();
        String approvedBy = (cur.approvedBy() != null && !cur.approvedBy().isBlank()) ? cur.approvedBy() : actor;
        return new AlphaRsiDtos.ExportBundleManifest(
                cur.promotionId(), cur.trialId(), cur.profileId(), cur.symbol(),
                cur.stage(), cur.holdoutPreregId(), coreSha, setSha, cur.exportBundleSha256(),
                false, approvedAt, approvedBy, cur.exportManifestJson()
        );
    }


}
