package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
@Service
public class AlphaRsiService {

    private static final int LOW_SAMPLE_THRESHOLD = 15;
    private static final Set<String> FORBIDDEN_ROLES = Set.of("HOLDOUT", "BLIND", "TEST_HOLDOUT");
    private static final List<String> SESSION_ORDER =
            List.of("ASIA", "LONDON_OPEN", "LONDON_CORE", "NY_OVERLAP", "NY_LATE", "ROLLOVER");
    private static final Set<String> ALLOWED_FACTORS = Set.of(
            "session_bucket", "hour_utc", "weekday_utc", "atr_pct_rank_60m", "atr_m1_pips",
            "atr_m5_pips", "move_5s_atr_ratio", "move_30s_atr_ratio", "spread_atr_ratio",
            "spread_pips", "dist_ema20_atr", "tick_rate_zscore_30s", "regime_state", "hold_duration_sec"
    );

    private final AlphaRsiStore store;
    private final AlpharsixServerProperties properties;
    private final AlpharsixPortalContext portalContext;
    private final RestClient restClient;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();

    private final AtomicReference<AlphaRsiDtos.HarnessConfig> harnessConfig = new AtomicReference<>(
            new AlphaRsiDtos.HarnessConfig(100, 0.60, 0.50, 1.15, 0.70, 3, 20, 5, 200_000, "auto", "")
    );

    public AlphaRsiService(
            AlphaRsiStore store,
            AlpharsixServerProperties properties,
            AlpharsixPortalContext portalContext,
            @Qualifier("alphaRsiLoopbackClient") RestClient restClient) {
        this.store = store;
        this.properties = properties;
        this.portalContext = portalContext;
        this.restClient = restClient;
    }

    public AlphaRsiDtos.AlphaRsiHealth getHealth() {
        boolean pyOnline = false;
        String pyStatus = "OFFLINE";
        String pyProvider = "";
        String pyModel = "";
        String pyError = null;
        try {
            String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
            String body = restClient.get()
                    .uri(baseUrl + "/internal/rsi/health")
                    .retrieve()
                    .body(String.class);
            if (body != null && !body.isBlank()) {
                Map<String, Object> parsed = mapper.readValue(body, new TypeReference<>() {});
                pyOnline = "UP".equalsIgnoreCase(String.valueOf(parsed.get("status")));
                pyStatus = pyOnline ? "UP" : "DEGRADED";
                pyProvider = String.valueOf(parsed.getOrDefault("activeProvider", ""));
                pyModel = String.valueOf(parsed.getOrDefault("activeModel", ""));
            }
        } catch (Exception ex) {
            pyOnline = false;
            pyStatus = "OFFLINE";
            pyError = ex.getMessage();
        }

        boolean mt5Online = false;
        try {
            var overview = portalContext.getMt5BacktestService().getOverview();
            if (overview != null) {
                mt5Online = Boolean.TRUE.equals(overview.get("agentOnline"));
            }
        } catch (Exception ignored) {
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
                0,
                0,
                true,
                System.currentTimeMillis()
        );
    }

    public AlphaRsiDtos.ImportSnapshotsResult importSnapshots(AlphaRsiDtos.ImportSnapshotsRequest req) {
        if (req == null || req.content() == null || req.content().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Snapshot content is required");
        }
        String defaultMode = normalizeMode(req.runMode());
        String defaultRole = normalizeDatasetRole(req.datasetRole());
        String defaultSource = (req.sourceRefId() == null || req.sourceRefId().isBlank())
                ? "manual_" + System.currentTimeMillis()
                : req.sourceRefId().trim();
        String fmt = (req.format() == null || req.format().isBlank())
                ? (req.content().trim().startsWith("{") ? "JSONL" : "CSV")
                : req.format().trim().toUpperCase(Locale.ROOT);

        List<String> warnings = new ArrayList<>();
        List<AlphaRsiDtos.SnapshotRecord> parsed = "JSONL".equals(fmt)
                ? parseJsonl(req.content(), defaultMode, defaultRole, defaultSource, req.profileId(), warnings)
                : parseCsv(req.content(), defaultMode, defaultRole, defaultSource, req.profileId(), warnings);

        int[] counts = store.insertSnapshots(parsed, System.currentTimeMillis());
        return new AlphaRsiDtos.ImportSnapshotsResult(parsed.size(), counts[0], counts[1], warnings);
    }

    public AlphaRsiDtos.ImportSnapshotsResult importSyntheticFixture() {
        long baseMs = Instant.parse("2026-11-01T00:00:00Z").toEpochMilli();
        List<AlphaRsiDtos.SnapshotRecord> rows = new ArrayList<>();
        String[] sessions = {"ASIA", "LONDON_OPEN", "LONDON_CORE", "NY_OVERLAP", "NY_LATE", "ROLLOVER"};
        int[] hours = {3, 8, 10, 14, 18, 22};

        for (int i = 0; i < 180; i++) {
            int sIdx = i % sessions.length;
            String session = sessions[sIdx];
            boolean isLive = (i % 3 == 0);
            double atrPct = ((i * 37) % 100) / 100.0;
            double move5s = ((i * 29) % 240) / 100.0;
            double spreadAtr = session.equals("ROLLOVER") ? 0.42 : (0.10 + ((i % 5) * 0.04));

            double baseR = switch (session) {
                case "NY_OVERLAP" -> atrPct >= 0.35 && atrPct <= 0.85 ? 0.52 : -0.10;
                case "LONDON_CORE" -> atrPct >= 0.30 ? 0.36 : -0.15;
                case "ROLLOVER" -> -0.55;
                case "ASIA" -> spreadAtr > 0.20 ? -0.22 : 0.12;
                default -> (i % 2 == 0) ? 0.18 : -0.14;
            };
            double slip = isLive ? (0.95 + (i % 4) * 0.15) : 0.25;
            double adjR = round4(baseR - (isLive ? 0.06 : 0.0));
            double pnl = round2(adjR * 100.0);

            rows.add(new AlphaRsiDtos.SnapshotRecord(
                    "v1",
                    isLive ? "LIVE" : "BACKTEST",
                    "TRAIN",
                    isLive ? "SYNTHETIC_FIXTURE_LIVE" : "SYNTHETIC_FIXTURE_BT",
                    null,
                    "syn_xau_" + i,
                    100000L + i,
                    202601L,
                    "XAUUSD",
                    (i % 2 == 0) ? "BUY" : "SELL",
                    (i % 15 == 0) ? "FILTERED_BY_SLOT" : "EXECUTED",
                    baseMs + i * 3_600_000L,
                    baseMs + i * 3_600_000L + 420_000L,
                    session,
                    hours[sIdx],
                    (i % 5) + 1,
                    round4(12.0 + (i % 10) * 1.8),
                    round4(24.0 + (i % 10) * 3.1),
                    round4(atrPct),
                    round4(move5s),
                    round4(move5s * 1.4),
                    round4(spreadAtr),
                    round4(spreadAtr * 15.0),
                    round4(((i % 11) - 5) * 0.45),
                    round4(((i % 7) - 3) * 0.6),
                    atrPct > 0.7 ? "HIGH_VOL_TREND" : "NORMAL_MOMENTUM",
                    round4(slip),
                    pnl,
                    adjR,
                    round4(Math.max(0.2, adjR + 0.4)),
                    round4(Math.max(0.1, 0.5 - adjR * 0.3)),
                    420L,
                    Map.of("fixture", true)
            ));
        }

        int[] counts = store.insertSnapshots(rows, System.currentTimeMillis());
        return new AlphaRsiDtos.ImportSnapshotsResult(
                rows.size(),
                counts[0],
                counts[1],
                List.of("已导入合成测试夹具（SYNTHETIC_FIXTURE），仅用于流程与可视化验证，不代表真实盈利。")
        );
    }

    public AlphaRsiDtos.AttributionSummary getSummary(
            String symbol, String runMode, Long magicNumber, String signalAction, Long fromUtcMs, Long toUtcMs) {
        List<AlphaRsiDtos.SnapshotRecord> snaps =
                store.querySnapshots(symbol, runMode, magicNumber, signalAction, fromUtcMs, toUtcMs);
        return computeSummaryLocally(snaps);
    }

    public AlphaRsiDtos.HeatmapResponse computeHeatmap(AlphaRsiDtos.HeatmapRequest req) {
        String xFactor = (req.xFactor() == null || req.xFactor().isBlank()) ? "session_bucket" : req.xFactor().trim();
        String yFactor = (req.yFactor() == null || req.yFactor().isBlank()) ? "atr_pct_rank_60m" : req.yFactor().trim();
        int bins = (req.bins() == null) ? 5 : Math.min(12, Math.max(2, req.bins()));
        String metric = (req.metric() == null || req.metric().isBlank()) ? "expectancy_r" : req.metric().trim();

        if (!ALLOWED_FACTORS.contains(xFactor) || !ALLOWED_FACTORS.contains(yFactor)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Unsupported factor key; only dimensionless factors are allowed.");
        }

        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(
                req.symbol(), req.runMode(), req.magicNumber(), req.signalAction(), req.fromUtcMs(), req.toUtcMs());
        return computeHeatmapLocally(snaps, xFactor, yFactor, bins, metric);
    }

    public AlphaRsiDtos.DiagnosisRecord runAiDiagnosis(AlphaRsiDtos.AiDiagnoseRequest req, String actor) {
        String symbol = (req.symbol() == null || req.symbol().isBlank()) ? "XAUUSD" : req.symbol().trim().toUpperCase();
        String xFactor = (req.xFactor() == null || req.xFactor().isBlank()) ? "session_bucket" : req.xFactor().trim();
        String yFactor = (req.yFactor() == null || req.yFactor().isBlank()) ? "atr_pct_rank_60m" : req.yFactor().trim();

        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(
                symbol, req.runMode(), req.magicNumber(), req.signalAction(), req.fromUtcMs(), req.toUtcMs());
        if (snaps.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "当前筛选条件下没有可分析的特征快照，请先导入快照数据。");
        }

        Map<String, Object> queryFilter = new LinkedHashMap<>();
        queryFilter.put("symbol", symbol);
        if (req.runMode() != null) queryFilter.put("runMode", req.runMode());
        if (req.magicNumber() != null) queryFilter.put("magicNumber", req.magicNumber());
        queryFilter.put("xFactor", xFactor);
        queryFilter.put("yFactor", yFactor);

        try {
            String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
            Map<String, Object> pyPayload = new LinkedHashMap<>();
            pyPayload.put("symbol", symbol);
            pyPayload.put("x_factor", xFactor);
            pyPayload.put("y_factor", yFactor);
            pyPayload.put("provider", req.provider() != null ? req.provider() : harnessConfig.get().defaultProvider());
            if (req.model() != null && !req.model().isBlank()) pyPayload.put("model", req.model());
            pyPayload.put("snapshots", snaps.stream().map(this::toPythonSnapshotMap).toList());

            var spec = restClient.post()
                    .uri(baseUrl + "/internal/rsi/attribution/ai-diagnose")
                    .contentType(MediaType.APPLICATION_JSON);
            if (properties.getRsiInternalToken() != null && !properties.getRsiInternalToken().isBlank()) {
                spec = spec.header("X-Internal-Service-Token", properties.getRsiInternalToken().trim());
            }
            String respBody = spec.body(mapper.writeValueAsString(pyPayload)).retrieve().body(String.class);
            if (respBody != null && !respBody.isBlank()) {
                Map<String, Object> parsed = mapper.readValue(respBody, new TypeReference<>() {});
                AlphaRsiDtos.DiagnosisRecord rec = new AlphaRsiDtos.DiagnosisRecord(
                        "diag_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                        null,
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
                        System.currentTimeMillis()
                );
                store.saveDiagnosis(rec);
                return rec;
            }
        } catch (Exception ex) {
            log.warn("Python AI Harness unavailable for ai-diagnose, degrading to deterministic Java analyst: {}", ex.getMessage());
        }

        long started = System.currentTimeMillis();
        AlphaRsiDtos.AttributionSummary summary = computeSummaryLocally(snaps);
        AlphaRsiDtos.HeatmapResponse hm = computeHeatmapLocally(snaps, xFactor, yFactor, 5, "expectancy_r");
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

        Map<String, Object> findings = new LinkedHashMap<>();
        findings.put("top_edge_zones", edgeZones);
        findings.put("top_bleed_zones", bleedZones);
        findings.put("live_backtest_drift", driftText);
        findings.put("cautions", List.of(
                "Python AI Harness 离线，当前结果为 Java 确定性统计降级诊断（只读）。",
                "有效成交样本 n=" + summary.executedCount() + "，低于 15 笔的分桶已自动灰化隔离。"
        ));

        List<Map<String, Object>> hypotheses = new ArrayList<>();
        if (!topBleed.isEmpty()) {
            var w = topBleed.get(0);
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("title", "过滤负期望分桶：" + w.xLabel() + " × " + w.yLabel());
            h.put("target_slot", "L1_SET");
            h.put("rationale", "该无量纲区间在充足样本下呈负期望，优先验证收紧过滤参数。");
            h.put("evidence_summary", String.format(Locale.US, "n=%d, expectancy_r=%+.3f, PF=%.2f", w.count(), w.expectancyR(), w.profitFactor()));
            h.put("proposed_change", "在 Slots/AlphaEntryFilter.mqh 或 .set 参数中收紧 " + xFactor + " / " + yFactor + " 范围。");
            h.put("falsification_criteria", "WFA OOS PF 提升 >= 0.08 且有效样本 >= 100，±10% 邻域高原留存 >= 70%。");
            hypotheses.add(h);
        }

        String sha = sha256Hex(symbol + "|" + summary.executedCount() + "|" + summary.netProfitUsd() + "|" + xFactor + "|" + yFactor);
        AlphaRsiDtos.DiagnosisRecord rec = new AlphaRsiDtos.DiagnosisRecord(
                "diag_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                null,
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
                System.currentTimeMillis()
        );
        store.saveDiagnosis(rec);
        return rec;
    }

    public List<AlphaRsiDtos.DiagnosisRecord> listDiagnoses(String symbol, int limit) {
        return store.listDiagnoses(symbol, Math.min(50, Math.max(1, limit)));
    }

    public List<AlphaRsiDtos.EaProfileRecord> listProfiles() {
        return store.listProfiles();
    }

    public AlphaRsiDtos.EaProfileRecord saveProfile(AlphaRsiDtos.EaProfileRequest req) {
        if (req == null || req.eaName() == null || req.eaName().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "EA 名称不能为空");
        }
        long now = System.currentTimeMillis();
        String id = (req.profileId() != null && !req.profileId().isBlank())
                ? req.profileId().trim()
                : "ea_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String symbol = (req.symbol() == null || req.symbol().isBlank()) ? "XAUUSD" : req.symbol().trim().toUpperCase();
        String basePath = (req.baseMq5Path() == null) ? "" : req.baseMq5Path().trim();
        List<String> coreFiles = (req.coreFiles() == null || req.coreFiles().isEmpty())
                ? List.of("Core/FeatureExtractor.mqh", "Core/FeatureSnapshotLogger.mqh")
                : req.coreFiles();
        List<String> slots = (req.evolvableSlots() == null || req.evolvableSlots().isEmpty())
                ? List.of("Slots/AlphaParams.mqh", "Slots/AlphaEntryFilter.mqh", "Slots/AlphaExitRule.mqh")
                : req.evolvableSlots();
        Map<String, Object> bounds = req.paramBounds() != null ? req.paramBounds() : Map.of();
        String setContent = req.baseSetContent() != null ? req.baseSetContent() : "";

        AlphaRsiDtos.EaProfileRecord rec = new AlphaRsiDtos.EaProfileRecord(
                id,
                req.eaName().trim(),
                symbol,
                req.magicNumber(),
                basePath,
                sha256Hex(String.join("|", coreFiles) + "|" + basePath),
                coreFiles,
                slots,
                bounds,
                setContent,
                sha256Hex(setContent),
                "ACTIVE",
                now,
                now
        );
        return store.upsertProfile(rec);
    }

    public AlphaRsiDtos.HarnessConfig getHarnessConfig() {
        return harnessConfig.get();
    }

    public AlphaRsiDtos.HarnessConfig updateHarnessConfig(AlphaRsiDtos.HarnessConfig cfg) {
        if (cfg == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Harness 配置不能为空");
        }
        AlphaRsiDtos.HarnessConfig sanitized = new AlphaRsiDtos.HarnessConfig(
                Math.max(20, cfg.minOosTrades()),
                Math.min(1.0, Math.max(0.1, cfg.minWfaProfitableFoldRatio())),
                Math.min(1.0, Math.max(0.1, cfg.minOosIsExpectancyRatio())),
                Math.max(1.0, cfg.minStressPf()),
                Math.min(1.0, Math.max(0.1, cfg.minPlateauRetention())),
                Math.min(10, Math.max(1, cfg.maxMutatedParams())),
                Math.min(200, Math.max(1, cfg.maxGenerations())),
                Math.min(50, Math.max(1, cfg.earlyStopPatience())),
                Math.max(10_000, cfg.maxTotalTokens()),
                (cfg.defaultProvider() == null || cfg.defaultProvider().isBlank()) ? "auto" : cfg.defaultProvider().trim(),
                cfg.defaultModel() == null ? "" : cfg.defaultModel().trim()
        );
        harnessConfig.set(sanitized);
        return sanitized;
    }

    private AlphaRsiDtos.AttributionSummary computeSummaryLocally(List<AlphaRsiDtos.SnapshotRecord> snaps) {
        List<AlphaRsiDtos.SnapshotRecord> exec = snaps.stream()
                .filter(s -> "EXECUTED".equalsIgnoreCase(s.signalAction()))
                .toList();
        int n = exec.size();
        int filtered = snaps.size() - n;
        double grossWin = 0, grossLoss = 0, sumNet = 0, sumR = 0;
        int winCount = 0, lossCount = 0;
        double eq = 0, peak = 0, maxDd = 0;
        double slipSum = 0; int slipCnt = 0;
        double liveSlipSum = 0; int liveSlipCnt = 0;
        double btSlipSum = 0; int btSlipCnt = 0;

        for (AlphaRsiDtos.SnapshotRecord s : exec) {
            double p = s.netProfitUsd() != null ? s.netProfitUsd() : 0.0;
            double r = s.rMultiple() != null ? s.rMultiple() : 0.0;
            sumNet += p;
            sumR += r;
            if (p > 0) { grossWin += p; winCount++; }
            else if (p < 0) { grossLoss += Math.abs(p); lossCount++; }
            eq += p;
            if (eq > peak) peak = eq;
            maxDd = Math.max(maxDd, peak - eq);
            if (s.expectedSlippagePips() != null) {
                slipSum += s.expectedSlippagePips();
                slipCnt++;
                if ("LIVE".equalsIgnoreCase(s.runMode())) { liveSlipSum += s.expectedSlippagePips(); liveSlipCnt++; }
                else if ("BACKTEST".equalsIgnoreCase(s.runMode())) { btSlipSum += s.expectedSlippagePips(); btSlipCnt++; }
            }
        }

        double pf = grossLoss > 1e-9 ? round4(grossWin / grossLoss) : (grossWin > 0 ? 9.99 : 0.0);
        double winRate = n > 0 ? round4((double) winCount / n) : 0.0;
        double avgWin = winCount > 0 ? round2(grossWin / winCount) : 0.0;
        double avgLoss = lossCount > 0 ? round2(grossLoss / lossCount) : 0.0;
        double payoff = avgLoss > 1e-9 ? round4(avgWin / avgLoss) : 0.0;
        Double avgSlip = slipCnt > 0 ? round4(slipSum / slipCnt) : null;
        Double drift = (liveSlipCnt > 0 && btSlipCnt > 0)
                ? round4((liveSlipSum / liveSlipCnt) - (btSlipSum / btSlipCnt))
                : null;

        return new AlphaRsiDtos.AttributionSummary(
                snaps.size(), n, filtered, winRate, pf, round2(sumNet),
                n > 0 ? round2(sumNet / n) : 0.0,
                n > 0 ? round4(sumR / n) : 0.0,
                round2(maxDd), avgWin, avgLoss, payoff, avgSlip, drift, "java"
        );
    }

    private AlphaRsiDtos.HeatmapResponse computeHeatmapLocally(
            List<AlphaRsiDtos.SnapshotRecord> snaps, String xFactor, String yFactor, int bins, String metric) {
        List<AlphaRsiDtos.SnapshotRecord> exec = snaps.stream()
                .filter(s -> "EXECUTED".equalsIgnoreCase(s.signalAction()))
                .toList();
        BucketAssignment xa = assignBuckets(exec, xFactor, bins);
        BucketAssignment ya = assignBuckets(exec, yFactor, bins);

        Map<String, List<AlphaRsiDtos.SnapshotRecord>> grid = new HashMap<>();
        Map<Integer, List<AlphaRsiDtos.SnapshotRecord>> xGroups = new HashMap<>();
        for (int i = 0; i < exec.size(); i++) {
            int xi = xa.indices().get(i);
            int yi = ya.indices().get(i);
            grid.computeIfAbsent(xi + ":" + yi, k -> new ArrayList<>()).add(exec.get(i));
            xGroups.computeIfAbsent(xi, k -> new ArrayList<>()).add(exec.get(i));
        }

        List<AlphaRsiDtos.HeatmapCell> cells = new ArrayList<>();
        for (int xi = 0; xi < xa.labels().size(); xi++) {
            for (int yi = 0; yi < ya.labels().size(); yi++) {
                List<AlphaRsiDtos.SnapshotRecord> b = grid.getOrDefault(xi + ":" + yi, List.of());
                GroupStat st = calcGroupStat(b);
                double mv = switch (metric) {
                    case "expectancy_usd" -> st.expUsd;
                    case "profit_factor" -> st.pf;
                    case "win_rate" -> round2(st.winRate * 100.0);
                    case "count" -> b.size();
                    default -> st.expR;
                };
                cells.add(new AlphaRsiDtos.HeatmapCell(
                        xi, yi, xa.labels().get(xi), ya.labels().get(yi),
                        b.size(), b.size() < LOW_SAMPLE_THRESHOLD, mv,
                        st.expR, st.expUsd, st.pf, st.winRate, st.medianR, st.ciLow, st.ciHigh
                ));
            }
        }

        List<AlphaRsiDtos.BucketStats> xSeries = new ArrayList<>();
        for (int xi = 0; xi < xa.labels().size(); xi++) {
            List<AlphaRsiDtos.SnapshotRecord> b = xGroups.getOrDefault(xi, List.of());
            GroupStat st = calcGroupStat(b);
            xSeries.add(new AlphaRsiDtos.BucketStats(
                    xa.labels().get(xi), b.size(), b.size() < LOW_SAMPLE_THRESHOLD,
                    st.expR, st.expUsd, st.pf, st.winRate, st.avgSlip
            ));
        }

        return new AlphaRsiDtos.HeatmapResponse(
                xFactor, yFactor, metric, LOW_SAMPLE_THRESHOLD,
                xa.labels(), ya.labels(), cells, xSeries, "java"
        );
    }

    private record BucketAssignment(List<String> labels, List<Integer> indices) {}
    private record GroupStat(double expR, double expUsd, double pf, double winRate, double medianR, double ciLow, double ciHigh, Double avgSlip) {}

    private BucketAssignment assignBuckets(List<AlphaRsiDtos.SnapshotRecord> snaps, String factor, int bins) {
        if ("session_bucket".equals(factor)) {
            List<String> labels = new ArrayList<>();
            for (String s : SESSION_ORDER) {
                if (snaps.stream().anyMatch(item -> s.equals(item.sessionBucket()))) labels.add(s);
            }
            if (labels.isEmpty()) labels.addAll(SESSION_ORDER);
            Map<String, Integer> idxMap = new HashMap<>();
            for (int i = 0; i < labels.size(); i++) idxMap.put(labels.get(i), i);
            List<Integer> idxs = snaps.stream().map(s -> idxMap.getOrDefault(s.sessionBucket(), 0)).toList();
            return new BucketAssignment(labels, idxs);
        }
        if ("hour_utc".equals(factor)) {
            int step = Math.max(1, 24 / Math.min(bins, 12));
            List<String> labels = new ArrayList<>();
            for (int h = 0; h < 24; h += step) labels.add(String.format("%02d:00", h));
            List<Integer> idxs = snaps.stream().map(s -> Math.min(s.hourUtc() / step, labels.size() - 1)).toList();
            return new BucketAssignment(labels, idxs);
        }
        if ("regime_state".equals(factor)) {
            List<String> labels = snaps.stream().map(s -> s.regimeState() == null ? "UNKNOWN" : s.regimeState())
                    .distinct().sorted().toList();
            if (labels.isEmpty()) labels = List.of("UNKNOWN");
            Map<String, Integer> idxMap = new HashMap<>();
            for (int i = 0; i < labels.size(); i++) idxMap.put(labels.get(i), i);
            List<Integer> idxs = snaps.stream().map(s -> idxMap.getOrDefault(s.regimeState(), 0)).toList();
            return new BucketAssignment(labels, idxs);
        }

        List<Double> vals = snaps.stream().map(s -> extractNumericFactor(s, factor)).toList();
        double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
        for (Double v : vals) {
            if (v != null && Double.isFinite(v)) {
                lo = Math.min(lo, v);
                hi = Math.max(hi, v);
            }
        }
        if (!Double.isFinite(lo)) {
            return new BucketAssignment(List.of("N/A"), snaps.stream().map(s -> 0).toList());
        }
        if (Math.abs(hi - lo) < 1e-9) {
            return new BucketAssignment(List.of(String.format(Locale.US, "%.2f", lo)), snaps.stream().map(s -> 0).toList());
        }
        double step = (hi - lo) / bins;
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < bins; i++) {
            labels.add(String.format(Locale.US, "[%.2f, %.2f]", lo + i * step, lo + (i + 1) * step));
        }
        List<Integer> idxs = new ArrayList<>(vals.size());
        for (Double v : vals) {
            if (v == null || !Double.isFinite(v)) idxs.add(0);
            else idxs.add(Math.min(bins - 1, Math.max(0, (int) ((v - lo) / step))));
        }
        return new BucketAssignment(labels, idxs);
    }

    private static Double extractNumericFactor(AlphaRsiDtos.SnapshotRecord s, String factor) {
        return switch (factor) {
            case "atr_pct_rank_60m" -> s.atrPctRank60m();
            case "atr_m1_pips" -> s.atrM1Pips();
            case "atr_m5_pips" -> s.atrM5Pips();
            case "move_5s_atr_ratio" -> s.move5sAtrRatio();
            case "move_30s_atr_ratio" -> s.move30sAtrRatio();
            case "spread_atr_ratio" -> s.spreadAtrRatio();
            case "spread_pips" -> s.spreadPips();
            case "dist_ema20_atr" -> s.distEma20Atr();
            case "tick_rate_zscore_30s" -> s.tickRateZscore30s();
            case "weekday_utc" -> (double) s.weekdayUtc();
            case "hold_duration_sec" -> s.holdDurationSec() != null ? s.holdDurationSec().doubleValue() : null;
            default -> null;
        };
    }

    private GroupStat calcGroupStat(List<AlphaRsiDtos.SnapshotRecord> items) {
        int n = items.size();
        if (n == 0) return new GroupStat(0, 0, 0, 0, 0, 0, 0, null);
        double grossWin = 0, grossLoss = 0, sumP = 0, sumR = 0, slipSum = 0;
        int wins = 0, slipCnt = 0;
        List<Double> rs = new ArrayList<>(n);
        for (AlphaRsiDtos.SnapshotRecord s : items) {
            double p = s.netProfitUsd() != null ? s.netProfitUsd() : 0.0;
            double r = s.rMultiple() != null ? s.rMultiple() : 0.0;
            sumP += p;
            sumR += r;
            rs.add(r);
            if (p > 0) { grossWin += p; wins++; }
            else if (p < 0) { grossLoss += Math.abs(p); }
            if (s.expectedSlippagePips() != null) { slipSum += s.expectedSlippagePips(); slipCnt++; }
        }
        double expR = round4(sumR / n);
        double expUsd = round2(sumP / n);
        double pf = grossLoss > 1e-9 ? round4(grossWin / grossLoss) : (grossWin > 0 ? 9.99 : 0.0);
        double wr = round4((double) wins / n);
        rs.sort(Double::compareTo);
        double medianR = round4(n % 2 == 1 ? rs.get(n / 2) : (rs.get(n / 2 - 1) + rs.get(n / 2)) * 0.5);
        double ciLow = expR, ciHigh = expR;
        if (n > 1) {
            double mean = sumR / n;
            double var = 0;
            for (double r : rs) var += (r - mean) * (r - mean);
            double se = Math.sqrt(var / (n - 1)) / Math.sqrt(n);
            ciLow = round4(mean - 1.96 * se);
            ciHigh = round4(mean + 1.96 * se);
        }
        return new GroupStat(expR, expUsd, pf, wr, medianR, ciLow, ciHigh, slipCnt > 0 ? round4(slipSum / slipCnt) : null);
    }

    private List<AlphaRsiDtos.SnapshotRecord> parseCsv(
            String content, String defMode, String defRole, String defSource, String profileId, List<String> warnings) {
        String[] lines = content.split("\\r?\\n");
        if (lines.length < 2) {
            throw new BizException(ErrorCode.BAD_REQUEST, "CSV 至少需要包含表头和 1 行数据");
        }
        String[] headers = lines[0].split(",", -1);
        Map<String, Integer> col = new HashMap<>();
        for (int i = 0; i < headers.length; i++) {
            col.put(headers[i].trim().toLowerCase(Locale.ROOT), i);
        }
        List<AlphaRsiDtos.SnapshotRecord> out = new ArrayList<>();
        for (int r = 1; r < lines.length; r++) {
            String line = lines[r].trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split(",", -1);
            try {
                Map<String, Object> map = new HashMap<>();
                for (var e : col.entrySet()) {
                    if (e.getValue() < parts.length) {
                        map.put(e.getKey(), parts[e.getValue()].trim());
                    }
                }
                out.add(toSnapshot(map, defMode, defRole, defSource, profileId, r));
            } catch (BizException be) {
                throw be;
            } catch (Exception ex) {
                warnings.add("第 " + (r + 1) + " 行解析跳过: " + ex.getMessage());
            }
        }
        return out;
    }

    private List<AlphaRsiDtos.SnapshotRecord> parseJsonl(
            String content, String defMode, String defRole, String defSource, String profileId, List<String> warnings) {
        String[] lines = content.split("\\r?\\n");
        List<AlphaRsiDtos.SnapshotRecord> out = new ArrayList<>();
        for (int r = 0; r < lines.length; r++) {
            String line = lines[r].trim();
            if (line.isEmpty()) continue;
            try {
                Map<String, Object> map = mapper.readValue(line, new TypeReference<>() {});
                out.add(toSnapshot(map, defMode, defRole, defSource, profileId, r + 1));
            } catch (BizException be) {
                throw be;
            } catch (Exception ex) {
                warnings.add("第 " + (r + 1) + " 行 JSONL 解析跳过: " + ex.getMessage());
            }
        }
        return out;
    }

    private AlphaRsiDtos.SnapshotRecord toSnapshot(
            Map<String, Object> m, String defMode, String defRole, String defSource, String profileId, int rowIdx) {
        String role = normalizeDatasetRole(strVal(m, "dataset_role", defRole));
        String mode = normalizeMode(strVal(m, "run_mode", defMode));
        String source = strVal(m, "source_ref_id", defSource);
        String uid = strVal(m, "signal_uid", source + "_row_" + rowIdx);
        String symbol = strVal(m, "symbol", "XAUUSD").toUpperCase(Locale.ROOT);
        String dir = strVal(m, "direction", "BUY").toUpperCase(Locale.ROOT);
        if (!"BUY".equals(dir) && !"SELL".equals(dir)) dir = "BUY";
        String action = strVal(m, "signal_action", "EXECUTED").toUpperCase(Locale.ROOT);
        long openMs = longVal(m, "open_time_utc_ms", System.currentTimeMillis());
        var zdt = Instant.ofEpochMilli(openMs).atZone(ZoneOffset.UTC);
        int hour = intVal(m, "hour_utc", zdt.getHour());
        int weekday = intVal(m, "weekday_utc", zdt.getDayOfWeek().getValue());
        String session = strVal(m, "session_bucket", resolveSessionBucket(hour));

        return new AlphaRsiDtos.SnapshotRecord(
                strVal(m, "schema_version", "v1"),
                mode, role, source, profileId, uid,
                longVal(m, "deal_ticket", 0L),
                longVal(m, "magic_number", 0L),
                symbol, dir, action, openMs,
                nullableLong(m, "close_time_utc_ms"),
                session, hour, weekday,
                nullableDouble(m, "atr_m1_pips"),
                nullableDouble(m, "atr_m5_pips"),
                nullableDouble(m, "atr_pct_rank_60m"),
                nullableDouble(m, "move_5s_atr_ratio"),
                nullableDouble(m, "move_30s_atr_ratio"),
                nullableDouble(m, "spread_atr_ratio"),
                nullableDouble(m, "spread_pips"),
                nullableDouble(m, "dist_ema20_atr"),
                nullableDouble(m, "tick_rate_zscore_30s"),
                strVal(m, "regime_state", "UNKNOWN"),
                nullableDouble(m, "expected_slippage_pips"),
                nullableDouble(m, "net_profit_usd"),
                nullableDouble(m, "r_multiple"),
                nullableDouble(m, "mfe_atr"),
                nullableDouble(m, "mae_atr"),
                nullableLong(m, "hold_duration_sec"),
                Map.of()
        );
    }

    private Map<String, Object> toPythonSnapshotMap(AlphaRsiDtos.SnapshotRecord s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema_version", s.schemaVersion());
        m.put("run_mode", s.runMode());
        m.put("dataset_role", s.datasetRole());
        m.put("source_ref_id", s.sourceRefId());
        m.put("signal_uid", s.signalUid());
        m.put("deal_ticket", s.dealTicket());
        m.put("magic_number", s.magicNumber());
        m.put("symbol", s.symbol());
        m.put("direction", s.direction());
        m.put("signal_action", s.signalAction());
        m.put("open_time_utc_ms", s.openTimeUtcMs());
        m.put("close_time_utc_ms", s.closeTimeUtcMs());
        m.put("session_bucket", s.sessionBucket());
        m.put("hour_utc", s.hourUtc());
        m.put("weekday_utc", s.weekdayUtc());
        m.put("atr_m1_pips", s.atrM1Pips());
        m.put("atr_m5_pips", s.atrM5Pips());
        m.put("atr_pct_rank_60m", s.atrPctRank60m());
        m.put("move_5s_atr_ratio", s.move5sAtrRatio());
        m.put("move_30s_atr_ratio", s.move30sAtrRatio());
        m.put("spread_atr_ratio", s.spreadAtrRatio());
        m.put("spread_pips", s.spreadPips());
        m.put("dist_ema20_atr", s.distEma20Atr());
        m.put("tick_rate_zscore_30s", s.tickRateZscore30s());
        m.put("regime_state", s.regimeState());
        m.put("expected_slippage_pips", s.expectedSlippagePips());
        m.put("net_profit_usd", s.netProfitUsd());
        m.put("r_multiple", s.rMultiple());
        m.put("mfe_atr", s.mfeAtr());
        m.put("mae_atr", s.maeAtr());
        m.put("hold_duration_sec", s.holdDurationSec());
        return m;
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) return "BACKTEST";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        return ("LIVE".equals(u) || "DEMO".equals(u) || "BACKTEST".equals(u)) ? u : "BACKTEST";
    }

    private static String normalizeDatasetRole(String raw) {
        if (raw == null || raw.isBlank()) return "UNASSIGNED";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (FORBIDDEN_ROLES.contains(u)) {
            throw new BizException(ErrorCode.FORBIDDEN, "红线拦截：严禁导入或向 α-Rsi 归因/进化模块喂入 HOLDOUT 盲测数据。");
        }
        return Set.of("UNASSIGNED", "TRAIN", "VALID", "LIVE_OBS").contains(u) ? u : "UNASSIGNED";
    }

    private static String resolveSessionBucket(int hourUtc) {
        if (hourUtc == 21 || hourUtc == 22) return "ROLLOVER";
        if (hourUtc >= 23 || hourUtc < 7) return "ASIA";
        if (hourUtc >= 7 && hourUtc < 9) return "LONDON_OPEN";
        if (hourUtc >= 9 && hourUtc < 13) return "LONDON_CORE";
        if (hourUtc >= 13 && hourUtc < 17) return "NY_OVERLAP";
        return "NY_LATE";
    }

    private static String normalizeBaseUrl(String raw) {
        String u = (raw == null || raw.isBlank())
                ? "http://127.0.0.1:8095"
                : raw.trim();
        URI uri = URI.create(u);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !Set.of("", "/").contains(uri.getRawPath())) {
            throw new IllegalArgumentException("Expected an α-Rsi agent URL on 127.0.0.1");
        }
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    private static String strVal(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private static long longVal(Map<String, Object> m, String k, long def) {
        Long v = nullableLong(m, k);
        return v != null ? v : def;
    }

    private static int intVal(Map<String, Object> m, String k, int def) {
        Long v = nullableLong(m, k);
        return v != null ? v.intValue() : def;
    }

    private static Long nullableLong(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        return Long.parseLong(s);
    }

    private static Double nullableDouble(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null) return null;
        if (v instanceof Number n) return n.doubleValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        return Double.parseDouble(s);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asListOfMaps(Object obj) {
        return obj instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "0".repeat(64);
        }
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
