package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.*;

/**
 * Orchestration service for α-Rsi attribution & diagnostics.
 * Delegates snapshot ingestion/enrichment/backfill to {@link AlphaRsiSnapshotImporter}
 * and deterministic statistical aggregations to {@link AlphaRsiLocalAnalytics}.
 */
@Slf4j
@Service
public class AlphaRsiAttributionService {

    private final AlphaRsiStore store;
    private final AlphaRsiSidecarClient sidecarClient;
    private final AlphaRsiPolicyGuard policyGuard;
    private final AlphaRsiSnapshotImporter importer;

    @Autowired
    public AlphaRsiAttributionService(
            AlphaRsiStore store,
            AlpharsixPortalContext portalContext,
            AlphaRsiSidecarClient sidecarClient,
            AlphaRsiPolicyGuard policyGuard) {
        this.store = store;
        this.sidecarClient = sidecarClient;
        this.policyGuard = policyGuard;
        this.importer = new AlphaRsiSnapshotImporter(store, portalContext, policyGuard);
    }

    public List<AlphaRsiFactorRegistry.FactorSpec> listDimensionlessFactors() {
        return AlphaRsiFactorRegistry.listFactors();
    }

    public AlphaRsiDtos.ImportSnapshotsResult importSnapshots(AlphaRsiDtos.ImportSnapshotsRequest req) {
        return importer.importSnapshots(req);
    }

    public AlphaRsiDtos.ImportSnapshotsResult importSyntheticFixture() {
        return importer.importSyntheticFixture();
    }

    public AlphaRsiDtos.ImportSnapshotsResult importFromMt5Archive(AlphaRsiDtos.ImportFromMt5ArchiveRequest req) {
        return importer.importFromMt5Archive(req);
    }

    public AlphaRsiDtos.BackfillShadowResult backfillShadowOutcomes(AlphaRsiDtos.BackfillShadowRequest req) {
        return importer.backfillShadowOutcomes(req);
    }

    public AlphaRsiDtos.AttributionSummary getSummary(
            String symbol, String runMode, Long magicNumber, String signalAction, Long fromUtcMs, Long toUtcMs) {
        List<AlphaRsiDtos.SnapshotRecord> snaps =
                store.querySnapshots(symbol, runMode, magicNumber, signalAction, fromUtcMs, toUtcMs);
        return AlphaRsiLocalAnalytics.computeSummary(snaps);
    }

    public AlphaRsiDtos.HeatmapResponse computeHeatmap(AlphaRsiDtos.HeatmapRequest req) {
        String xFactor = (req.xFactor() == null || req.xFactor().isBlank()) ? "session_bucket" : req.xFactor().trim();
        String yFactor = (req.yFactor() == null || req.yFactor().isBlank()) ? "atr_pct_rank_60m" : req.yFactor().trim();
        int bins = (req.bins() == null) ? 5 : Math.min(12, Math.max(2, req.bins()));
        String metric = (req.metric() == null || req.metric().isBlank()) ? "expectancy_r" : req.metric().trim();

        if (!AlphaRsiFactorRegistry.isAllowed(xFactor) || !AlphaRsiFactorRegistry.isAllowed(yFactor)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Unsupported factor key; only dimensionless factors are allowed.");
        }

        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(
                req.symbol(), req.runMode(), req.magicNumber(), req.signalAction(), req.fromUtcMs(), req.toUtcMs());
        return AlphaRsiLocalAnalytics.computeHeatmap(snaps, xFactor, yFactor, bins, metric);
    }

    public AlphaRsiDtos.ExitDiagnosticsResponse computeExitDiagnostics(AlphaRsiDtos.ExitDiagnosticsRequest req) {
        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(
                req.symbol(), req.runMode(), req.magicNumber(), "ALL", req.fromUtcMs(), req.toUtcMs());
        Map<String, Object> pyPayload = Map.of(
                "snapshots", snaps.stream().map(AlphaRsiLocalAnalytics::toPythonSnapshotMap).toList()
        );
        return sidecarClient.computeExitDiagnostics(pyPayload)
                .map(AlphaRsiLocalAnalytics::parsePythonExitDiagnostics)
                .orElseGet(() -> AlphaRsiLocalAnalytics.computeExitDiagnostics(snaps));
    }

    public AlphaRsiDtos.ReconcileResponse reconcileLiveVsBacktest(AlphaRsiDtos.ReconcileRequest req) {
        int tolSec = req.toleranceSec() == null ? 5 : Math.min(60, Math.max(1, req.toleranceSec()));
        List<AlphaRsiDtos.SnapshotRecord> liveSnaps = store.querySnapshots(
                        req.symbol(), "LIVE", req.magicNumber(), "EXECUTED", req.fromUtcMs(), req.toUtcMs())
                .stream()
                .filter(s -> req.liveSourceRefId() == null || req.liveSourceRefId().isBlank()
                        || req.liveSourceRefId().trim().equals(s.sourceRefId()))
                .toList();
        List<AlphaRsiDtos.SnapshotRecord> btSnaps = store.querySnapshots(
                        req.symbol(), "BACKTEST", req.magicNumber(), "EXECUTED", req.fromUtcMs(), req.toUtcMs())
                .stream()
                .filter(s -> req.backtestSourceRefId() == null || req.backtestSourceRefId().isBlank()
                        || req.backtestSourceRefId().trim().equals(s.sourceRefId()))
                .toList();
        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("live_snapshots", liveSnaps.stream().map(AlphaRsiLocalAnalytics::toPythonSnapshotMap).toList());
        pyPayload.put("backtest_snapshots", btSnaps.stream().map(AlphaRsiLocalAnalytics::toPythonSnapshotMap).toList());
        pyPayload.put("tolerance_sec", tolSec);
        return sidecarClient.reconcile(pyPayload)
                .map(AlphaRsiLocalAnalytics::parsePythonReconcile)
                .orElseGet(() -> AlphaRsiLocalAnalytics.computeReconcile(liveSnaps, btSnaps, tolSec));
    }

    public Map<String, Object> runFactorMining(AlphaRsiDtos.FactorMiningRequest req) {
        String symbol = (req == null || req.symbol() == null || req.symbol().isBlank())
                ? "XAUUSD" : req.symbol().trim().toUpperCase(Locale.ROOT);
        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(
                        symbol,
                        req != null ? req.runMode() : "ALL",
                        req != null ? req.magicNumber() : null,
                        "ALL",
                        req != null ? req.fromUtcMs() : null,
                        req != null ? req.toUtcMs() : null)
                .stream()
                .filter(s -> s.datasetRole() == null || !FORBIDDEN_ROLES.contains(s.datasetRole().trim().toUpperCase(Locale.ROOT)))
                .toList();
        if (snaps.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "当前筛选条件下没有可挖掘的非 HOLDOUT 特征快照。");
        }
        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("symbol", symbol);
        pyPayload.put("snapshots", snaps.stream().map(AlphaRsiLocalAnalytics::toPythonSnapshotMap).toList());
        if (req != null && req.quantileBins() != null) pyPayload.put("quantile_bins", req.quantileBins());
        if (req != null && req.minBucketSamples() != null) pyPayload.put("min_bucket_samples", req.minBucketSamples());
        if (req != null && req.fdrAlpha() != null) pyPayload.put("fdr_alpha", req.fdrAlpha());
        if (req != null && req.maxRules() != null) pyPayload.put("max_rules", req.maxRules());
        var remote = sidecarClient.runFactorMining(pyPayload);
        if (remote.isPresent()) {
            Map<String, Object> out = new LinkedHashMap<>(remote.get());
            out.put("computed_by", "python-sidecar");
            return out;
        }
        AlphaRsiDtos.AttributionSummary summary = AlphaRsiLocalAnalytics.computeSummary(snaps);
        Map<String, Object> degraded = new LinkedHashMap<>();
        degraded.put("symbol", symbol);
        degraded.put("sample_count", snaps.size());
        degraded.put("executed_count", summary.executedCount());
        degraded.put("baseline_expectancy_r", summary.expectancyR());
        degraded.put("factors_scanned", 0);
        degraded.put("fdr_significant_count", 0);
        degraded.put("ranked_factors", List.of());
        degraded.put("mined_rules", List.of());
        degraded.put("computed_by", "java-degraded-offline");
        degraded.put("warning", "Python AI Harness 离线，全因子 Rank IC / BH-FDR / 交互规则挖掘暂不可用。");
        return degraded;
    }

    public AlphaRsiDtos.DiagnosisRecord runAiDiagnosis(AlphaRsiDtos.AiDiagnoseRequest req, String actor) {
        if (req == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "AI 诊断请求参数不能为空");
        }
        String symbol = (req.symbol() == null || req.symbol().isBlank()) ? "XAUUSD" : req.symbol().trim().toUpperCase(Locale.ROOT);
        String xFactor = (req.xFactor() == null || req.xFactor().isBlank()) ? "session_bucket" : req.xFactor().trim();
        String yFactor = (req.yFactor() == null || req.yFactor().isBlank()) ? "atr_pct_rank_60m" : req.yFactor().trim();
        if (!AlphaRsiFactorRegistry.isAllowed(xFactor) || !AlphaRsiFactorRegistry.isAllowed(yFactor)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "仅允许使用无量纲白名单因子进行归因诊断: " + xFactor + ", " + yFactor);
        }

        String researchMode = normalizeResearchMode(req.researchMode());
        String userPrompt = sanitizePromptText(req.userPrompt(), 1200);
        if ("GUIDED".equals(researchMode) && userPrompt == null) {
            researchMode = "AUTO";
        }
        String timeframe = normalizeTimeframe(req.timeframe(), null);
        String profileId = (req.profileId() != null && !req.profileId().isBlank()) ? req.profileId().trim() : null;
        AlphaRsiDtos.EaProfileRecord boundProfile = profileId != null ? store.getProfile(profileId) : null;

        List<String> eaParamNames = new ArrayList<>();
        if (req.eaParamNames() != null) {
            for (String p : req.eaParamNames()) {
                if (p == null || p.isBlank()) continue;
                String trimmed = p.trim();
                if (trimmed.matches("^[A-Za-z_][A-Za-z0-9_]{0,63}$") && !eaParamNames.contains(trimmed)) {
                    eaParamNames.add(trimmed);
                    if (eaParamNames.size() >= 64) break;
                }
            }
        }
        if (eaParamNames.isEmpty() && boundProfile != null && boundProfile.paramBounds() != null) {
            for (String k : boundProfile.paramBounds().keySet()) {
                if (k != null && k.matches("^[A-Za-z_][A-Za-z0-9_]{0,63}$") && !eaParamNames.contains(k)) {
                    eaParamNames.add(k);
                    if (eaParamNames.size() >= 64) break;
                }
            }
        }

        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(
                        symbol, req.runMode(), req.magicNumber(), req.signalAction(), req.fromUtcMs(), req.toUtcMs())
                .stream()
                .filter(s -> s.datasetRole() == null || !FORBIDDEN_ROLES.contains(s.datasetRole().trim().toUpperCase(Locale.ROOT)))
                .toList();
        if (snaps.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "当前筛选条件下没有可分析的非 HOLDOUT 特征快照，请先导入快照数据。");
        }

        Map<String, Object> queryFilter = new LinkedHashMap<>();
        queryFilter.put("symbol", symbol);
        if (req.runMode() != null) queryFilter.put("runMode", req.runMode());
        if (req.magicNumber() != null) queryFilter.put("magicNumber", req.magicNumber());
        queryFilter.put("xFactor", xFactor);
        queryFilter.put("yFactor", yFactor);
        queryFilter.put("researchMode", researchMode);
        if (timeframe != null) queryFilter.put("timeframe", timeframe);
        if (profileId != null) queryFilter.put("profileId", profileId);
        if (!eaParamNames.isEmpty()) queryFilter.put("eaParamNames", List.copyOf(eaParamNames));

        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("symbol", symbol);
        pyPayload.put("x_factor", xFactor);
        pyPayload.put("y_factor", yFactor);
        pyPayload.put("research_mode", researchMode);
        if (userPrompt != null) {
            pyPayload.put("user_prompt", userPrompt);
        }
        if (timeframe != null) {
            pyPayload.put("timeframe", timeframe);
        }
        if (!eaParamNames.isEmpty()) {
            pyPayload.put("ea_param_names", List.copyOf(eaParamNames));
        }
        AlphaRsiDtos.HarnessConfig cfg = policyGuard.getHarnessConfig();
        pyPayload.put("provider", req.provider() != null ? req.provider() : cfg.defaultProvider());
        String resolvedModel = (req.model() != null && !req.model().isBlank())
                ? req.model().trim()
                : (cfg.roleModels() != null && cfg.roleModels().get("analyst") != null && !cfg.roleModels().get("analyst").isBlank()
                ? cfg.roleModels().get("analyst").trim()
                : cfg.defaultModel());
        if (resolvedModel != null && !resolvedModel.isBlank()) {
            pyPayload.put("model", resolvedModel);
        }
        pyPayload.put("snapshots", snaps.stream().map(AlphaRsiLocalAnalytics::toPythonSnapshotMap).toList());

        var remoteDiag = sidecarClient.runAiDiagnose(pyPayload);
        if (remoteDiag.isPresent()) {
            Map<String, Object> parsed = remoteDiag.get();
            AlphaRsiDtos.DiagnosisRecord rec = new AlphaRsiDtos.DiagnosisRecord(
                    "diag_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    profileId,
                    symbol,
                    queryFilter,
                    String.valueOf(parsed.get("input_stats_sha256")),
                    ((Number) parsed.getOrDefault("sample_count", snaps.size())).intValue(),
                    String.valueOf(parsed.getOrDefault("provider", "python")),
                    String.valueOf(parsed.getOrDefault("model", "")),
                    String.valueOf(parsed.getOrDefault("prompt_version", "analyst_v1")),
                    asMap(parsed.get("findings")),
                    asListOfMaps(parsed.get("hypotheses")),
                    ((Number) parsed.getOrDefault("token_usage", 0)).intValue(),
                    ((Number) parsed.getOrDefault("latency_ms", 0)).longValue(),
                    actor,
                    System.currentTimeMillis(),
                    researchMode,
                    userPrompt,
                    timeframe
            );
            store.saveDiagnosis(rec);
            return rec;
        }
        log.warn("Python AI Harness unavailable for ai-diagnose, degrading to deterministic Java analyst");
        return buildLocalDeterministicDiagnosis(
                profileId, symbol, xFactor, yFactor, researchMode, userPrompt, timeframe, eaParamNames, queryFilter, snaps, actor);
    }

    public List<AlphaRsiDtos.DiagnosisRecord> listDiagnoses(String symbol, int limit) {
        return store.listDiagnoses(symbol, Math.min(50, Math.max(1, limit)));
    }

    private AlphaRsiDtos.DiagnosisRecord buildLocalDeterministicDiagnosis(
            String profileId,
            String symbol,
            String xFactor,
            String yFactor,
            String researchMode,
            String userPrompt,
            String timeframe,
            List<String> eaParamNames,
            Map<String, Object> queryFilter,
            List<AlphaRsiDtos.SnapshotRecord> snaps,
            String actor) {
        long started = System.currentTimeMillis();
        AlphaRsiDtos.AttributionSummary summary = AlphaRsiLocalAnalytics.computeSummary(snaps);
        AlphaRsiDtos.HeatmapResponse hm = AlphaRsiLocalAnalytics.computeHeatmap(snaps, xFactor, yFactor, 5, "expectancy_r");
        List<AlphaRsiDtos.HeatmapCell> validCells = hm.cells().stream().filter(c -> !c.lowSample()).toList();
        List<AlphaRsiDtos.HeatmapCell> topEdge = validCells.stream()
                .sorted(Comparator.comparingDouble(AlphaRsiDtos.HeatmapCell::expectancyR).reversed())
                .limit(3).toList();
        List<AlphaRsiDtos.HeatmapCell> topBleed = validCells.stream()
                .filter(c -> c.expectancyR() < 0)
                .sorted(Comparator.comparingDouble(AlphaRsiDtos.HeatmapCell::expectancyR))
                .limit(3).toList();

        List<String> edgeZones = topEdge.isEmpty()
                ? List.of("暂无满足最小样本量 (n>=15) 的显著正期望区间。")
                : topEdge.stream().map(c -> String.format(Locale.US, "%s × %s: 期望 %+.3fR, PF %.2f, 胜率 %.1f%% (n=%d)",
                c.xLabel(), c.yLabel(), c.expectancyR(), c.profitFactor(), c.winRate() * 100.0, c.count())).toList();
        List<String> bleedZones = topBleed.isEmpty()
                ? List.of("暂无满足最小样本量 (n>=15) 的显著负期望区间。")
                : topBleed.stream().map(c -> String.format(Locale.US, "%s × %s: 期望 %+.3fR, PF %.2f, 胜率 %.1f%% (n=%d)",
                c.xLabel(), c.yLabel(), c.expectancyR(), c.profitFactor(), c.winRate() * 100.0, c.count())).toList();

        String driftText = summary.liveVsBacktestSlippageDeltaPips() != null
                ? String.format(Locale.US, "实盘平均滑点较回测偏高 %+.2f pips，建议纳入滑点压力测试门。", summary.liveVsBacktestSlippageDeltaPips())
                : "当前样本未同时包含实盘与回测滑点字段，暂无法计算双模滑点偏差。";

        List<String> cautions = new ArrayList<>();
        cautions.add("Python AI Harness 离线，当前结果为 Java 确定性统计降级诊断（只读）。");
        cautions.add("有效成交样本 n=" + summary.executedCount() + "，低于 15 笔的分桶已自动灰化隔离。");
        if ("GUIDED".equals(researchMode) && userPrompt != null) {
            cautions.add("当前为人工引导模式（GUIDED），聚焦方向：" + userPrompt);
        }

        Map<String, Object> findings = new LinkedHashMap<>();
        findings.put("top_edge_zones", edgeZones);
        findings.put("top_bleed_zones", bleedZones);
        findings.put("live_backtest_drift", driftText);
        findings.put("cautions", List.copyOf(cautions));
        findings.put("research_mode", researchMode);
        if (timeframe != null) findings.put("timeframe", timeframe);

        String suggestedParamsText = eaParamNames.isEmpty()
                ? (xFactor + " / " + yFactor)
                : String.join(", ", eaParamNames.stream().limit(3).toList());

        List<Map<String, Object>> hypotheses = new ArrayList<>();
        if (!topBleed.isEmpty()) {
            var w = topBleed.get(0);
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("title", "过滤负期望分桶：" + w.xLabel() + " × " + w.yLabel() + (timeframe != null ? " [" + timeframe + "]" : ""));
            h.put("target_slot", "L1_SET");
            h.put("rationale", "GUIDED".equals(researchMode) && userPrompt != null
                    ? "结合人工研究提示「" + userPrompt + "」：该无量纲区间在充足样本下呈负期望，建议优先聚焦目标参数验证。"
                    : "该无量纲区间在充足样本下呈负期望，优先验证收紧过滤参数。");
            h.put("evidence_summary", String.format(Locale.US, "n=%d, expectancy_r=%+.3f, PF=%.2f", w.count(), w.expectancyR(), w.profitFactor()));
            h.put("proposed_change", "优先在 .set 参数子集 (" + suggestedParamsText + ") 中收紧 " + xFactor + " / " + yFactor + " 过滤范围。");
            h.put("falsification_criteria", "WFA OOS PF 提升 >= 0.08 且有效样本 >= 100，±10% 邻域高原留存 >= 70%。");
            hypotheses.add(h);
        } else if ("GUIDED".equals(researchMode) && userPrompt != null) {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("title", "人工引导参数聚焦假设" + (timeframe != null ? " [" + timeframe + "]" : ""));
            h.put("target_slot", "L1_SET");
            h.put("rationale", "依据人工引导方向「" + userPrompt + "」，建议在限定参数子集上进行小步长 L1 进化验证。");
            h.put("evidence_summary", String.format(Locale.US, "n=%d, expectancy_r=%+.3f, PF=%.2f", summary.executedCount(), summary.expectancyR(), summary.profitFactor()));
            h.put("proposed_change", "针对参数子集 (" + suggestedParamsText + ") 启动定向 L1_SET 战役并对比基线 OOS 期望。");
            h.put("falsification_criteria", "WFA OOS 期望 > 0、盈利折数 >= 60%、压力测试 PF >= 1.15、高原留存 >= 70%。");
            hypotheses.add(h);
        }

        String sha = sha256Hex(symbol + "|" + summary.executedCount() + "|" + summary.netProfitUsd()
                + "|" + xFactor + "|" + yFactor + "|" + researchMode
                + "|" + (timeframe != null ? timeframe : "")
                + "|" + (userPrompt != null ? userPrompt : "")
                + "|" + String.join(",", eaParamNames));
        AlphaRsiDtos.DiagnosisRecord rec = new AlphaRsiDtos.DiagnosisRecord(
                "diag_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                profileId,
                symbol,
                queryFilter,
                sha,
                summary.executedCount(),
                "java-deterministic-fallback",
                "rule-analyst-v1",
                "analyst_v1",
                findings,
                hypotheses,
                0,
                Math.max(1L, System.currentTimeMillis() - started),
                actor,
                System.currentTimeMillis(),
                researchMode,
                userPrompt,
                timeframe
        );
        store.saveDiagnosis(rec);
        return rec;
    }
}
