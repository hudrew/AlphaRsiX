package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.*;

@Slf4j
@Service
public class AlphaRsiAttributionService {

    private static final int LOW_SAMPLE_THRESHOLD = 15;
    private static final List<String> SESSION_ORDER =
            List.of("ASIA", "LONDON_OPEN", "LONDON_CORE", "NY_OVERLAP", "NY_LATE", "ROLLOVER");
    private static final Set<String> ALLOWED_FACTORS = Set.of(
            "session_bucket", "hour_utc", "weekday_utc", "atr_pct_rank_60m", "atr_m1_pips",
            "atr_m5_pips", "move_5s_atr_ratio", "move_30s_atr_ratio", "spread_atr_ratio",
            "spread_pips", "dist_ema20_atr", "tick_rate_zscore_30s", "regime_state", "hold_duration_sec",
            "mins_to_high_impact_event", "mins_since_high_impact_event"
    );

    private final AlphaRsiStore store;
    private final AlpharsixServerProperties properties;
    private final AlpharsixPortalContext portalContext;
    private final RestClient restClient;
    private final AlphaRsiPolicyGuard policyGuard;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();

    @Autowired
    public AlphaRsiAttributionService(
            AlphaRsiStore store,
            AlpharsixServerProperties properties,
            AlpharsixPortalContext portalContext,
            @Qualifier("alphaRsiLoopbackClient") RestClient restClient,
            AlphaRsiPolicyGuard policyGuard) {
        this.store = store;
        this.properties = properties;
        this.portalContext = portalContext;
        this.restClient = restClient;
        this.policyGuard = policyGuard;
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

        List<AlphaRsiDtos.SnapshotRecord> enriched = enrichWithEconomicCalendar(parsed);
        int[] counts = store.insertSnapshots(enriched, System.currentTimeMillis());
        return new AlphaRsiDtos.ImportSnapshotsResult(enriched.size(), counts[0], counts[1], warnings);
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
            boolean isFiltered = (i % 15 == 0);
            long openMs = isLive ? (baseMs + (i + 1) * 3_600_000L + 1_500L) : (baseMs + i * 3_600_000L);
            String direction = isLive ? (((i + 1) % 2 == 0) ? "BUY" : "SELL") : ((i % 2 == 0) ? "BUY" : "SELL");
            Integer minsToEvent = switch (i % 6) {
                case 0 -> 15;
                case 3 -> 75;
                default -> 240;
            };
            Integer minsSinceEvent = switch (i % 6) {
                case 1 -> 18;
                case 2 -> 65;
                default -> 300;
            };
            Double shadowR = isFiltered ? round4(session.equals("ROLLOVER") || spreadAtr > 0.25 ? -0.58 : 0.22) : null;
            Double shadowMfe = isFiltered ? round4(shadowR > 0 ? 1.15 : 0.35) : null;
            Double shadowMae = isFiltered ? round4(shadowR < 0 ? 1.25 : 0.45) : null;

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
                    direction,
                    isFiltered ? "FILTERED_BY_SLOT" : "EXECUTED",
                    openMs,
                    openMs + 420_000L,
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
                    minsToEvent,
                    minsSinceEvent,
                    shadowR,
                    shadowMfe,
                    shadowMae,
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

    public AlphaRsiDtos.ImportSnapshotsResult importFromMt5Archive(AlphaRsiDtos.ImportFromMt5ArchiveRequest req) {
        if (req == null || req.archiveId() == null || req.archiveId().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "archiveId 不能为空");
        }
        String role = normalizeDatasetRole(
                (req.datasetRole() == null || req.datasetRole().isBlank()) ? "TRAIN" : req.datasetRole()
        );
        if (portalContext == null || portalContext.getMt5BacktestService() == null) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "MT5 回测存档服务不可用");
        }
        String archiveId = req.archiveId().trim();
        Mt5BacktestService bt = portalContext.getMt5BacktestService();
        Mt5BacktestService.ArchiveSummary summary;
        List<Mt5BacktestReportParser.TradeRecord> trades;
        try {
            summary = bt.getArchiveSummary(archiveId);
            trades = bt.readAllArchiveTrades(archiveId);
        } catch (IllegalArgumentException ex) {
            throw new BizException(ErrorCode.NOT_FOUND, ex.getMessage());
        }
        if (trades == null || trades.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "该 MT5 回测存档不包含逐笔平仓明细: " + archiveId);
        }

        // Estimate 1R risk unit from median losing trade magnitude (never fabricates ATR/slippage/MFE/MAE)
        List<Double> lossMagnitudes = trades.stream()
                .map(Mt5BacktestReportParser.TradeRecord::netProfit)
                .filter(p -> Double.isFinite(p) && p < -1e-9)
                .map(Math::abs)
                .sorted()
                .toList();
        Double unitRiskUsd = lossMagnitudes.isEmpty()
                ? null
                : lossMagnitudes.get(lossMagnitudes.size() / 2);

        String fallbackSym = (summary.symbol != null && !summary.symbol.isBlank())
                ? summary.symbol.trim().toUpperCase(Locale.ROOT)
                : "XAUUSD";
        long magic = req.magicNumber() != null ? req.magicNumber() : 0L;
        List<AlphaRsiDtos.SnapshotRecord> rows = new ArrayList<>(trades.size());
        for (int i = 0; i < trades.size(); i++) {
            Mt5BacktestReportParser.TradeRecord tr = trades.get(i);
            long openMs = tr.openTimeUtcMs() > 0 ? tr.openTimeUtcMs() : tr.closeTimeUtcMs();
            if (openMs <= 0) {
                continue;
            }
            Long closeMs = tr.closeTimeUtcMs() > 0 ? tr.closeTimeUtcMs() : null;
            Long holdSec = (closeMs != null && closeMs >= openMs) ? ((closeMs - openMs) / 1000L) : null;
            var zdt = Instant.ofEpochMilli(openMs).atZone(ZoneOffset.UTC);
            int hourUtc = zdt.getHour();
            int weekdayUtc = zdt.getDayOfWeek().getValue();
            String sym = (tr.symbol() != null && !tr.symbol().isBlank())
                    ? tr.symbol().trim().toUpperCase(Locale.ROOT) : fallbackSym;
            String dir = "SELL".equalsIgnoreCase(tr.side()) ? "SELL" : "BUY";
            Double rMult = (unitRiskUsd != null && unitRiskUsd > 1e-9)
                    ? round4(tr.netProfit() / unitRiskUsd) : null;
            String uid = tr.ticket() > 0 ? ("mt5_" + archiveId + "_" + tr.ticket()) : ("mt5_" + archiveId + "_" + i);

            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("derived_from_mt5_archive", true);
            extra.put("archive_id", archiveId);
            if (summary.eaName != null && !summary.eaName.isBlank()) {
                extra.put("ea_name", summary.eaName);
            }
            if (tr.volume() > 0) {
                extra.put("volume", tr.volume());
            }

            rows.add(new AlphaRsiDtos.SnapshotRecord(
                    "v1",
                    "BACKTEST",
                    role,
                    archiveId,
                    req.profileId(),
                    uid,
                    tr.ticket(),
                    magic,
                    sym,
                    dir,
                    "EXECUTED",
                    openMs,
                    closeMs,
                    resolveSessionBucket(hourUtc),
                    hourUtc,
                    weekdayUtc,
                    null, null, null, null, null, null, null, null, null,
                    "UNKNOWN",
                    null,
                    round2(tr.netProfit()),
                    rMult,
                    null, null,
                    holdSec,
                    null, null,
                    null, null, null,
                    extra
            ));
        }

        List<AlphaRsiDtos.SnapshotRecord> enriched = enrichWithEconomicCalendar(rows);
        int[] counts = store.insertSnapshots(enriched, System.currentTimeMillis());
        List<String> warnings = List.of(
                "已从 MT5 回测存档（" + archiveId + "）零改码导入基础成交归因（时段/星期/持仓时长/财经日历距离/净盈亏）；"
                        + "微结构因子（ATR 分位、5s 波动、点差、MFE/MAE）需嵌入 FeatureSnapshotLogger.mqh 后获取。"
        );
        return new AlphaRsiDtos.ImportSnapshotsResult(enriched.size(), counts[0], counts[1], warnings);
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

    public AlphaRsiDtos.ExitDiagnosticsResponse computeExitDiagnostics(AlphaRsiDtos.ExitDiagnosticsRequest req) {
        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(
                req.symbol(), req.runMode(), req.magicNumber(), "ALL", req.fromUtcMs(), req.toUtcMs());
        try {
            String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
            Map<String, Object> pyPayload = Map.of(
                    "snapshots", snaps.stream().map(this::toPythonSnapshotMap).toList()
            );
            var spec = restClient.post()
                    .uri(baseUrl + "/internal/rsi/attribution/exit-diagnostics")
                    .contentType(MediaType.APPLICATION_JSON);
            if (properties.getRsiInternalToken() != null && !properties.getRsiInternalToken().isBlank()) {
                spec = spec.header("X-Internal-Service-Token", properties.getRsiInternalToken().trim());
            }
            String respBody = spec.body(mapper.writeValueAsString(pyPayload)).retrieve().body(String.class);
            if (respBody != null && !respBody.isBlank()) {
                return parsePythonExitDiagnostics(mapper.readValue(respBody, new TypeReference<>() {}));
            }
        } catch (Exception ex) {
            log.debug("Python AI Harness unavailable for exit-diagnostics, using local Java computation: {}", ex.getMessage());
        }
        return computeExitDiagnosticsLocally(snaps);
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
        try {
            String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
            Map<String, Object> pyPayload = new LinkedHashMap<>();
            pyPayload.put("live_snapshots", liveSnaps.stream().map(this::toPythonSnapshotMap).toList());
            pyPayload.put("backtest_snapshots", btSnaps.stream().map(this::toPythonSnapshotMap).toList());
            pyPayload.put("tolerance_sec", tolSec);
            var spec = restClient.post()
                    .uri(baseUrl + "/internal/rsi/attribution/reconcile")
                    .contentType(MediaType.APPLICATION_JSON);
            if (properties.getRsiInternalToken() != null && !properties.getRsiInternalToken().isBlank()) {
                spec = spec.header("X-Internal-Service-Token", properties.getRsiInternalToken().trim());
            }
            String respBody = spec.body(mapper.writeValueAsString(pyPayload)).retrieve().body(String.class);
            if (respBody != null && !respBody.isBlank()) {
                return parsePythonReconcile(mapper.readValue(respBody, new TypeReference<>() {}));
            }
        } catch (Exception ex) {
            log.debug("Python AI Harness unavailable for reconcile, using local Java computation: {}", ex.getMessage());
        }
        return computeReconcileLocally(liveSnaps, btSnaps, tolSec);
    }

    public AlphaRsiDtos.DiagnosisRecord runAiDiagnosis(AlphaRsiDtos.AiDiagnoseRequest req, String actor) {
        if (req == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "AI 诊断请求参数不能为空");
        }
        String symbol = (req.symbol() == null || req.symbol().isBlank()) ? "XAUUSD" : req.symbol().trim().toUpperCase();
        String xFactor = (req.xFactor() == null || req.xFactor().isBlank()) ? "session_bucket" : req.xFactor().trim();
        String yFactor = (req.yFactor() == null || req.yFactor().isBlank()) ? "atr_pct_rank_60m" : req.yFactor().trim();
        if (!ALLOWED_FACTORS.contains(xFactor) || !ALLOWED_FACTORS.contains(yFactor)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "仅允许使用无量纲白名单因子进行归因诊断: " + xFactor + ", " + yFactor);
        }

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


    private AlphaRsiDtos.AttributionSummary computeSummaryLocally(List<AlphaRsiDtos.SnapshotRecord> snaps) {
        List<AlphaRsiDtos.SnapshotRecord> exec = snaps.stream()
                .filter(s -> "EXECUTED".equalsIgnoreCase(s.signalAction()))
                .toList();
        int n = exec.size();
        int filtered = snaps.size() - n;
        double grossWin = 0, grossLoss = 0, sumNet = 0, sumR = 0;
        int winCount = 0, lossCount = 0, rCount = 0;
        double eq = 0, peak = 0, maxDd = 0;
        double slipSum = 0; int slipCnt = 0;
        double liveSlipSum = 0; int liveSlipCnt = 0;
        double btSlipSum = 0; int btSlipCnt = 0;

        for (AlphaRsiDtos.SnapshotRecord s : exec) {
            double p = s.netProfitUsd() != null ? s.netProfitUsd() : 0.0;
            sumNet += p;
            if (s.rMultiple() != null && Double.isFinite(s.rMultiple())) {
                sumR += s.rMultiple();
                rCount++;
            }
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

        Map<String, Map<String, Object>> breakdown = new LinkedHashMap<>();
        for (String mode : List.of("LIVE", "DEMO", "BACKTEST")) {
            List<AlphaRsiDtos.SnapshotRecord> modeExec = exec.stream()
                    .filter(s -> mode.equalsIgnoreCase(s.runMode())).toList();
            if (modeExec.isEmpty()) continue;
            double mNet = 0.0, mSumR = 0.0, mWin = 0.0, mLoss = 0.0;
            int mWins = 0, mRCnt = 0;
            for (var ms : modeExec) {
                double mp = ms.netProfitUsd() != null ? ms.netProfitUsd() : 0.0;
                mNet += mp;
                if (mp > 0) { mWin += mp; mWins++; }
                else if (mp < 0) { mLoss += Math.abs(mp); }
                if (ms.rMultiple() != null && Double.isFinite(ms.rMultiple())) {
                    mSumR += ms.rMultiple();
                    mRCnt++;
                }
            }
            Map<String, Object> mStats = new LinkedHashMap<>();
            mStats.put("executedCount", modeExec.size());
            mStats.put("netProfitUsd", round2(mNet));
            mStats.put("winRate", round4((double) mWins / modeExec.size()));
            mStats.put("profitFactor", mLoss > 1e-9 ? round4(mWin / mLoss) : (mWin > 0 ? 9.99 : 0.0));
            mStats.put("expectancyR", mRCnt > 0 ? round4(mSumR / mRCnt) : 0.0);
            breakdown.put(mode, mStats);
        }

        return new AlphaRsiDtos.AttributionSummary(
                snaps.size(), n, filtered, winRate, pf, round2(sumNet),
                n > 0 ? round2(sumNet / n) : 0.0,
                rCount > 0 ? round4(sumR / rCount) : 0.0,
                round2(maxDd), avgWin, avgLoss, payoff, avgSlip, drift, "java", breakdown
        );
    }

    private AlphaRsiDtos.HeatmapResponse computeHeatmapLocally(
            List<AlphaRsiDtos.SnapshotRecord> snaps, String xFactor, String yFactor, int bins, String metric) {
        List<AlphaRsiDtos.SnapshotRecord> exec = snaps.stream()
                .filter(s -> "EXECUTED".equalsIgnoreCase(s.signalAction()))
                .toList();
        boolean useShadow = false;
        List<AlphaRsiDtos.SnapshotRecord> target = exec;
        if (exec.isEmpty() && !snaps.isEmpty()
                && snaps.stream().allMatch(s -> "FILTERED_BY_SLOT".equalsIgnoreCase(s.signalAction()))) {
            target = snaps;
            useShadow = true;
        }
        BucketAssignment xa = assignBuckets(target, xFactor, bins);
        BucketAssignment ya = assignBuckets(target, yFactor, bins);

        Map<String, List<AlphaRsiDtos.SnapshotRecord>> grid = new HashMap<>();
        Map<Integer, List<AlphaRsiDtos.SnapshotRecord>> xGroups = new HashMap<>();
        for (int i = 0; i < target.size(); i++) {
            int xi = xa.indices().get(i);
            int yi = ya.indices().get(i);
            grid.computeIfAbsent(xi + ":" + yi, k -> new ArrayList<>()).add(target.get(i));
            xGroups.computeIfAbsent(xi, k -> new ArrayList<>()).add(target.get(i));
        }

        List<AlphaRsiDtos.HeatmapCell> cells = new ArrayList<>();
        for (int xi = 0; xi < xa.labels().size(); xi++) {
            for (int yi = 0; yi < ya.labels().size(); yi++) {
                List<AlphaRsiDtos.SnapshotRecord> b = grid.getOrDefault(xi + ":" + yi, List.of());
                GroupStat st = calcGroupStat(b, useShadow);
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
            GroupStat st = calcGroupStat(b, useShadow);
            xSeries.add(new AlphaRsiDtos.BucketStats(
                    xa.labels().get(xi), b.size(), b.size() < LOW_SAMPLE_THRESHOLD,
                    st.expR, st.expUsd, st.pf, st.winRate, st.avgSlip
            ));
        }

        return new AlphaRsiDtos.HeatmapResponse(
                xFactor, yFactor, metric, LOW_SAMPLE_THRESHOLD,
                xa.labels(), ya.labels(), cells, xSeries, "java",
                useShadow ? "SHADOW" : "EXECUTED"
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
        boolean hasMissing = false;
        for (Double v : vals) {
            if (v != null && Double.isFinite(v)) {
                lo = Math.min(lo, v);
                hi = Math.max(hi, v);
            } else {
                hasMissing = true;
            }
        }
        if (!Double.isFinite(lo)) {
            return new BucketAssignment(List.of("N/A"), snaps.stream().map(s -> 0).toList());
        }
        if (Math.abs(hi - lo) < 1e-9) {
            List<String> singleLabels = new ArrayList<>();
            singleLabels.add(String.format(Locale.US, "%.2f", lo));
            if (hasMissing) singleLabels.add("N/A");
            List<Integer> singleIdxs = new ArrayList<>(vals.size());
            for (Double v : vals) {
                singleIdxs.add((v == null || !Double.isFinite(v)) ? (singleLabels.size() - 1) : 0);
            }
            return new BucketAssignment(singleLabels, singleIdxs);
        }
        double step = (hi - lo) / bins;
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < bins; i++) {
            labels.add(String.format(Locale.US, "[%.2f, %.2f]", lo + i * step, lo + (i + 1) * step));
        }
        int missingIdx = -1;
        if (hasMissing) {
            missingIdx = labels.size();
            labels.add("N/A");
        }
        List<Integer> idxs = new ArrayList<>(vals.size());
        for (Double v : vals) {
            if (v == null || !Double.isFinite(v)) idxs.add(missingIdx);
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
            case "mins_to_high_impact_event" -> s.minsToHighImpactEvent() != null ? s.minsToHighImpactEvent().doubleValue() : null;
            case "mins_since_high_impact_event" -> s.minsSinceHighImpactEvent() != null ? s.minsSinceHighImpactEvent().doubleValue() : null;
            default -> null;
        };
    }

    private GroupStat calcGroupStat(List<AlphaRsiDtos.SnapshotRecord> items, boolean useShadow) {
        int n = items.size();
        if (n == 0) return new GroupStat(0, 0, 0, 0, 0, 0, 0, null);
        double grossWin = 0, grossLoss = 0, sumP = 0, sumR = 0, slipSum = 0;
        int wins = 0, slipCnt = 0, pCnt = 0;
        List<Double> rs = new ArrayList<>(n);
        for (AlphaRsiDtos.SnapshotRecord s : items) {
            Double rawR = useShadow ? s.shadowRMultiple() : s.rMultiple();
            if (rawR != null && Double.isFinite(rawR)) {
                sumR += rawR;
                rs.add(rawR);
            }
            Double rawP = useShadow ? (rawR != null && Double.isFinite(rawR) ? rawR * 100.0 : null) : s.netProfitUsd();
            if (rawP != null && Double.isFinite(rawP)) {
                sumP += rawP;
                pCnt++;
                if (rawP > 0) { grossWin += rawP; wins++; }
                else if (rawP < 0) { grossLoss += Math.abs(rawP); }
            } else if (!useShadow) {
                pCnt++;
            }
            if (s.expectedSlippagePips() != null) { slipSum += s.expectedSlippagePips(); slipCnt++; }
        }
        int rCnt = rs.size();
        double expR = rCnt > 0 ? round4(sumR / rCnt) : 0.0;
        double expUsd = pCnt > 0 ? round2(sumP / pCnt) : 0.0;
        double pf = grossLoss > 1e-9 ? round4(grossWin / grossLoss) : (grossWin > 0 ? 9.99 : 0.0);
        double wr = pCnt > 0 ? round4((double) wins / pCnt) : 0.0;
        double medianR = 0.0;
        double ciLow = expR, ciHigh = expR;
        if (rCnt > 0) {
            rs.sort(Double::compareTo);
            medianR = round4(rCnt % 2 == 1 ? rs.get(rCnt / 2) : (rs.get(rCnt / 2 - 1) + rs.get(rCnt / 2)) * 0.5);
            if (rCnt > 1) {
                double mean = sumR / rCnt;
                double var = 0;
                for (double r : rs) var += (r - mean) * (r - mean);
                double se = Math.sqrt(var / (rCnt - 1)) / Math.sqrt(rCnt);
                ciLow = round4(mean - 1.96 * se);
                ciHigh = round4(mean + 1.96 * se);
            }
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
                nullableInteger(m, "mins_to_high_impact_event"),
                nullableInteger(m, "mins_since_high_impact_event"),
                nullableDouble(m, "shadow_r_multiple"),
                nullableDouble(m, "shadow_mfe_atr"),
                nullableDouble(m, "shadow_mae_atr"),
                parseExtraFeatures(m.get("extra_features_json"))
        );
    }


    private List<AlphaRsiDtos.SnapshotRecord> enrichWithEconomicCalendar(List<AlphaRsiDtos.SnapshotRecord> records) {
        if (records.isEmpty() || portalContext == null) return records;
        List<com.quant.alpharsix.backtest.loader.EconomicCalendarService.CalendarItem> highEvents;
        try {
            var calSvc = portalContext.createCalendarService();
            if (calSvc == null) return records;
            var all = calSvc.listEvents(portalContext.loadRegistrySafe(), false);
            if (all == null || all.isEmpty()) return records;
            highEvents = all.stream()
                    .filter(e -> "HIGH".equalsIgnoreCase(e.importance()))
                    .sorted(Comparator.comparingLong(com.quant.alpharsix.backtest.loader.EconomicCalendarService.CalendarItem::eventUtcMs))
                    .toList();
            if (highEvents.isEmpty()) return records;
        } catch (Exception ex) {
            log.debug("Economic calendar enrichment skipped: {}", ex.getMessage());
            return records;
        }

        long calMinMs = highEvents.get(0).eventUtcMs();
        long calMaxMs = highEvents.get(highEvents.size() - 1).eventUtcMs();
        long coverageMarginMs = 7L * 86_400_000L;

        List<AlphaRsiDtos.SnapshotRecord> enriched = new ArrayList<>(records.size());
        for (AlphaRsiDtos.SnapshotRecord s : records) {
            if (s.minsToHighImpactEvent() != null || s.minsSinceHighImpactEvent() != null) {
                enriched.add(s);
                continue;
            }
            Integer minsTo = null;
            Integer minsSince = null;
            if (s.openTimeUtcMs() >= calMinMs - coverageMarginMs && s.openTimeUtcMs() <= calMaxMs + coverageMarginMs) {
                for (var ev : highEvents) {
                    if (!ev.affectedSymbols().isEmpty() && !ev.affectedSymbols().contains(s.symbol())) {
                        continue;
                    }
                    long diffMs = ev.eventUtcMs() - s.openTimeUtcMs();
                    if (diffMs >= 0L) {
                        long diffMin = diffMs / 60_000L;
                        if (minsTo == null || diffMin < minsTo) {
                            minsTo = (int) Math.min(Integer.MAX_VALUE, diffMin);
                        }
                    } else {
                        long sinceMin = (-diffMs + 59_999L) / 60_000L;
                        if (minsSince == null || sinceMin < minsSince) {
                            minsSince = (int) Math.min(Integer.MAX_VALUE, sinceMin);
                        }
                    }
                }
            }
            enriched.add(new AlphaRsiDtos.SnapshotRecord(
                    s.schemaVersion(), s.runMode(), s.datasetRole(), s.sourceRefId(), s.profileId(), s.signalUid(),
                    s.dealTicket(), s.magicNumber(), s.symbol(), s.direction(), s.signalAction(),
                    s.openTimeUtcMs(), s.closeTimeUtcMs(), s.sessionBucket(), s.hourUtc(), s.weekdayUtc(),
                    s.atrM1Pips(), s.atrM5Pips(), s.atrPctRank60m(), s.move5sAtrRatio(), s.move30sAtrRatio(),
                    s.spreadAtrRatio(), s.spreadPips(), s.distEma20Atr(), s.tickRateZscore30s(), s.regimeState(),
                    s.expectedSlippagePips(), s.netProfitUsd(), s.rMultiple(), s.mfeAtr(), s.maeAtr(),
                    s.holdDurationSec(), minsTo, minsSince,
                    s.shadowRMultiple(), s.shadowMfeAtr(), s.shadowMaeAtr(), s.extraFeatures()
            ));
        }
        return enriched;
    }

    private AlphaRsiDtos.ExitDiagnosticsResponse computeExitDiagnosticsLocally(List<AlphaRsiDtos.SnapshotRecord> snaps) {
        List<AlphaRsiDtos.SnapshotRecord> executed = snaps.stream()
                .filter(s -> "EXECUTED".equals(s.signalAction())).toList();
        List<AlphaRsiDtos.SnapshotRecord> filtered = snaps.stream()
                .filter(s -> "FILTERED_BY_SLOT".equals(s.signalAction())).toList();

        List<Double> allMfe = new ArrayList<>(), allMae = new ArrayList<>();
        List<Double> winMfe = new ArrayList<>(), winMae = new ArrayList<>();
        List<Double> lossMfe = new ArrayList<>(), lossMae = new ArrayList<>();
        List<Double> captureRatios = new ArrayList<>();
        String captureUnit = "UNAVAILABLE";

        for (var s : executed) {
            double pnl = s.netProfitUsd() != null ? s.netProfitUsd() : 0.0;
            if (s.mfeAtr() != null) {
                allMfe.add(s.mfeAtr());
                if (pnl > 0) winMfe.add(s.mfeAtr());
                else if (pnl < 0) lossMfe.add(s.mfeAtr());
            }
            if (s.maeAtr() != null) {
                allMae.add(s.maeAtr());
                if (pnl > 0) winMae.add(s.maeAtr());
                else if (pnl < 0) lossMae.add(s.maeAtr());
            }
            if (s.rMultiple() != null && Double.isFinite(s.rMultiple())) {
                Map<String, Object> extra = s.extraFeatures() != null ? s.extraFeatures() : Map.of();
                Double slAtr = toFiniteDouble(extra.get("sl_atr"));
                Double mfeR = toFiniteDouble(extra.get("mfe_r"));
                if (slAtr != null && slAtr > 1e-6 && s.mfeAtr() != null && s.mfeAtr() > 1e-6) {
                    double realizedAtr = s.rMultiple() * slAtr;
                    captureRatios.add(Math.max(-1.0, Math.min(1.0, realizedAtr / s.mfeAtr())));
                    captureUnit = "ATR_NORMALIZED";
                } else if (mfeR != null && mfeR > 1e-6) {
                    captureRatios.add(Math.max(-1.0, Math.min(1.0, s.rMultiple() / mfeR)));
                    if ("UNAVAILABLE".equals(captureUnit)) {
                        captureUnit = "R_NORMALIZED";
                    }
                }
            }
        }
        Double avgCapture = captureRatios.isEmpty() ? null
                : round4(captureRatios.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
        AlphaRsiDtos.MfeMaeStats mfeMae = new AlphaRsiDtos.MfeMaeStats(
                summarizePercentiles(allMfe), summarizePercentiles(allMae),
                summarizePercentiles(winMfe), summarizePercentiles(winMae),
                summarizePercentiles(lossMfe), summarizePercentiles(lossMae),
                avgCapture, captureRatios.isEmpty() ? "UNAVAILABLE" : captureUnit
        );

        List<Double> shadowRs = filtered.stream().map(AlphaRsiDtos.SnapshotRecord::shadowRMultiple).filter(v -> v != null).toList();
        List<Double> shadowMfes = filtered.stream().map(AlphaRsiDtos.SnapshotRecord::shadowMfeAtr).filter(v -> v != null).toList();
        List<Double> shadowMaes = filtered.stream().map(AlphaRsiDtos.SnapshotRecord::shadowMaeAtr).filter(v -> v != null).toList();
        int avoidedLosses = (int) shadowRs.stream().filter(r -> r < 0).count();
        int missedWins = (int) shadowRs.stream().filter(r -> r > 0).count();
        double netValueAddR = shadowRs.isEmpty() ? 0.0 : round4(-shadowRs.stream().mapToDouble(Double::doubleValue).sum());
        AlphaRsiDtos.FilterValueAddStats fva = new AlphaRsiDtos.FilterValueAddStats(
                filtered.size(), shadowRs.size(), avoidedLosses, missedWins,
                shadowRs.isEmpty() ? null : round4(shadowRs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                netValueAddR,
                shadowMfes.isEmpty() ? null : round4(shadowMfes.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                shadowMaes.isEmpty() ? null : round4(shadowMaes.stream().mapToDouble(Double::doubleValue).average().orElse(0.0))
        );

        String[][] windowDefs = {
                {"PRE_EVENT_30M", "事件前 [-30m, 0m]"},
                {"POST_EVENT_30M", "事件后 [0m, +30m]"},
                {"COOLDOWN_30_120M", "冷却窗 (+30m, +120m]"},
                {"APPROACH_30_120M", "临近窗 [-120m, -30m)"},
                {"OUTSIDE_120M", "常规时段 (>120m)"},
                {"UNKNOWN", "未关联日历"}
        };
        Map<String, List<AlphaRsiDtos.SnapshotRecord>> byWindow = new LinkedHashMap<>();
        for (String[] def : windowDefs) byWindow.put(def[0], new ArrayList<>());
        for (var s : executed) {
            byWindow.get(classifyEventWindow(s)).add(s);
        }
        List<AlphaRsiDtos.EventWindowStats> windows = new ArrayList<>();
        for (String[] def : windowDefs) {
            List<AlphaRsiDtos.SnapshotRecord> items = byWindow.get(def[0]);
            if (items.isEmpty() && "UNKNOWN".equals(def[0])) continue;
            double grossWin = 0.0, grossLoss = 0.0, sumR = 0.0;
            int wins = 0;
            for (var s : items) {
                double p = s.netProfitUsd() != null ? s.netProfitUsd() : 0.0;
                if (p > 0) { wins++; grossWin += p; }
                else if (p < 0) { grossLoss += Math.abs(p); }
                sumR += s.rMultiple() != null ? s.rMultiple() : 0.0;
            }
            int n = items.size();
            double pf = grossLoss > 1e-9 ? round4(grossWin / grossLoss) : (grossWin > 0 ? 9.99 : 0.0);
            double wr = n > 0 ? round4((double) wins / n) : 0.0;
            double expR = n > 0 ? round4(sumR / n) : 0.0;
            windows.add(new AlphaRsiDtos.EventWindowStats(def[0], def[1], n, n < LOW_SAMPLE_THRESHOLD, expR, pf, wr));
        }

        List<AlphaRsiDtos.MfeMaePoint> scatter = executed.stream()
                .filter(s -> s.mfeAtr() != null && s.maeAtr() != null)
                .limit(300)
                .map(s -> new AlphaRsiDtos.MfeMaePoint(
                        s.signalUid(),
                        round4(s.maeAtr()),
                        round4(s.mfeAtr()),
                        round4(s.rMultiple() != null ? s.rMultiple() : 0.0),
                        round2(s.netProfitUsd() != null ? s.netProfitUsd() : 0.0),
                        (s.netProfitUsd() != null ? s.netProfitUsd() : 0.0) > 0.0
                )).toList();

        return new AlphaRsiDtos.ExitDiagnosticsResponse(
                snaps.size(), executed.size(), filtered.size(), mfeMae, fva, windows, scatter, "java-local"
        );
    }

    public AlphaRsiDtos.BackfillShadowResult backfillShadowOutcomes(AlphaRsiDtos.BackfillShadowRequest req) {
        if (req == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "BackfillShadowRequest is required");
        }
        String symbol = (req.symbol() == null || req.symbol().isBlank()) ? "XAUUSD" : req.symbol().trim().toUpperCase(Locale.ROOT);
        double tpAtr = (req.tpAtrMultiple() != null && req.tpAtrMultiple() > 0) ? req.tpAtrMultiple() : 1.5;
        double slAtr = (req.slAtrMultiple() != null && req.slAtrMultiple() > 0) ? req.slAtrMultiple() : 1.0;
        long horizonMs = ((req.horizonSec() != null && req.horizonSec() > 0) ? req.horizonSec() : 1800) * 1000L;
        double pipSize = (req.pipSize() != null && req.pipSize() > 0)
                ? req.pipSize()
                : policyGuard.resolveSymbolPipSize(symbol);

        List<AlphaRsiDtos.SnapshotRecord> candidates = store.querySnapshots(symbol, "ALL", null, "FILTERED_BY_SLOT", null, null)
                .stream()
                .filter(s -> s.shadowRMultiple() == null)
                .toList();
        if (candidates.isEmpty()) {
            return new AlphaRsiDtos.BackfillShadowResult(0, 0, 0, List.of());
        }
        if (req.bars() == null || req.bars().isEmpty()) {
            return new AlphaRsiDtos.BackfillShadowResult(
                    candidates.size(), 0, candidates.size(),
                    List.of("未提供历史 M1 K 线序列（bars），无法执行确定性反事实屏障回填。")
            );
        }
        List<AlphaRsiDtos.ShadowBar> sortedBars = req.bars().stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.ShadowBar::timeUtcMs))
                .toList();

        int updated = 0;
        int skipped = 0;
        List<String> warnings = new ArrayList<>();
        for (AlphaRsiDtos.SnapshotRecord s : candidates) {
            double atrPrice = (s.atrM1Pips() != null && s.atrM1Pips() > 0) ? s.atrM1Pips() * pipSize : 0.0;
            if (atrPrice <= 1e-9) {
                skipped++;
                continue;
            }
            long startMs = s.openTimeUtcMs();
            long endMs = startMs + horizonMs;
            int lo = 0, hi = sortedBars.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (sortedBars.get(mid).timeUtcMs() < startMs) lo = mid + 1;
                else hi = mid;
            }
            List<AlphaRsiDtos.ShadowBar> window = new ArrayList<>();
            for (int bi = lo; bi < sortedBars.size(); bi++) {
                var bar = sortedBars.get(bi);
                if (bar.timeUtcMs() > endMs) break;
                window.add(bar);
            }
            if (window.isEmpty()) {
                skipped++;
                continue;
            }
            double entry = window.get(0).open();
            boolean isBuy = "BUY".equalsIgnoreCase(s.direction());
            double maxFav = 0.0;
            double maxAdv = 0.0;
            Double settledR = null;

            for (var b : window) {
                double fav = isBuy ? (b.high() - entry) : (entry - b.low());
                double adv = isBuy ? (entry - b.low()) : (b.high() - entry);
                if (fav > maxFav) maxFav = fav;
                if (adv > maxAdv) maxAdv = adv;
                boolean hitSl = adv >= slAtr * atrPrice;
                boolean hitTp = fav >= tpAtr * atrPrice;
                if (hitSl) {
                    settledR = -1.0;
                    break;
                } else if (hitTp) {
                    settledR = round4(tpAtr / slAtr);
                    break;
                }
            }
            if (settledR == null) {
                double closePrice = window.get(window.size() - 1).close();
                double delta = isBuy ? (closePrice - entry) : (entry - closePrice);
                settledR = round4(delta / (slAtr * atrPrice));
            }
            double shadowMfeAtr = round4(maxFav / atrPrice);
            double shadowMaeAtr = round4(maxAdv / atrPrice);
            if (store.updateShadowOutcome(s.runMode(), s.sourceRefId(), s.signalUid(), settledR, shadowMfeAtr, shadowMaeAtr)) {
                updated++;
            }
        }
        return new AlphaRsiDtos.BackfillShadowResult(candidates.size(), updated, skipped, warnings);
    }

    private AlphaRsiDtos.ReconcileResponse computeReconcileLocally(
            List<AlphaRsiDtos.SnapshotRecord> liveSnaps,
            List<AlphaRsiDtos.SnapshotRecord> btSnaps,
            int tolSec) {
        long tolMs = tolSec * 1000L;
        List<AlphaRsiDtos.SnapshotRecord> liveSorted = liveSnaps.stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.SnapshotRecord::openTimeUtcMs)).toList();
        List<AlphaRsiDtos.SnapshotRecord> btSorted = btSnaps.stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.SnapshotRecord::openTimeUtcMs)).toList();

        boolean[] usedBt = new boolean[btSorted.size()];
        List<AlphaRsiDtos.ReconcilePair> pairs = new ArrayList<>();
        List<String> unmatchedLive = new ArrayList<>();
        int btLeft = 0;

        for (var lv : liveSorted) {
            long lvTs = lv.openTimeUtcMs();
            while (btLeft < btSorted.size() && btSorted.get(btLeft).openTimeUtcMs() < lvTs - tolMs) {
                btLeft++;
            }
            int bestIdx = -1;
            long bestDiff = tolMs + 1;
            for (int i = btLeft; i < btSorted.size() && btSorted.get(i).openTimeUtcMs() <= lvTs + tolMs; i++) {
                if (usedBt[i]) continue;
                var bt = btSorted.get(i);
                if (!lv.symbol().equalsIgnoreCase(bt.symbol()) || !lv.direction().equalsIgnoreCase(bt.direction())) continue;
                long diff = Math.abs(lvTs - bt.openTimeUtcMs());
                if (diff < bestDiff) {
                    bestDiff = diff;
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0) {
                usedBt[bestIdx] = true;
                var bt = btSorted.get(bestIdx);
                Double slipDelta = (lv.expectedSlippagePips() != null && bt.expectedSlippagePips() != null)
                        ? round4(lv.expectedSlippagePips() - bt.expectedSlippagePips()) : null;
                Double pnlDelta = (lv.netProfitUsd() != null && bt.netProfitUsd() != null)
                        ? round2(lv.netProfitUsd() - bt.netProfitUsd()) : null;
                Double rDelta = (lv.rMultiple() != null && bt.rMultiple() != null)
                        ? round4(lv.rMultiple() - bt.rMultiple()) : null;
                pairs.add(new AlphaRsiDtos.ReconcilePair(
                        lv.symbol(), lv.direction(), lv.signalUid(), bt.signalUid(),
                        lv.openTimeUtcMs(), bt.openTimeUtcMs(), lv.openTimeUtcMs() - bt.openTimeUtcMs(),
                        slipDelta, pnlDelta, rDelta
                ));
            } else {
                unmatchedLive.add(lv.signalUid());
            }
        }
        List<String> unmatchedBt = new ArrayList<>();
        for (int i = 0; i < btSorted.size(); i++) {
            if (!usedBt[i]) unmatchedBt.add(btSorted.get(i).signalUid());
        }
        int denom = Math.max(liveSorted.size(), btSorted.size());
        double alignRate = denom > 0 ? round4((double) pairs.size() / denom) : 0.0;
        List<Double> slips = pairs.stream().map(AlphaRsiDtos.ReconcilePair::slippageDeltaPips)
                .filter(v -> v != null).sorted().toList();
        List<Double> pnls = pairs.stream().map(AlphaRsiDtos.ReconcilePair::pnlDeltaUsd)
                .filter(v -> v != null).toList();
        List<Double> rs = pairs.stream().map(AlphaRsiDtos.ReconcilePair::rDelta)
                .filter(v -> v != null).toList();

        return new AlphaRsiDtos.ReconcileResponse(
                tolSec, liveSorted.size(), btSorted.size(), pairs.size(),
                unmatchedLive.size(), unmatchedBt.size(), alignRate,
                slips.isEmpty() ? null : round4(slips.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                slips.isEmpty() ? null : quantile(slips, 0.50),
                slips.isEmpty() ? null : quantile(slips, 0.95),
                pnls.isEmpty() ? null : round2(pnls.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                rs.isEmpty() ? null : round4(rs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                pairs.size() > 100 ? pairs.subList(0, 100) : pairs,
                unmatchedLive.size() > 50 ? unmatchedLive.subList(0, 50) : unmatchedLive,
                unmatchedBt.size() > 50 ? unmatchedBt.subList(0, 50) : unmatchedBt,
                "java-local"
        );
    }

    private static String classifyEventWindow(AlphaRsiDtos.SnapshotRecord s) {
        Integer to = s.minsToHighImpactEvent();
        Integer since = s.minsSinceHighImpactEvent();
        if (to == null && since == null) return "UNKNOWN";
        if (to != null && to >= 0 && to <= 30) return "PRE_EVENT_30M";
        if (since != null && since >= 0 && since <= 30) return "POST_EVENT_30M";
        if (since != null && since > 30 && since <= 120) return "COOLDOWN_30_120M";
        if (to != null && to > 30 && to <= 120) return "APPROACH_30_120M";
        return "OUTSIDE_120M";
    }

    private static AlphaRsiDtos.PercentileSummary summarizePercentiles(List<Double> values) {
        if (values.isEmpty()) return new AlphaRsiDtos.PercentileSummary(0, 0.0, 0.0, 0.0, 0.0, 0.0);
        List<Double> sorted = values.stream().filter(v -> v != null && Double.isFinite(v)).sorted().toList();
        if (sorted.isEmpty()) return new AlphaRsiDtos.PercentileSummary(0, 0.0, 0.0, 0.0, 0.0, 0.0);
        double mean = round4(sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
        return new AlphaRsiDtos.PercentileSummary(
                sorted.size(), mean, quantile(sorted, 0.25), quantile(sorted, 0.50), quantile(sorted, 0.75), quantile(sorted, 0.90)
        );
    }

    private static double quantile(List<Double> sorted, double q) {
        if (sorted.isEmpty()) return 0.0;
        if (sorted.size() == 1) return round4(sorted.get(0));
        double pos = q * (sorted.size() - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        if (lo == hi) return round4(sorted.get(lo));
        double frac = pos - lo;
        return round4(sorted.get(lo) * (1.0 - frac) + sorted.get(hi) * frac);
    }

    private AlphaRsiDtos.ExitDiagnosticsResponse parsePythonExitDiagnostics(Map<String, Object> m) {
        Map<String, Object> mm = asMap(m.get("mfe_mae"));
        Map<String, Object> fva = asMap(m.get("filter_value_add"));
        List<AlphaRsiDtos.EventWindowStats> windows = asListOfMaps(m.get("event_windows")).stream()
                .map(w -> new AlphaRsiDtos.EventWindowStats(
                        String.valueOf(w.getOrDefault("window_code", "")),
                        String.valueOf(w.getOrDefault("label", "")),
                        intVal(w, "count", 0),
                        Boolean.TRUE.equals(w.get("low_sample")),
                        nullableDouble(w, "expectancy_r") != null ? nullableDouble(w, "expectancy_r") : 0.0,
                        nullableDouble(w, "profit_factor") != null ? nullableDouble(w, "profit_factor") : 0.0,
                        nullableDouble(w, "win_rate") != null ? nullableDouble(w, "win_rate") : 0.0
                )).toList();
        List<AlphaRsiDtos.MfeMaePoint> scatter = asListOfMaps(m.get("scatter_points")).stream()
                .map(p -> new AlphaRsiDtos.MfeMaePoint(
                        String.valueOf(p.getOrDefault("signal_uid", "")),
                        nullableDouble(p, "mae_atr") != null ? nullableDouble(p, "mae_atr") : 0.0,
                        nullableDouble(p, "mfe_atr") != null ? nullableDouble(p, "mfe_atr") : 0.0,
                        nullableDouble(p, "r_multiple") != null ? nullableDouble(p, "r_multiple") : 0.0,
                        nullableDouble(p, "net_profit_usd") != null ? nullableDouble(p, "net_profit_usd") : 0.0,
                        Boolean.TRUE.equals(p.get("is_win"))
                )).toList();
        return new AlphaRsiDtos.ExitDiagnosticsResponse(
                intVal(m, "sample_count", 0),
                intVal(m, "executed_count", 0),
                intVal(m, "filtered_count", 0),
                new AlphaRsiDtos.MfeMaeStats(
                        parsePercentile(asMap(mm.get("all_mfe_atr"))),
                        parsePercentile(asMap(mm.get("all_mae_atr"))),
                        parsePercentile(asMap(mm.get("win_mfe_atr"))),
                        parsePercentile(asMap(mm.get("win_mae_atr"))),
                        parsePercentile(asMap(mm.get("loss_mfe_atr"))),
                        parsePercentile(asMap(mm.get("loss_mae_atr"))),
                        nullableDouble(mm, "avg_mfe_capture_ratio"),
                        strVal(mm, "mfe_capture_unit", "UNAVAILABLE")
                ),
                new AlphaRsiDtos.FilterValueAddStats(
                        intVal(fva, "filtered_count", 0),
                        intVal(fva, "shadow_populated_count", 0),
                        intVal(fva, "avoided_loss_count", 0),
                        intVal(fva, "missed_win_count", 0),
                        nullableDouble(fva, "avg_shadow_r"),
                        nullableDouble(fva, "net_value_add_r") != null ? nullableDouble(fva, "net_value_add_r") : 0.0,
                        nullableDouble(fva, "avg_shadow_mfe_atr"),
                        nullableDouble(fva, "avg_shadow_mae_atr")
                ),
                windows,
                scatter,
                "python-sidecar"
        );
    }

    private AlphaRsiDtos.PercentileSummary parsePercentile(Map<String, Object> m) {
        return new AlphaRsiDtos.PercentileSummary(
                intVal(m, "count", 0),
                nullableDouble(m, "mean") != null ? nullableDouble(m, "mean") : 0.0,
                nullableDouble(m, "p25") != null ? nullableDouble(m, "p25") : 0.0,
                nullableDouble(m, "p50") != null ? nullableDouble(m, "p50") : 0.0,
                nullableDouble(m, "p75") != null ? nullableDouble(m, "p75") : 0.0,
                nullableDouble(m, "p90") != null ? nullableDouble(m, "p90") : 0.0
        );
    }

    private AlphaRsiDtos.ReconcileResponse parsePythonReconcile(Map<String, Object> m) {
        List<AlphaRsiDtos.ReconcilePair> pairs = asListOfMaps(m.get("matched_pairs")).stream()
                .map(p -> new AlphaRsiDtos.ReconcilePair(
                        String.valueOf(p.getOrDefault("symbol", "")),
                        String.valueOf(p.getOrDefault("direction", "BUY")),
                        String.valueOf(p.getOrDefault("live_signal_uid", "")),
                        String.valueOf(p.getOrDefault("backtest_signal_uid", "")),
                        longVal(p, "live_open_time_utc_ms", 0L),
                        longVal(p, "backtest_open_time_utc_ms", 0L),
                        longVal(p, "time_delta_ms", 0L),
                        nullableDouble(p, "slippage_delta_pips"),
                        nullableDouble(p, "pnl_delta_usd"),
                        nullableDouble(p, "r_delta")
                )).toList();
        return new AlphaRsiDtos.ReconcileResponse(
                intVal(m, "tolerance_sec", 5),
                intVal(m, "live_count", 0),
                intVal(m, "backtest_count", 0),
                intVal(m, "matched_count", 0),
                intVal(m, "live_only_count", 0),
                intVal(m, "backtest_only_count", 0),
                nullableDouble(m, "signal_alignment_rate") != null ? nullableDouble(m, "signal_alignment_rate") : 0.0,
                nullableDouble(m, "avg_slippage_delta_pips"),
                nullableDouble(m, "p50_slippage_delta_pips"),
                nullableDouble(m, "p95_slippage_delta_pips"),
                nullableDouble(m, "avg_pnl_delta_usd"),
                nullableDouble(m, "avg_r_delta"),
                pairs,
                toStringList(m.get("unmatched_live_uids")),
                toStringList(m.get("unmatched_backtest_uids")),
                "python-sidecar"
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
        m.put("mins_to_high_impact_event", s.minsToHighImpactEvent());
        m.put("mins_since_high_impact_event", s.minsSinceHighImpactEvent());
        m.put("shadow_r_multiple", s.shadowRMultiple());
        m.put("shadow_mfe_atr", s.shadowMfeAtr());
        m.put("shadow_mae_atr", s.shadowMaeAtr());
        return m;
    }


}
