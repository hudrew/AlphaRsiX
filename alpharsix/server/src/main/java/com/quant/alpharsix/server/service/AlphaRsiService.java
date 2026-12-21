package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.util.AtomicFileUtils;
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
import java.nio.file.Files;
import java.nio.file.Path;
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
    private static final String HARNESS_CONFIG_FILE = "alpha-rsi-harness.yaml";
    private static final String HARNESS_CONFIG_KEY = "alpha_rsi_harness";
    private static final Set<String> FORBIDDEN_ROLES = Set.of("HOLDOUT", "BLIND", "TEST_HOLDOUT");
    private static final Set<String> ALLOWED_PROVIDERS = Set.of(
            "auto", "deepseek", "dashscope", "openai", "openrouter", "ollama", "mock"
    );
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
    private final ObjectMapper yamlMapper = JsonYamlUtils.yamlMapper();

    private final AtomicReference<AlphaRsiDtos.HarnessConfig> harnessConfig = new AtomicReference<>(
            AlphaRsiDtos.HarnessConfig.defaults()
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
        this.harnessConfig.set(loadHarnessConfigSafe());
    }

    public AlphaRsiDtos.AlphaRsiHealth getHealth() {
        boolean pyOnline = false;
        String pyStatus = "OFFLINE";
        String pyProvider = "";
        String pyModel = "";
        String pyError = null;
        List<Map<String, Object>> configuredProviders = List.of();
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
                configuredProviders = asListOfMaps(parsed.get("configuredProviders"));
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
                store.countRunningCampaigns(),
                store.countPendingApprovals(),
                true,
                System.currentTimeMillis(),
                configuredProviders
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
        AlphaRsiDtos.EaProfileRecord existing = store.getProfile(id);
        long createdAt = existing != null ? existing.createdAtUtcMs() : now;

        String symbol = (req.symbol() == null || req.symbol().isBlank()) ? "XAUUSD" : req.symbol().trim().toUpperCase(Locale.ROOT);
        String basePath = (req.baseMq5Path() == null) ? "" : req.baseMq5Path().trim();
        validateNoPathTraversal(basePath, "baseMq5Path");

        List<String> coreFiles = (req.coreFiles() == null || req.coreFiles().isEmpty())
                ? List.of("Core/FeatureExtractor.mqh", "Core/FeatureSnapshotLogger.mqh")
                : req.coreFiles().stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String cf : coreFiles) {
            validateNoPathTraversal(cf, "coreFiles");
        }

        List<String> slots = (req.evolvableSlots() == null || req.evolvableSlots().isEmpty())
                ? List.of("Slots/AlphaParams.mqh", "Slots/AlphaEntryFilter.mqh", "Slots/AlphaExitRule.mqh")
                : req.evolvableSlots().stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String sl : slots) {
            validateNoPathTraversal(sl, "evolvableSlots");
            String norm = sl.replace('\\', '/').toLowerCase(Locale.ROOT);
            if (norm.startsWith("core/") || norm.contains("/core/")) {
                throw new BizException(ErrorCode.FORBIDDEN, "红线拦截：Core/ 只读底座文件严禁加入可进化插槽白名单: " + sl);
            }
        }

        Map<String, Object> bounds = sanitizeParamBounds(req.paramBounds());
        String setContent = req.baseSetContent() != null ? req.baseSetContent() : "";
        String status = (req.status() == null || req.status().isBlank())
                ? (existing != null ? existing.status() : "ACTIVE")
                : req.status().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("ACTIVE", "ARCHIVED").contains(status)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不支持的 EA 状态: " + status);
        }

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
                status,
                createdAt,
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
        AlphaRsiDtos.HarnessConfig sanitized = sanitizeHarnessConfig(cfg);
        persistHarnessConfig(sanitized);
        harnessConfig.set(sanitized);
        return sanitized;
    }

    private AlphaRsiDtos.HarnessConfig loadHarnessConfigSafe() {
        Path path = properties.resolveSiblingConfig(HARNESS_CONFIG_FILE);
        if (!Files.isRegularFile(path)) {
            return AlphaRsiDtos.HarnessConfig.defaults();
        }
        try {
            AlphaRsiDtos.HarnessConfig loaded = yamlMapper.readValue(path.toFile(), AlphaRsiDtos.HarnessConfig.class);
            return loaded != null ? sanitizeHarnessConfig(loaded) : AlphaRsiDtos.HarnessConfig.defaults();
        } catch (Exception ex) {
            AtomicFileUtils.backupCorruptFileQuietly(path);
            log.warn("Failed to load {}, falling back to defaults: {}", path, ex.getMessage());
            return AlphaRsiDtos.HarnessConfig.defaults();
        }
    }

    private void persistHarnessConfig(AlphaRsiDtos.HarnessConfig cfg) {
        Path path = properties.resolveSiblingConfig(HARNESS_CONFIG_FILE);
        try {
            if (portalContext != null && portalContext.getConfigHistoryService() != null) {
                portalContext.getConfigHistoryService().snapshotBeforeWrite(HARNESS_CONFIG_KEY, "ui_save");
            }
            AtomicFileUtils.writeStringAtomic(path, yamlMapper.writeValueAsString(cfg));
        } catch (Exception ex) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "持久化 Harness 配置失败: " + ex.getMessage());
        }
    }

    private static AlphaRsiDtos.HarnessConfig sanitizeHarnessConfig(AlphaRsiDtos.HarnessConfig cfg) {
        AlphaRsiDtos.HarnessConfig def = AlphaRsiDtos.HarnessConfig.defaults();
        String provider = (cfg.defaultProvider() == null || cfg.defaultProvider().isBlank())
                ? def.defaultProvider()
                : cfg.defaultProvider().trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_PROVIDERS.contains(provider)) {
            provider = def.defaultProvider();
        }
        double trimFraction = cfg.trimTopFraction() != null ? cfg.trimTopFraction() : def.trimTopFraction();
        int trimMin = cfg.trimMinCount() != null ? cfg.trimMinCount() : def.trimMinCount();
        double maxCorr = cfg.maxCorrelationExisting() != null ? cfg.maxCorrelationExisting() : def.maxCorrelationExisting();
        int minEmbargo = cfg.minEmbargoSec() != null ? cfg.minEmbargoSec() : def.minEmbargoSec();
        int maxWallMin = cfg.maxWallTimeMin() != null ? cfg.maxWallTimeMin() : def.maxWallTimeMin();

        // Enforce quantitative hard floors (never weaken gates below safety floor)
        return new AlphaRsiDtos.HarnessConfig(
                Math.min(1000, Math.max(50, cfg.minOosTrades())),
                round4(Math.min(1.0, Math.max(0.50, cfg.minWfaProfitableFoldRatio()))),
                round4(Math.min(1.0, Math.max(0.40, cfg.minOosIsExpectancyRatio()))),
                round4(Math.min(5.0, Math.max(1.10, cfg.minStressPf()))),
                round4(Math.min(1.0, Math.max(0.60, cfg.minPlateauRetention()))),
                Math.min(5, Math.max(1, cfg.maxMutatedParams())),
                Math.min(100, Math.max(1, cfg.maxGenerations())),
                Math.min(20, Math.max(2, cfg.earlyStopPatience())),
                Math.min(2_000_000, Math.max(10_000, cfg.maxTotalTokens())),
                provider,
                cfg.defaultModel() == null ? "" : cfg.defaultModel().trim(),
                round4(Math.min(0.10, Math.max(0.01, trimFraction))),
                Math.min(20, Math.max(2, trimMin)),
                round4(Math.min(0.80, Math.max(0.30, maxCorr))),
                Math.min(86_400, Math.max(1800, minEmbargo)),
                Math.min(480, Math.max(10, maxWallMin))
        );
    }

    private static void validateNoPathTraversal(String raw, String field) {
        if (raw == null || raw.isBlank()) return;
        String norm = raw.replace('\\', '/');
        if (norm.contains("..")) {
            throw new BizException(ErrorCode.BAD_REQUEST, field + " 严禁包含路径穿越片段 (..): " + raw);
        }
    }

    private static Map<String, Object> sanitizeParamBounds(Map<String, Object> rawBounds) {
        if (rawBounds == null || rawBounds.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (var entry : rawBounds.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim();
            if (key.isEmpty()) continue;
            if (!(entry.getValue() instanceof Map<?, ?> m)) {
                throw new BizException(ErrorCode.BAD_REQUEST, "参数边界配置格式错误: " + key);
            }
            Double minVal = toFiniteDouble(m.get("min"));
            Double maxVal = toFiniteDouble(m.get("max"));
            if (minVal == null || maxVal == null || maxVal <= minVal) {
                throw new BizException(ErrorCode.BAD_REQUEST, "参数 " + key + " 边界非法：必须满足 min < max");
            }
            Double stepVal = toFiniteDouble(m.get("step"));
            if (stepVal != null && stepVal <= 0.0) {
                throw new BizException(ErrorCode.BAD_REQUEST, "参数 " + key + " 步长必须大于 0");
            }
            Map<String, Object> clean = new LinkedHashMap<>();
            clean.put("min", minVal);
            clean.put("max", maxVal);
            if (stepVal != null) clean.put("step", stepVal);
            if (m.get("integer") instanceof Boolean b) clean.put("integer", b);
            out.put(key, clean);
        }
        return out;
    }

    private static Double toFiniteDouble(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        try {
            double d = Double.parseDouble(String.valueOf(val).trim());
            return Double.isFinite(d) ? d : null;
        } catch (Exception ignored) {
            return null;
        }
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
        List<String> headers = splitCsvLine(lines[0]);
        Map<String, Integer> col = new HashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            col.put(headers.get(i).trim().toLowerCase(Locale.ROOT), i);
        }
        List<AlphaRsiDtos.SnapshotRecord> out = new ArrayList<>();
        for (int r = 1; r < lines.length; r++) {
            String line = lines[r].trim();
            if (line.isEmpty()) continue;
            List<String> parts = splitCsvLine(line);
            try {
                Map<String, Object> map = new HashMap<>();
                for (var e : col.entrySet()) {
                    if (e.getValue() < parts.size()) {
                        map.put(e.getKey(), parts.get(e.getValue()).trim());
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
                parseExtraFeatures(m.get("extra_features_json"))
        );
    }

    private static List<String> splitCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    fields.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(c);
                }
            }
        }
        fields.add(cur.toString());
        return fields;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseExtraFeatures(Object raw) {
        if (raw == null) return Map.of();
        if (raw instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty() || "{}".equals(text)) return Map.of();
        try {
            return mapper.readValue(text, new TypeReference<>() {});
        } catch (Exception ignored) {
            return Map.of();
        }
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

    public List<AlphaRsiDtos.CampaignRecord> listCampaigns() {
        return store.listCampaigns();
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
        AlphaRsiDtos.HarnessConfig cfg = harnessConfig.get();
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
        String symbol = (req.symbol() == null || req.symbol().isBlank())
                ? profile.symbol() : req.symbol().trim().toUpperCase(Locale.ROOT);
        int wfaFolds = req.wfaFolds() == null ? 4 : Math.max(1, Math.min(12, req.wfaFolds()));
        int maxGen = req.maxGenerations() == null ? cfg.maxGenerations() : Math.max(1, Math.min(100, req.maxGenerations()));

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
                "RUNNING",
                null,
                actor != null ? actor : "admin",
                now,
                now
        );
        return store.upsertCampaign(rec);
    }

    public List<AlphaRsiDtos.TrialRecord> listTrials(String campaignId) {
        return store.listTrials(campaignId);
    }

    public List<AlphaRsiDtos.EvolutionMemoryRecord> listMemories(String campaignId, int limit) {
        return store.listMemories(campaignId, Math.max(1, Math.min(200, limit)));
    }

    public AlphaRsiDtos.TrialRecord stepCampaign(String campaignId, AlphaRsiDtos.StepCampaignRequest req, String actor) {
        long started = System.currentTimeMillis();
        AlphaRsiDtos.CampaignRecord campaign = store.getCampaign(campaignId);
        if (campaign == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "未找到进化战役: " + campaignId);
        }
        if ("COMPLETED".equals(campaign.status()) || "STOPPED".equals(campaign.status()) || "BUDGET_EXCEEDED".equals(campaign.status())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "战役已结束，当前状态: " + campaign.status());
        }
        AlphaRsiDtos.EaProfileRecord profile = store.getProfile(campaign.profileId());
        if (profile == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "关联 EA Profile 不存在: " + campaign.profileId());
        }

        int nextGen = campaign.currentGeneration() + 1;
        int nextSeq = campaign.totalTrialsN() + 1;
        int profileCumulativeN = store.countProfileCumulativeTrials(profile.profileId()) + 1;
        // Always evaluate using the campaign's frozen policy snapshot (never allow mid-campaign gate weakening)
        AlphaRsiDtos.HarnessConfig cfg = effectiveCampaignPolicy(campaign);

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
            guardrailReport = runMql5Audit(req.slotSourceToAudit());
            guardrailOk = Boolean.TRUE.equals(guardrailReport.get("passed"));
        }

        String trialId = "trl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long now = System.currentTimeMillis();

        Map<String, Object> isMetrics = Map.of("expectancy", req.isExpectancy());
        Map<String, Object> oosMetrics = Map.of(
                "trades", req.oosTrades(),
                "expectancy", req.oosExpectancy(),
                "calmar", req.oosCalmar(),
                "pf", req.oosPf(),
                "wfa_profitable_fold_ratio", req.wfaProfitableFoldRatio()
        );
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

        AlphaRsiDtos.TrialRecord trial = new AlphaRsiDtos.TrialRecord(
                trialId,
                campaignId,
                nextGen,
                nextSeq,
                req.parentTrialId(),
                req.hypothesis() != null ? req.hypothesis() : Map.of("rationale", mutation.getOrDefault("rationale", "")),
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
                now
        );
        store.appendTrial(trial);

        // Append structured lesson to t_rsi_evolution_memory
        String lessonType = switch (finalVerdict) {
            case "REJECTED_GUARDRAIL" -> "CODE_PITFALL";
            default -> "GATE_STRESS_COST".equals(rejectCode) ? "FRICTION_FAILURE"
                    : ("GATE_MIN_TRADES".equals(rejectCode) ? "LOW_SAMPLE" : "OVERFIT_TRAP");
        };
        store.appendMemory(new AlphaRsiDtos.EvolutionMemoryRecord(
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
        ));

        // Update campaign aggregate state (monotonic total_trials_n)
        String nextStatus = nextGen >= campaign.maxGenerations() ? "COMPLETED" : "RUNNING";
        String stopReason = "COMPLETED".equals(nextStatus) ? "达到最大进化代数 maxGenerations=" + campaign.maxGenerations() : null;
        store.upsertCampaign(new AlphaRsiDtos.CampaignRecord(
                campaign.campaignId(),
                campaign.campaignName(),
                campaign.profileId(),
                campaign.seedDiagnosisId(),
                campaign.symbol(),
                campaign.evolutionLevel(),
                campaign.datasetRole(),
                campaign.trainStartUtcMs(),
                campaign.trainEndUtcMs(),
                campaign.validStartUtcMs(),
                campaign.validEndUtcMs(),
                campaign.embargoSec(),
                campaign.wfaFolds(),
                campaign.harnessPolicy(),
                campaign.budgetConfig(),
                campaign.maxGenerations(),
                nextGen,
                nextSeq,
                campaign.tokenUsageTotal(),
                campaign.bestTrialId(),
                campaign.bestFitnessScore(),
                nextStatus,
                stopReason,
                campaign.createdBy(),
                campaign.createdAtUtcMs(),
                now
        ));

        return trial;
    }

    public List<AlphaRsiDtos.CandidatePromotionRecord> listCandidates() {
        return store.listPromotions();
    }

    public AlphaRsiDtos.CandidatePromotionRecord transitionCandidate(
            String promotionId, AlphaRsiDtos.TransitionCandidateRequest req, String actor) {
        AlphaRsiDtos.CandidatePromotionRecord cur = store.getPromotion(promotionId);
        if (cur == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "未找到候选晋升记录: " + promotionId);
        }
        if (req == null || req.targetStage() == null || req.targetStage().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "targetStage 不能为空");
        }
        String target = req.targetStage().trim().toUpperCase(Locale.ROOT);
        if (!"RETIRED".equals(target)) {
            throw new BizException(ErrorCode.FORBIDDEN,
                    "尚未接入独立 Tester、一次性 HOLDOUT 与签发证据核验，候选当前仅可退役。");
        }
        if ("RETIRED".equals(cur.stage())) {
            return cur;
        }

        long now = System.currentTimeMillis();
        AlphaRsiDtos.CandidatePromotionRecord updated = new AlphaRsiDtos.CandidatePromotionRecord(
                cur.promotionId(),
                cur.trialId(),
                cur.profileId(),
                cur.symbol(),
                target,
                cur.holdoutPreregId(),
                cur.holdoutPass(),
                cur.holdoutSummary(),
                cur.demoAccountId(),
                cur.demoStartUtcMs(),
                cur.demoTradesCount(),
                cur.exportBundleSha256(),
                req.reviewerNote() != null ? req.reviewerNote().trim() : cur.reviewerNote(),
                cur.approvedBy(),
                cur.approvedAtUtcMs(),
                cur.createdAtUtcMs(),
                now
        );
        return store.upsertPromotion(updated);
    }

    private Map<String, Object> proposeL1Mutation(
            AlphaRsiDtos.CampaignRecord campaign,
            AlphaRsiDtos.EaProfileRecord profile,
            int generation,
            int maxMutatedParams,
            Map<String, Object> hypothesis) {
        try {
            String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
            Map<String, Object> pyPayload = new LinkedHashMap<>();
            pyPayload.put("symbol", campaign.symbol());
            pyPayload.put("dataset_role", campaign.datasetRole());
            pyPayload.put("generation", generation);
            pyPayload.put("base_set_content", profile.baseSetContent());
            pyPayload.put("param_bounds", profile.paramBounds());
            pyPayload.put("max_mutated_params", maxMutatedParams);
            if (hypothesis != null) pyPayload.put("hypothesis", hypothesis);

            var spec = restClient.post()
                    .uri(baseUrl + "/internal/rsi/evolution/propose-l1")
                    .contentType(MediaType.APPLICATION_JSON);
            if (properties.getRsiInternalToken() != null && !properties.getRsiInternalToken().isBlank()) {
                spec = spec.header("X-Internal-Service-Token", properties.getRsiInternalToken().trim());
            }
            String respBody = spec.body(mapper.writeValueAsString(pyPayload)).retrieve().body(String.class);
            if (respBody != null && !respBody.isBlank()) {
                return mapper.readValue(respBody, new TypeReference<>() {});
            }
        } catch (Exception ex) {
            log.warn("Python AI Harness unavailable for propose-l1, using deterministic Java fallback: {}", ex.getMessage());
        }
        String fallbackDiff = "--- base.set (" + campaign.symbol() + ")\n+++ gen_" + generation + ".set\n; java deterministic fallback";
        return Map.of(
                "mutation_diff_text", fallbackDiff,
                "artifact_sha256", sha256Hex(profile.baseSetContent() + "\n;gen=" + generation),
                "rationale", "Java deterministic L1 fallback for gen " + generation
        );
    }

    private Map<String, Object> runMql5Audit(String source) {
        try {
            String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
            var spec = restClient.post()
                    .uri(baseUrl + "/internal/rsi/guardrails/audit-mql5")
                    .contentType(MediaType.APPLICATION_JSON);
            if (properties.getRsiInternalToken() != null && !properties.getRsiInternalToken().isBlank()) {
                spec = spec.header("X-Internal-Service-Token", properties.getRsiInternalToken().trim());
            }
            String respBody = spec.body(mapper.writeValueAsString(Map.of("source", source))).retrieve().body(String.class);
            if (respBody != null && !respBody.isBlank()) {
                return mapper.readValue(respBody, new TypeReference<>() {});
            }
        } catch (Exception ex) {
            log.warn("Python AI Harness unavailable for audit-mql5, using Java fallback guardrail: {}", ex.getMessage());
        }
        List<String> violations = new ArrayList<>();
        if (source.matches("(?is).*#import\\s+\"[^\"]*\\.dll\".*")) violations.add("NO_DLL_IMPORT");
        if (source.matches("(?s).*\\b(OrderSend|OrderSendAsync|PositionClose|CTrade)\\b.*")) violations.add("NO_SLOT_ORDER_EXEC");
        if (source.matches("(?is).*\\b(WebRequest|ShellExecute[AW]?|FileDelete|SendFTP|SendMail)\\s*\\(.*")) violations.add("NO_EXTERNAL_ESCAPE");
        return Map.of("passed", violations.isEmpty(), "violations", violations);
    }

    private Map<String, Object> evaluateGates(
            AlphaRsiDtos.StepCampaignRequest req,
            int totalTrialsN,
            int profileCumulativeN,
            AlphaRsiDtos.HarnessConfig cfg) {
        try {
            String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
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

            var spec = restClient.post()
                    .uri(baseUrl + "/internal/rsi/verification/evaluate-gates")
                    .contentType(MediaType.APPLICATION_JSON);
            if (properties.getRsiInternalToken() != null && !properties.getRsiInternalToken().isBlank()) {
                spec = spec.header("X-Internal-Service-Token", properties.getRsiInternalToken().trim());
            }
            String respBody = spec.body(mapper.writeValueAsString(pyPayload)).retrieve().body(String.class);
            if (respBody != null && !respBody.isBlank()) {
                return mapper.readValue(respBody, new TypeReference<>() {});
            }
        } catch (Exception ex) {
            log.warn("Python AI Harness unavailable for evaluate-gates, using Java deterministic gate fallback: {}", ex.getMessage());
        }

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
        if (rejectCode == null && (req.stressExpectancy() <= 0.0 || req.stressPf() < cfg.minStressPf())) {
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
        double raw = Math.max(0.0, req.oosCalmar()) * Math.min(Math.max(0.0, req.oosPf()), 3.0)
                * Math.max(0.0, req.wfaProfitableFoldRatio()) * ddPen;
        double fitness = rejectCode == null ? Math.round(raw * deflated * 1_000_000.0) / 1_000_000.0 : 0.0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", rejectCode == null);
        out.put("reject_code", rejectCode);
        out.put("reject_detail", rejectDetail);
        out.put("fitness_score", fitness);
        out.put("deflated_penalty", deflated);
        out.put("computed_by", "java-deterministic-fallback");
        return out;
    }

    private AlphaRsiDtos.HarnessConfig effectiveCampaignPolicy(AlphaRsiDtos.CampaignRecord campaign) {
        AlphaRsiDtos.HarnessConfig live = harnessConfig.get();
        Map<String, Object> p = campaign.harnessPolicy();
        if (p == null || p.isEmpty()) return live;
        return sanitizeHarnessConfig(new AlphaRsiDtos.HarnessConfig(
                intVal(p, "min_oos_trades", live.minOosTrades()),
                doubleVal(p, "min_wfa_profitable_fold_ratio", live.minWfaProfitableFoldRatio()),
                doubleVal(p, "min_oos_is_expectancy_ratio", live.minOosIsExpectancyRatio()),
                doubleVal(p, "min_stress_pf", live.minStressPf()),
                doubleVal(p, "min_plateau_retention", live.minPlateauRetention()),
                intVal(p, "max_mutated_params", live.maxMutatedParams()),
                campaign.maxGenerations(),
                live.earlyStopPatience(),
                live.maxTotalTokens(),
                live.defaultProvider(),
                live.defaultModel(),
                doubleVal(p, "trim_top_fraction", live.trimTopFraction() != null ? live.trimTopFraction() : 0.02),
                intVal(p, "trim_min_count", live.trimMinCount() != null ? live.trimMinCount() : 3),
                doubleVal(p, "max_correlation_existing", live.maxCorrelationExisting() != null ? live.maxCorrelationExisting() : 0.70),
                intVal(p, "min_embargo_sec", campaign.embargoSec() > 0 ? campaign.embargoSec() : (live.minEmbargoSec() != null ? live.minEmbargoSec() : 3600)),
                live.maxWallTimeMin()
        ));
    }

    private static double doubleVal(Map<String, Object> m, String k, double def) {
        Double v = nullableDouble(m, k);
        return v != null ? v : def;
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

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
