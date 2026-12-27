package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.*;

/**
 * Cohesive collaborator handling feature snapshot ingestion (CSV/JSONL/synthetic fixture/MT5 archive),
 * economic calendar distance enrichment, and counterfactual shadow barrier backfilling.
 */
@Slf4j
final class AlphaRsiSnapshotImporter {

    private final AlphaRsiStore store;
    private final AlpharsixPortalContext portalContext;
    private final AlphaRsiPolicyGuard policyGuard;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();

    AlphaRsiSnapshotImporter(
            AlphaRsiStore store,
            AlpharsixPortalContext portalContext,
            AlphaRsiPolicyGuard policyGuard) {
        this.store = store;
        this.portalContext = portalContext;
        this.policyGuard = policyGuard;
    }

    AlphaRsiDtos.ImportSnapshotsResult importSnapshots(AlphaRsiDtos.ImportSnapshotsRequest req) {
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

        List<AlphaRsiDtos.SnapshotRecord> enriched = enrichDerivedDimensionlessFeatures(
                enrichWithEconomicCalendar(parsed));
        int[] counts = store.insertSnapshots(enriched, System.currentTimeMillis());
        return new AlphaRsiDtos.ImportSnapshotsResult(enriched.size(), counts[0], counts[1], warnings);
    }

    AlphaRsiDtos.ImportSnapshotsResult importSyntheticFixture() {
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

    AlphaRsiDtos.ImportSnapshotsResult importFromMt5Archive(AlphaRsiDtos.ImportFromMt5ArchiveRequest req) {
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

        List<AlphaRsiDtos.SnapshotRecord> enriched = enrichDerivedDimensionlessFeatures(
                enrichWithEconomicCalendar(rows));
        int[] counts = store.insertSnapshots(enriched, System.currentTimeMillis());
        List<String> warnings = List.of(
                "已从 MT5 回测存档（" + archiveId + "）零改码导入基础成交归因（时段/星期/持仓时长/财经日历距离/净盈亏）；"
                        + "微结构因子（ATR 分位、5s 波动、点差、MFE/MAE）需嵌入 FeatureSnapshotLogger.mqh 后获取。"
        );
        return new AlphaRsiDtos.ImportSnapshotsResult(enriched.size(), counts[0], counts[1], warnings);
    }

    AlphaRsiDtos.BackfillShadowResult backfillShadowOutcomes(AlphaRsiDtos.BackfillShadowRequest req) {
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

    /**
     * Deterministically derives strictly causal, dimensionless directional & interaction factors into extraFeatures
     * so Python factor mining (BH-FDR) immediately evaluates richer alpha signals even for existing snapshots.
     */
    private List<AlphaRsiDtos.SnapshotRecord> enrichDerivedDimensionlessFeatures(
            List<AlphaRsiDtos.SnapshotRecord> records) {
        if (records == null || records.isEmpty()) return List.of();
        List<AlphaRsiDtos.SnapshotRecord> out = new ArrayList<>(records.size());
        for (AlphaRsiDtos.SnapshotRecord s : records) {
            Map<String, Object> extra = new LinkedHashMap<>(s.extraFeatures() != null ? s.extraFeatures() : Map.of());
            double dirSign = "BUY".equalsIgnoreCase(s.direction()) ? 1.0 : ("SELL".equalsIgnoreCase(s.direction()) ? -1.0 : 0.0);
            if (!extra.containsKey("atr_m1_m5_ratio")
                    && s.atrM1Pips() != null && s.atrM5Pips() != null && s.atrM5Pips() > 1e-6) {
                extra.put("atr_m1_m5_ratio", round4(s.atrM1Pips() / s.atrM5Pips()));
            }
            if (!extra.containsKey("move_accel_5s_30s")
                    && s.move5sAtrRatio() != null && s.move30sAtrRatio() != null) {
                double denom = Math.max(0.05, Math.abs(s.move30sAtrRatio()));
                extra.put("move_accel_5s_30s", round4(s.move5sAtrRatio() / denom));
            }
            if (dirSign != 0.0 && !extra.containsKey("dir_aligned_move_5s") && s.move5sAtrRatio() != null) {
                extra.put("dir_aligned_move_5s", round4(dirSign * s.move5sAtrRatio()));
            }
            if (dirSign != 0.0 && !extra.containsKey("dir_aligned_dist_ema20") && s.distEma20Atr() != null) {
                extra.put("dir_aligned_dist_ema20", round4(dirSign * s.distEma20Atr()));
            }
            if (!extra.containsKey("spread_vol_pressure")
                    && s.spreadAtrRatio() != null && s.tickRateZscore30s() != null) {
                extra.put("spread_vol_pressure", round4(s.spreadAtrRatio() * (1.0 + Math.max(0.0, s.tickRateZscore30s()))));
            }
            out.add(new AlphaRsiDtos.SnapshotRecord(
                    s.schemaVersion(), s.runMode(), s.datasetRole(), s.sourceRefId(), s.profileId(), s.signalUid(),
                    s.dealTicket(), s.magicNumber(), s.symbol(), s.direction(), s.signalAction(),
                    s.openTimeUtcMs(), s.closeTimeUtcMs(), s.sessionBucket(), s.hourUtc(), s.weekdayUtc(),
                    s.atrM1Pips(), s.atrM5Pips(), s.atrPctRank60m(), s.move5sAtrRatio(), s.move30sAtrRatio(),
                    s.spreadAtrRatio(), s.spreadPips(), s.distEma20Atr(), s.tickRateZscore30s(), s.regimeState(),
                    s.expectedSlippagePips(), s.netProfitUsd(), s.rMultiple(), s.mfeAtr(), s.maeAtr(),
                    s.holdDurationSec(), s.minsToHighImpactEvent(), s.minsSinceHighImpactEvent(),
                    s.shadowRMultiple(), s.shadowMfeAtr(), s.shadowMaeAtr(), extra
            ));
        }
        return out;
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
}
