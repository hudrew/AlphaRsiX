package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.util.function.Supplier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Persistence facade for α-Rsi: uses PostgreSQL (V7 tables) when enabled,
 * with a clean in-memory fallback when ALPHARSIX_DB_ENABLED=false.
 */
@Component
public class AlphaRsiStore {

    private final JdbcClient jdbc;
    private final TransactionOperations tx;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();

    // In-memory fallback stores (used when PostgreSQL is disabled)
    private final Map<String, AlphaRsiDtos.SnapshotRecord> memSnapshots = new ConcurrentHashMap<>();
    private final Map<String, AlphaRsiDtos.EaProfileRecord> memProfiles = new ConcurrentHashMap<>();
    private final List<AlphaRsiDtos.DiagnosisRecord> memDiagnoses = new CopyOnWriteArrayList<>();
    private final Map<String, AlphaRsiDtos.CampaignRecord> memCampaigns = new ConcurrentHashMap<>();
    private final List<AlphaRsiDtos.TrialRecord> memTrials = new CopyOnWriteArrayList<>();
    private final List<AlphaRsiDtos.EvolutionMemoryRecord> memMemories = new CopyOnWriteArrayList<>();
    private final Map<String, AlphaRsiDtos.CandidatePromotionRecord> memPromotions = new ConcurrentHashMap<>();
    private final Map<String, AlphaRsiDtos.HoldoutSlotRecord> memHoldoutSlots = new ConcurrentHashMap<>();
    private final List<AlphaRsiDtos.DriftSnapshotRecord> memDriftSnapshots = new CopyOnWriteArrayList<>();
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> memProfileCumulativeTrials = new ConcurrentHashMap<>();

    public AlphaRsiStore(ObjectProvider<JdbcClient> jdbcProvider) {
        this.jdbc = jdbcProvider.getIfAvailable();
        this.tx = null;
    }

    @Autowired
    public AlphaRsiStore(
            ObjectProvider<JdbcClient> jdbcProvider,
            ObjectProvider<TransactionOperations> txProvider) {
        this.jdbc = jdbcProvider.getIfAvailable();
        this.tx = txProvider.getIfAvailable();
    }

    public <T> T inTransaction(Supplier<T> action) {
        if (jdbc != null && tx != null) {
            return tx.execute(status -> action.get());
        }
        return action.get();
    }

    public boolean isDatabaseEnabled() {
        return jdbc != null;
    }

    public int countSnapshots() {
        if (jdbc != null) {
            Integer cnt = jdbc.sql("SELECT COUNT(*) FROM t_rsi_feature_snapshot").query(Integer.class).single();
            return cnt != null ? cnt : 0;
        }
        return memSnapshots.size();
    }

    public int countProfiles() {
        if (jdbc != null) {
            Integer cnt = jdbc.sql("SELECT COUNT(*) FROM t_rsi_ea_profile WHERE status = 'ACTIVE'")
                    .query(Integer.class).single();
            return cnt != null ? cnt : 0;
        }
        return (int) memProfiles.values().stream().filter(p -> "ACTIVE".equals(p.status())).count();
    }

    public int countRunningCampaigns() {
        if (jdbc != null) {
            Integer cnt = jdbc.sql("SELECT COUNT(*) FROM t_rsi_campaign WHERE status = 'RUNNING'")
                    .query(Integer.class).single();
            return cnt != null ? cnt : 0;
        }
        return (int) memCampaigns.values().stream()
                .filter(c -> "RUNNING".equals(c.status())).count();
    }

    public int countPendingApprovals() {
        if (jdbc != null) {
            Integer cnt = jdbc.sql("""
                    SELECT COUNT(*) FROM t_rsi_candidate_promotion
                    WHERE stage IN ('BACKTEST_PASS', 'OOS_REQUESTED', 'OOS_PASS', 'DEMO_OBSERVE')
                    """).query(Integer.class).single();
            return cnt != null ? cnt : 0;
        }
        return (int) memPromotions.values().stream()
                .filter(p -> "BACKTEST_PASS".equals(p.stage())
                        || "OOS_REQUESTED".equals(p.stage())
                        || "OOS_PASS".equals(p.stage())
                        || "DEMO_OBSERVE".equals(p.stage()))
                .count();
    }

    public AlphaRsiDtos.EaProfileRecord getProfile(String profileId) {
        if (profileId == null || profileId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT profile_id, ea_name, symbol, magic_number, base_mq5_path,
                           core_manifest_sha256, core_files_json::text, evolvable_slots_json::text,
                           param_bounds_json::text, base_set_content, base_set_sha256, status,
                           created_at_utc_ms, updated_at_utc_ms
                    FROM t_rsi_ea_profile WHERE profile_id = :id
                    """).param("id", profileId).query((rs, rowNum) -> new AlphaRsiDtos.EaProfileRecord(
                    rs.getString("profile_id"),
                    rs.getString("ea_name"),
                    rs.getString("symbol"),
                    rs.getObject("magic_number") != null ? rs.getLong("magic_number") : null,
                    rs.getString("base_mq5_path"),
                    rs.getString("core_manifest_sha256"),
                    fromJsonStringList(rs.getString("core_files_json")),
                    fromJsonStringList(rs.getString("evolvable_slots_json")),
                    fromJsonMap(rs.getString("param_bounds_json")),
                    rs.getString("base_set_content"),
                    rs.getString("base_set_sha256"),
                    rs.getString("status"),
                    rs.getLong("created_at_utc_ms"),
                    rs.getLong("updated_at_utc_ms")
            )).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memProfiles.get(profileId);
    }

    public int[] insertSnapshots(List<AlphaRsiDtos.SnapshotRecord> records, long nowMs) {
        int inserted = 0;
        int skipped = 0;
        if (jdbc != null) {
            return inTransaction(() -> {
                int ins = 0;
                int skp = 0;
                for (AlphaRsiDtos.SnapshotRecord s : records) {
                    int updated = jdbc.sql("""
                            INSERT INTO t_rsi_feature_snapshot (
                                schema_version, run_mode, dataset_role, source_ref_id, profile_id, signal_uid,
                                deal_ticket, magic_number, symbol, direction, signal_action,
                                open_time_utc_ms, close_time_utc_ms, session_bucket, hour_utc, weekday_utc,
                                atr_m1_pips, atr_m5_pips, atr_pct_rank_60m, move_5s_atr_ratio, move_30s_atr_ratio,
                                spread_atr_ratio, spread_pips, dist_ema20_atr, tick_rate_zscore_30s, regime_state,
                                expected_slippage_pips, net_profit_usd, r_multiple, mfe_atr, mae_atr,
                                hold_duration_sec, mins_to_high_impact_event, mins_since_high_impact_event,
                                shadow_r_multiple, shadow_mfe_atr, shadow_mae_atr, extra_features_json, ingested_at_utc_ms
                            ) VALUES (
                                :schemaVersion, :runMode, :datasetRole, :sourceRefId, :profileId, :signalUid,
                                :dealTicket, :magicNumber, :symbol, :direction, :signalAction,
                                :openTimeUtcMs, :closeTimeUtcMs, :sessionBucket, :hourUtc, :weekdayUtc,
                                :atrM1Pips, :atrM5Pips, :atrPctRank60m, :move5sAtrRatio, :move30sAtrRatio,
                                :spreadAtrRatio, :spreadPips, :distEma20Atr, :tickRateZscore30s, :regimeState,
                                :expectedSlippagePips, :netProfitUsd, :rMultiple, :mfeAtr, :maeAtr,
                                :holdDurationSec, :minsToHighImpactEvent, :minsSinceHighImpactEvent,
                                :shadowRMultiple, :shadowMfeAtr, :shadowMaeAtr, CAST(:extraJson AS jsonb), :ingestedAt
                            ) ON CONFLICT (run_mode, source_ref_id, signal_uid) DO NOTHING
                            """)
                            .param("schemaVersion", s.schemaVersion())
                            .param("runMode", s.runMode())
                            .param("datasetRole", s.datasetRole())
                            .param("sourceRefId", s.sourceRefId())
                            .param("profileId", s.profileId())
                            .param("signalUid", s.signalUid())
                            .param("dealTicket", s.dealTicket())
                            .param("magicNumber", s.magicNumber())
                            .param("symbol", s.symbol())
                            .param("direction", s.direction())
                            .param("signalAction", s.signalAction())
                            .param("openTimeUtcMs", s.openTimeUtcMs())
                            .param("closeTimeUtcMs", s.closeTimeUtcMs())
                            .param("sessionBucket", s.sessionBucket())
                            .param("hourUtc", s.hourUtc())
                            .param("weekdayUtc", s.weekdayUtc())
                            .param("atrM1Pips", s.atrM1Pips())
                            .param("atrM5Pips", s.atrM5Pips())
                            .param("atrPctRank60m", s.atrPctRank60m())
                            .param("move5sAtrRatio", s.move5sAtrRatio())
                            .param("move30sAtrRatio", s.move30sAtrRatio())
                            .param("spreadAtrRatio", s.spreadAtrRatio())
                            .param("spreadPips", s.spreadPips())
                            .param("distEma20Atr", s.distEma20Atr())
                            .param("tickRateZscore30s", s.tickRateZscore30s())
                            .param("regimeState", s.regimeState())
                            .param("expectedSlippagePips", s.expectedSlippagePips())
                            .param("netProfitUsd", s.netProfitUsd())
                            .param("rMultiple", s.rMultiple())
                            .param("mfeAtr", s.mfeAtr())
                            .param("maeAtr", s.maeAtr())
                            .param("holdDurationSec", s.holdDurationSec())
                            .param("minsToHighImpactEvent", s.minsToHighImpactEvent())
                            .param("minsSinceHighImpactEvent", s.minsSinceHighImpactEvent())
                            .param("shadowRMultiple", s.shadowRMultiple())
                            .param("shadowMfeAtr", s.shadowMfeAtr())
                            .param("shadowMaeAtr", s.shadowMaeAtr())
                            .param("extraJson", toJson(s.extraFeatures() != null ? s.extraFeatures() : Map.of()))
                            .param("ingestedAt", nowMs)
                            .update();
                    if (updated > 0) ins++;
                    else skp++;
                }
                return new int[]{ins, skp};
            });
        }

        for (AlphaRsiDtos.SnapshotRecord s : records) {
            String key = s.runMode() + "|" + s.sourceRefId() + "|" + s.signalUid();
            if (memSnapshots.putIfAbsent(key, s) == null) inserted++;
            else skipped++;
        }
        return new int[]{inserted, skipped};
    }

    public boolean updateShadowOutcome(
            String runMode, String sourceRefId, String signalUid,
            double shadowR, double shadowMfeAtr, double shadowMaeAtr) {
        if (jdbc != null) {
            int updated = jdbc.sql("""
                    UPDATE t_rsi_feature_snapshot
                    SET shadow_r_multiple = :shadowR,
                        shadow_mfe_atr = :shadowMfeAtr,
                        shadow_mae_atr = :shadowMaeAtr
                    WHERE run_mode = :runMode
                      AND source_ref_id = :sourceRefId
                      AND signal_uid = :signalUid
                    """)
                    .param("shadowR", shadowR)
                    .param("shadowMfeAtr", shadowMfeAtr)
                    .param("shadowMaeAtr", shadowMaeAtr)
                    .param("runMode", runMode)
                    .param("sourceRefId", sourceRefId)
                    .param("signalUid", signalUid)
                    .update();
            return updated > 0;
        }
        String key = runMode + "|" + sourceRefId + "|" + signalUid;
        AlphaRsiDtos.SnapshotRecord existing = memSnapshots.get(key);
        if (existing == null) return false;
        memSnapshots.put(key, new AlphaRsiDtos.SnapshotRecord(
                existing.schemaVersion(), existing.runMode(), existing.datasetRole(), existing.sourceRefId(),
                existing.profileId(), existing.signalUid(), existing.dealTicket(), existing.magicNumber(),
                existing.symbol(), existing.direction(), existing.signalAction(), existing.openTimeUtcMs(),
                existing.closeTimeUtcMs(), existing.sessionBucket(), existing.hourUtc(), existing.weekdayUtc(),
                existing.atrM1Pips(), existing.atrM5Pips(), existing.atrPctRank60m(), existing.move5sAtrRatio(),
                existing.move30sAtrRatio(), existing.spreadAtrRatio(), existing.spreadPips(), existing.distEma20Atr(),
                existing.tickRateZscore30s(), existing.regimeState(), existing.expectedSlippagePips(),
                existing.netProfitUsd(), existing.rMultiple(), existing.mfeAtr(), existing.maeAtr(),
                existing.holdDurationSec(), existing.minsToHighImpactEvent(), existing.minsSinceHighImpactEvent(),
                shadowR, shadowMfeAtr, shadowMaeAtr, existing.extraFeatures()
        ));
        return true;
    }

    public List<AlphaRsiDtos.SnapshotRecord> querySnapshots(
            String symbol, String runMode, Long magicNumber, String signalAction, Long fromUtcMs, Long toUtcMs) {
        if (jdbc != null) {
            StringBuilder sql = new StringBuilder("""
                    SELECT schema_version, run_mode, dataset_role, source_ref_id, profile_id, signal_uid,
                           deal_ticket, magic_number, symbol, direction, signal_action,
                           open_time_utc_ms, close_time_utc_ms, session_bucket, hour_utc, weekday_utc,
                           atr_m1_pips, atr_m5_pips, atr_pct_rank_60m, move_5s_atr_ratio, move_30s_atr_ratio,
                           spread_atr_ratio, spread_pips, dist_ema20_atr, tick_rate_zscore_30s, regime_state,
                           expected_slippage_pips, net_profit_usd, r_multiple, mfe_atr, mae_atr,
                           hold_duration_sec, mins_to_high_impact_event, mins_since_high_impact_event,
                           shadow_r_multiple, shadow_mfe_atr, shadow_mae_atr, extra_features_json::text
                    FROM t_rsi_feature_snapshot WHERE 1=1
                    """);
            Map<String, Object> params = new LinkedHashMap<>();
            if (symbol != null && !symbol.isBlank() && !"ALL".equalsIgnoreCase(symbol)) {
                sql.append(" AND symbol = :symbol");
                params.put("symbol", symbol.trim().toUpperCase());
            }
            if (runMode != null && !runMode.isBlank() && !"ALL".equalsIgnoreCase(runMode)) {
                sql.append(" AND run_mode = :runMode");
                params.put("runMode", runMode.trim().toUpperCase());
            }
            if (magicNumber != null) {
                sql.append(" AND magic_number = :magicNumber");
                params.put("magicNumber", magicNumber);
            }
            if (signalAction != null && !signalAction.isBlank() && !"ALL".equalsIgnoreCase(signalAction)) {
                sql.append(" AND signal_action = :signalAction");
                params.put("signalAction", signalAction.trim().toUpperCase());
            }
            if (fromUtcMs != null) {
                sql.append(" AND open_time_utc_ms >= :fromUtcMs");
                params.put("fromUtcMs", fromUtcMs);
            }
            if (toUtcMs != null) {
                sql.append(" AND open_time_utc_ms <= :toUtcMs");
                params.put("toUtcMs", toUtcMs);
            }
            sql.append(" ORDER BY open_time_utc_ms ASC LIMIT 50000");
            var stmt = jdbc.sql(sql.toString());
            for (var e : params.entrySet()) {
                stmt = stmt.param(e.getKey(), e.getValue());
            }
            return stmt.query((rs, rowNum) -> new AlphaRsiDtos.SnapshotRecord(
                    rs.getString("schema_version"),
                    rs.getString("run_mode"),
                    rs.getString("dataset_role"),
                    rs.getString("source_ref_id"),
                    rs.getString("profile_id"),
                    rs.getString("signal_uid"),
                    rs.getLong("deal_ticket"),
                    rs.getLong("magic_number"),
                    rs.getString("symbol"),
                    rs.getString("direction"),
                    rs.getString("signal_action"),
                    rs.getLong("open_time_utc_ms"),
                    rs.getObject("close_time_utc_ms") != null ? rs.getLong("close_time_utc_ms") : null,
                    rs.getString("session_bucket"),
                    rs.getInt("hour_utc"),
                    rs.getInt("weekday_utc"),
                    getNullableDouble(rs, "atr_m1_pips"),
                    getNullableDouble(rs, "atr_m5_pips"),
                    getNullableDouble(rs, "atr_pct_rank_60m"),
                    getNullableDouble(rs, "move_5s_atr_ratio"),
                    getNullableDouble(rs, "move_30s_atr_ratio"),
                    getNullableDouble(rs, "spread_atr_ratio"),
                    getNullableDouble(rs, "spread_pips"),
                    getNullableDouble(rs, "dist_ema20_atr"),
                    getNullableDouble(rs, "tick_rate_zscore_30s"),
                    rs.getString("regime_state"),
                    getNullableDouble(rs, "expected_slippage_pips"),
                    getNullableDouble(rs, "net_profit_usd"),
                    getNullableDouble(rs, "r_multiple"),
                    getNullableDouble(rs, "mfe_atr"),
                    getNullableDouble(rs, "mae_atr"),
                    rs.getObject("hold_duration_sec") != null ? rs.getLong("hold_duration_sec") : null,
                    rs.getObject("mins_to_high_impact_event") != null ? rs.getInt("mins_to_high_impact_event") : null,
                    rs.getObject("mins_since_high_impact_event") != null ? rs.getInt("mins_since_high_impact_event") : null,
                    getNullableDouble(rs, "shadow_r_multiple"),
                    getNullableDouble(rs, "shadow_mfe_atr"),
                    getNullableDouble(rs, "shadow_mae_atr"),
                    fromJsonMap(rs.getString("extra_features_json"))
            )).list();
        }

        List<AlphaRsiDtos.SnapshotRecord> out = new ArrayList<>();
        for (AlphaRsiDtos.SnapshotRecord s : memSnapshots.values()) {
            if (symbol != null && !symbol.isBlank() && !"ALL".equalsIgnoreCase(symbol)
                    && !symbol.equalsIgnoreCase(s.symbol())) continue;
            if (runMode != null && !runMode.isBlank() && !"ALL".equalsIgnoreCase(runMode)
                    && !runMode.equalsIgnoreCase(s.runMode())) continue;
            if (magicNumber != null && s.magicNumber() != magicNumber) continue;
            if (signalAction != null && !signalAction.isBlank() && !"ALL".equalsIgnoreCase(signalAction)
                    && !signalAction.equalsIgnoreCase(s.signalAction())) continue;
            if (fromUtcMs != null && s.openTimeUtcMs() < fromUtcMs) continue;
            if (toUtcMs != null && s.openTimeUtcMs() > toUtcMs) continue;
            out.add(s);
        }
        out.sort(Comparator.comparingLong(AlphaRsiDtos.SnapshotRecord::openTimeUtcMs));
        return out;
    }

    public void saveDiagnosis(AlphaRsiDtos.DiagnosisRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_diagnosis_report (
                        diagnosis_id, profile_id, symbol, query_filter_json, input_stats_sha256,
                        sample_count, provider, model, prompt_version, findings_json, hypotheses_json,
                        token_usage, latency_ms, created_by, created_at_utc_ms
                    ) VALUES (
                        :id, :profileId, :symbol, CAST(:queryJson AS jsonb), :sha,
                        :sampleCount, :provider, :model, :promptVersion, CAST(:findingsJson AS jsonb), CAST(:hypJson AS jsonb),
                        :tokenUsage, :latencyMs, :createdBy, :createdAt
                    )
                    """)
                    .param("id", rec.diagnosisId())
                    .param("profileId", rec.profileId())
                    .param("symbol", rec.symbol())
                    .param("queryJson", toJson(rec.queryFilter()))
                    .param("sha", rec.inputStatsSha256())
                    .param("sampleCount", rec.sampleCount())
                    .param("provider", rec.provider())
                    .param("model", rec.model())
                    .param("promptVersion", rec.promptVersion())
                    .param("findingsJson", toJson(rec.findings()))
                    .param("hypJson", toJson(rec.hypotheses()))
                    .param("tokenUsage", rec.tokenUsage())
                    .param("latencyMs", rec.latencyMs())
                    .param("createdBy", rec.createdBy())
                    .param("createdAt", rec.createdAtUtcMs())
                    .update();
            return;
        }
        synchronized (memDiagnoses) {
            memDiagnoses.add(0, rec);
            while (memDiagnoses.size() > 50) {
                memDiagnoses.remove(memDiagnoses.size() - 1);
            }
        }
    }

    public AlphaRsiDtos.DiagnosisRecord getDiagnosis(String diagnosisId) {
        if (diagnosisId == null || diagnosisId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT diagnosis_id, profile_id, symbol, query_filter_json::text, input_stats_sha256,
                           sample_count, provider, model, prompt_version, findings_json::text, hypotheses_json::text,
                           token_usage, latency_ms, created_by, created_at_utc_ms
                    FROM t_rsi_diagnosis_report WHERE diagnosis_id = :id
                    """).param("id", diagnosisId).query((rs, rowNum) -> new AlphaRsiDtos.DiagnosisRecord(
                    rs.getString("diagnosis_id"),
                    rs.getString("profile_id"),
                    rs.getString("symbol"),
                    fromJsonMap(rs.getString("query_filter_json")),
                    rs.getString("input_stats_sha256"),
                    rs.getInt("sample_count"),
                    rs.getString("provider"),
                    rs.getString("model"),
                    rs.getString("prompt_version"),
                    fromJsonMap(rs.getString("findings_json")),
                    fromJsonList(rs.getString("hypotheses_json")),
                    rs.getInt("token_usage"),
                    rs.getLong("latency_ms"),
                    rs.getString("created_by"),
                    rs.getLong("created_at_utc_ms")
            )).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memDiagnoses.stream().filter(d -> diagnosisId.equals(d.diagnosisId())).findFirst().orElse(null);
    }

    public List<AlphaRsiDtos.DiagnosisRecord> listDiagnoses(String symbol, int limit) {
        if (jdbc != null) {
            String sql = (symbol != null && !symbol.isBlank() && !"ALL".equalsIgnoreCase(symbol))
                    ? "SELECT diagnosis_id, profile_id, symbol, query_filter_json::text, input_stats_sha256, sample_count, provider, model, prompt_version, findings_json::text, hypotheses_json::text, token_usage, latency_ms, created_by, created_at_utc_ms FROM t_rsi_diagnosis_report WHERE symbol = :symbol ORDER BY created_at_utc_ms DESC LIMIT :limit"
                    : "SELECT diagnosis_id, profile_id, symbol, query_filter_json::text, input_stats_sha256, sample_count, provider, model, prompt_version, findings_json::text, hypotheses_json::text, token_usage, latency_ms, created_by, created_at_utc_ms FROM t_rsi_diagnosis_report ORDER BY created_at_utc_ms DESC LIMIT :limit";
            var stmt = jdbc.sql(sql).param("limit", limit);
            if (symbol != null && !symbol.isBlank() && !"ALL".equalsIgnoreCase(symbol)) {
                stmt = stmt.param("symbol", symbol.trim().toUpperCase());
            }
            return stmt.query((rs, rowNum) -> new AlphaRsiDtos.DiagnosisRecord(
                    rs.getString("diagnosis_id"),
                    rs.getString("profile_id"),
                    rs.getString("symbol"),
                    fromJsonMap(rs.getString("query_filter_json")),
                    rs.getString("input_stats_sha256"),
                    rs.getInt("sample_count"),
                    rs.getString("provider"),
                    rs.getString("model"),
                    rs.getString("prompt_version"),
                    fromJsonMap(rs.getString("findings_json")),
                    fromJsonList(rs.getString("hypotheses_json")),
                    rs.getInt("token_usage"),
                    rs.getLong("latency_ms"),
                    rs.getString("created_by"),
                    rs.getLong("created_at_utc_ms")
            )).list();
        }
        return memDiagnoses.stream()
                .filter(d -> symbol == null || symbol.isBlank() || "ALL".equalsIgnoreCase(symbol) || symbol.equalsIgnoreCase(d.symbol()))
                .limit(limit)
                .toList();
    }

    public AlphaRsiDtos.EaProfileRecord upsertProfile(AlphaRsiDtos.EaProfileRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_ea_profile (
                        profile_id, ea_name, symbol, magic_number, base_mq5_path,
                        core_manifest_sha256, core_files_json, evolvable_slots_json, param_bounds_json,
                        base_set_content, base_set_sha256, status, created_at_utc_ms, updated_at_utc_ms
                    ) VALUES (
                        :id, :eaName, :symbol, :magicNumber, :baseMq5Path,
                        :coreSha, CAST(:coreFiles AS jsonb), CAST(:slots AS jsonb), CAST(:bounds AS jsonb),
                        :setContent, :setSha, :status, :createdAt, :updatedAt
                    ) ON CONFLICT (profile_id) DO UPDATE SET
                        ea_name = EXCLUDED.ea_name,
                        symbol = EXCLUDED.symbol,
                        magic_number = EXCLUDED.magic_number,
                        base_mq5_path = EXCLUDED.base_mq5_path,
                        core_manifest_sha256 = EXCLUDED.core_manifest_sha256,
                        core_files_json = EXCLUDED.core_files_json,
                        evolvable_slots_json = EXCLUDED.evolvable_slots_json,
                        param_bounds_json = EXCLUDED.param_bounds_json,
                        base_set_content = EXCLUDED.base_set_content,
                        base_set_sha256 = EXCLUDED.base_set_sha256,
                        status = EXCLUDED.status,
                        updated_at_utc_ms = EXCLUDED.updated_at_utc_ms
                    """)
                    .param("id", rec.profileId())
                    .param("eaName", rec.eaName())
                    .param("symbol", rec.symbol())
                    .param("magicNumber", rec.magicNumber())
                    .param("baseMq5Path", rec.baseMq5Path())
                    .param("coreSha", rec.coreManifestSha256())
                    .param("coreFiles", toJson(rec.coreFiles()))
                    .param("slots", toJson(rec.evolvableSlots()))
                    .param("bounds", toJson(rec.paramBounds()))
                    .param("setContent", rec.baseSetContent())
                    .param("setSha", rec.baseSetSha256())
                    .param("status", rec.status())
                    .param("createdAt", rec.createdAtUtcMs())
                    .param("updatedAt", rec.updatedAtUtcMs())
                    .update();
            return rec;
        }
        memProfiles.put(rec.profileId(), rec);
        return rec;
    }

    public List<AlphaRsiDtos.EaProfileRecord> listProfiles() {
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT profile_id, ea_name, symbol, magic_number, base_mq5_path,
                           core_manifest_sha256, core_files_json::text, evolvable_slots_json::text,
                           param_bounds_json::text, base_set_content, base_set_sha256, status,
                           created_at_utc_ms, updated_at_utc_ms
                    FROM t_rsi_ea_profile ORDER BY updated_at_utc_ms DESC
                    """).query((rs, rowNum) -> new AlphaRsiDtos.EaProfileRecord(
                    rs.getString("profile_id"),
                    rs.getString("ea_name"),
                    rs.getString("symbol"),
                    rs.getObject("magic_number") != null ? rs.getLong("magic_number") : null,
                    rs.getString("base_mq5_path"),
                    rs.getString("core_manifest_sha256"),
                    fromJsonStringList(rs.getString("core_files_json")),
                    fromJsonStringList(rs.getString("evolvable_slots_json")),
                    fromJsonMap(rs.getString("param_bounds_json")),
                    rs.getString("base_set_content"),
                    rs.getString("base_set_sha256"),
                    rs.getString("status"),
                    rs.getLong("created_at_utc_ms"),
                    rs.getLong("updated_at_utc_ms")
            )).list();
        }
        return memProfiles.values().stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.EaProfileRecord::updatedAtUtcMs).reversed())
                .toList();
    }

    public AlphaRsiDtos.CampaignRecord upsertCampaign(AlphaRsiDtos.CampaignRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_campaign (
                        campaign_id, campaign_name, profile_id, seed_diagnosis_id, symbol,
                        evolution_level, dataset_role, train_start_utc_ms, train_end_utc_ms,
                        valid_start_utc_ms, valid_end_utc_ms, embargo_sec, dataset_version_sha256, regime_filter,
                        active_mt5_job_id, wfa_folds, harness_policy_json,
                        budget_config_json, max_generations, current_generation, total_trials_n,
                        token_usage_total, best_trial_id, best_fitness_score, status, stop_reason,
                        created_by, created_at_utc_ms, updated_at_utc_ms
                    ) VALUES (
                        :id, :name, :profileId, :seedDiagId, :symbol,
                        :level, :role, :trainStart, :trainEnd,
                        :validStart, :validEnd, :embargoSec, :datasetSha, :regimeFilter,
                        :activeJobId, :wfaFolds, CAST(:policyJson AS jsonb),
                        CAST(:budgetJson AS jsonb), :maxGen, :curGen, :totalTrials,
                        :tokenTotal, :bestTrialId, :bestFitness, :status, :stopReason,
                        :createdBy, :createdAt, :updatedAt
                    ) ON CONFLICT (campaign_id) DO UPDATE SET
                        current_generation = EXCLUDED.current_generation,
                        total_trials_n = EXCLUDED.total_trials_n,
                        token_usage_total = EXCLUDED.token_usage_total,
                        best_trial_id = EXCLUDED.best_trial_id,
                        best_fitness_score = EXCLUDED.best_fitness_score,
                        status = EXCLUDED.status,
                        stop_reason = EXCLUDED.stop_reason,
                        active_mt5_job_id = EXCLUDED.active_mt5_job_id,
                        updated_at_utc_ms = EXCLUDED.updated_at_utc_ms
                    """)
                    .param("id", rec.campaignId())
                    .param("name", rec.campaignName())
                    .param("profileId", rec.profileId())
                    .param("seedDiagId", rec.seedDiagnosisId())
                    .param("symbol", rec.symbol())
                    .param("level", rec.evolutionLevel())
                    .param("role", rec.datasetRole())
                    .param("trainStart", rec.trainStartUtcMs())
                    .param("trainEnd", rec.trainEndUtcMs())
                    .param("validStart", rec.validStartUtcMs())
                    .param("validEnd", rec.validEndUtcMs())
                    .param("embargoSec", rec.embargoSec())
                    .param("datasetSha", rec.datasetVersionSha256())
                    .param("regimeFilter", rec.regimeFilter())
                    .param("activeJobId", rec.activeMt5JobId())
                    .param("wfaFolds", rec.wfaFolds())
                    .param("policyJson", toJson(rec.harnessPolicy() != null ? rec.harnessPolicy() : Map.of()))
                    .param("budgetJson", toJson(rec.budgetConfig() != null ? rec.budgetConfig() : Map.of()))
                    .param("maxGen", rec.maxGenerations())
                    .param("curGen", rec.currentGeneration())
                    .param("totalTrials", rec.totalTrialsN())
                    .param("tokenTotal", rec.tokenUsageTotal())
                    .param("bestTrialId", rec.bestTrialId())
                    .param("bestFitness", rec.bestFitnessScore())
                    .param("status", rec.status())
                    .param("stopReason", rec.stopReason())
                    .param("createdBy", rec.createdBy())
                    .param("createdAt", rec.createdAtUtcMs())
                    .param("updatedAt", rec.updatedAtUtcMs())
                    .update();
            return rec;
        }
        memCampaigns.put(rec.campaignId(), rec);
        return rec;
    }

    public AlphaRsiDtos.CampaignRecord getCampaign(String campaignId) {
        if (campaignId == null || campaignId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT campaign_id, campaign_name, profile_id, seed_diagnosis_id, symbol,
                           evolution_level, dataset_role, train_start_utc_ms, train_end_utc_ms,
                           valid_start_utc_ms, valid_end_utc_ms, embargo_sec, dataset_version_sha256, regime_filter,
                           active_mt5_job_id, wfa_folds, harness_policy_json::text,
                           budget_config_json::text, max_generations, current_generation, total_trials_n,
                           token_usage_total, best_trial_id, best_fitness_score, status, stop_reason,
                           created_by, created_at_utc_ms, updated_at_utc_ms
                    FROM t_rsi_campaign WHERE campaign_id = :id
                    """).param("id", campaignId).query(this::mapCampaignRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memCampaigns.get(campaignId);
    }

    public List<AlphaRsiDtos.CampaignRecord> listCampaigns() {
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT campaign_id, campaign_name, profile_id, seed_diagnosis_id, symbol,
                           evolution_level, dataset_role, train_start_utc_ms, train_end_utc_ms,
                           valid_start_utc_ms, valid_end_utc_ms, embargo_sec, dataset_version_sha256, regime_filter,
                           active_mt5_job_id, wfa_folds, harness_policy_json::text,
                           budget_config_json::text, max_generations, current_generation, total_trials_n,
                           token_usage_total, best_trial_id, best_fitness_score, status, stop_reason,
                           created_by, created_at_utc_ms, updated_at_utc_ms
                    FROM t_rsi_campaign ORDER BY updated_at_utc_ms DESC
                    """).query(this::mapCampaignRow).list();
        }
        return memCampaigns.values().stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.CampaignRecord::updatedAtUtcMs).reversed())
                .toList();
    }

    private AlphaRsiDtos.CampaignRecord mapCampaignRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AlphaRsiDtos.CampaignRecord(
                rs.getString("campaign_id"),
                rs.getString("campaign_name"),
                rs.getString("profile_id"),
                rs.getString("seed_diagnosis_id"),
                rs.getString("symbol"),
                rs.getString("evolution_level"),
                rs.getString("dataset_role"),
                rs.getLong("train_start_utc_ms"),
                rs.getLong("train_end_utc_ms"),
                rs.getLong("valid_start_utc_ms"),
                rs.getLong("valid_end_utc_ms"),
                rs.getInt("embargo_sec"),
                rs.getInt("wfa_folds"),
                fromJsonMap(rs.getString("harness_policy_json")),
                fromJsonMap(rs.getString("budget_config_json")),
                rs.getInt("max_generations"),
                rs.getInt("current_generation"),
                rs.getInt("total_trials_n"),
                rs.getLong("token_usage_total"),
                rs.getString("best_trial_id"),
                getNullableDouble(rs, "best_fitness_score"),
                rs.getString("status"),
                rs.getString("stop_reason"),
                rs.getString("created_by"),
                rs.getLong("created_at_utc_ms"),
                rs.getLong("updated_at_utc_ms"),
                rs.getString("dataset_version_sha256"),
                rs.getString("regime_filter"),
                rs.getString("active_mt5_job_id")
        );
    }

    /** Append-only immutable trials ledger (never deletes or overwrites historical trials). */
    public AlphaRsiDtos.TrialRecord appendTrial(AlphaRsiDtos.TrialRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_trial (
                        trial_id, campaign_id, generation, trial_seq_no, parent_trial_id,
                        hypothesis_json, mutation_type, mutation_diff_text, artifact_sha256, artifact_rel_path,
                        guardrail_passed, guardrail_report_json, critic_verdict, critic_reason,
                        compile_passed, compile_retries, mt5_job_id,
                        is_metrics_json, oos_metrics_json, stress_metrics_json, plateau_metrics_json,
                        gates_verdict_json, fitness_score, deflated_penalty, final_verdict,
                        reject_code, reject_detail, llm_trace_sha256, token_usage, duration_ms, created_at_utc_ms
                    ) VALUES (
                        :id, :campaignId, :gen, :seqNo, :parentId,
                        CAST(:hypJson AS jsonb), :mutType, :diffText, :artSha, :artPath,
                        :guardOk, CAST(:guardJson AS jsonb), :criticVerdict, :criticReason,
                        :compileOk, :compileRetries, :mt5JobId,
                        CAST(:isJson AS jsonb), CAST(:oosJson AS jsonb), CAST(:stressJson AS jsonb), CAST(:plateauJson AS jsonb),
                        CAST(:gatesJson AS jsonb), :fitness, :deflated, :finalVerdict,
                        :rejectCode, :rejectDetail, :llmSha, :tokenUsage, :durationMs, :createdAt
                    )
                    """)
                    .param("id", rec.trialId())
                    .param("campaignId", rec.campaignId())
                    .param("gen", rec.generation())
                    .param("seqNo", rec.trialSeqNo())
                    .param("parentId", rec.parentTrialId())
                    .param("hypJson", toJson(rec.hypothesis() != null ? rec.hypothesis() : Map.of()))
                    .param("mutType", rec.mutationType())
                    .param("diffText", rec.mutationDiffText())
                    .param("artSha", rec.artifactSha256())
                    .param("artPath", rec.artifactRelPath())
                    .param("guardOk", rec.guardrailPassed())
                    .param("guardJson", toJson(rec.guardrailReport() != null ? rec.guardrailReport() : Map.of()))
                    .param("criticVerdict", rec.criticVerdict())
                    .param("criticReason", rec.criticReason())
                    .param("compileOk", rec.compilePassed())
                    .param("compileRetries", rec.compileRetries())
                    .param("mt5JobId", rec.mt5JobId())
                    .param("isJson", rec.isMetrics() != null ? toJson(rec.isMetrics()) : null)
                    .param("oosJson", rec.oosMetrics() != null ? toJson(rec.oosMetrics()) : null)
                    .param("stressJson", rec.stressMetrics() != null ? toJson(rec.stressMetrics()) : null)
                    .param("plateauJson", rec.plateauMetrics() != null ? toJson(rec.plateauMetrics()) : null)
                    .param("gatesJson", toJson(rec.gatesVerdict() != null ? rec.gatesVerdict() : Map.of()))
                    .param("fitness", rec.fitnessScore())
                    .param("deflated", rec.deflatedPenalty())
                    .param("finalVerdict", rec.finalVerdict())
                    .param("rejectCode", rec.rejectCode())
                    .param("rejectDetail", rec.rejectDetail())
                    .param("llmSha", rec.llmTraceSha256())
                    .param("tokenUsage", rec.tokenUsage())
                    .param("durationMs", rec.durationMs())
                    .param("createdAt", rec.createdAtUtcMs())
                    .update();
            return rec;
        }
        memTrials.add(rec);
        return rec;
    }

    public void incrementProfileCumulativeTrials(String profileId, long nowMs) {
        if (profileId == null || profileId.isBlank()) return;
        if (jdbc != null) {
            jdbc.sql("""
                    UPDATE t_rsi_ea_profile
                    SET cumulative_trials_n = cumulative_trials_n + 1,
                        updated_at_utc_ms = :nowMs
                    WHERE profile_id = :profileId
                    """)
                    .param("nowMs", nowMs)
                    .param("profileId", profileId)
                    .update();
            return;
        }
        memProfileCumulativeTrials
                .computeIfAbsent(profileId, k -> new java.util.concurrent.atomic.AtomicInteger(0))
                .incrementAndGet();
    }

    public AlphaRsiDtos.TrialRecord findTrialByMt5JobId(String campaignId, String mt5JobId) {
        if (campaignId == null || campaignId.isBlank() || mt5JobId == null || mt5JobId.isBlank()) {
            return null;
        }
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT trial_id, campaign_id, generation, trial_seq_no, parent_trial_id,
                           hypothesis_json::text, mutation_type, mutation_diff_text, artifact_sha256, artifact_rel_path,
                           guardrail_passed, guardrail_report_json::text, critic_verdict, critic_reason,
                           compile_passed, compile_retries, mt5_job_id,
                           is_metrics_json::text, oos_metrics_json::text, stress_metrics_json::text, plateau_metrics_json::text,
                           gates_verdict_json::text, fitness_score, deflated_penalty, final_verdict,
                           reject_code, reject_detail, llm_trace_sha256, token_usage, duration_ms, created_at_utc_ms
                    FROM t_rsi_trial
                    WHERE campaign_id = :campaignId AND mt5_job_id = :mt5JobId
                    ORDER BY trial_seq_no DESC LIMIT 1
                    """)
                    .param("campaignId", campaignId)
                    .param("mt5JobId", mt5JobId)
                    .query(this::mapTrialRow)
                    .list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memTrials.stream()
                .filter(t -> campaignId.equals(t.campaignId()) && mt5JobId.equals(t.mt5JobId()))
                .findFirst()
                .orElse(null);
    }

    public AlphaRsiDtos.TrialRecord getTrial(String trialId) {
        if (trialId == null || trialId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT trial_id, campaign_id, generation, trial_seq_no, parent_trial_id,
                           hypothesis_json::text, mutation_type, mutation_diff_text, artifact_sha256, artifact_rel_path,
                           guardrail_passed, guardrail_report_json::text, critic_verdict, critic_reason,
                           compile_passed, compile_retries, mt5_job_id,
                           is_metrics_json::text, oos_metrics_json::text, stress_metrics_json::text, plateau_metrics_json::text,
                           gates_verdict_json::text, fitness_score, deflated_penalty, final_verdict,
                           reject_code, reject_detail, llm_trace_sha256, token_usage, duration_ms, created_at_utc_ms
                    FROM t_rsi_trial WHERE trial_id = :trialId
                    """).param("trialId", trialId).query(this::mapTrialRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memTrials.stream().filter(t -> trialId.equals(t.trialId())).findFirst().orElse(null);
    }

    public List<AlphaRsiDtos.TrialRecord> listTrials(String campaignId) {
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT trial_id, campaign_id, generation, trial_seq_no, parent_trial_id,
                           hypothesis_json::text, mutation_type, mutation_diff_text, artifact_sha256, artifact_rel_path,
                           guardrail_passed, guardrail_report_json::text, critic_verdict, critic_reason,
                           compile_passed, compile_retries, mt5_job_id,
                           is_metrics_json::text, oos_metrics_json::text, stress_metrics_json::text, plateau_metrics_json::text,
                           gates_verdict_json::text, fitness_score, deflated_penalty, final_verdict,
                           reject_code, reject_detail, llm_trace_sha256, token_usage, duration_ms, created_at_utc_ms
                    FROM t_rsi_trial WHERE campaign_id = :campaignId ORDER BY trial_seq_no DESC
                    """).param("campaignId", campaignId).query(this::mapTrialRow).list();
        }
        return memTrials.stream()
                .filter(t -> campaignId.equals(t.campaignId()))
                .sorted(Comparator.comparingInt(AlphaRsiDtos.TrialRecord::trialSeqNo).reversed())
                .toList();
    }

    private AlphaRsiDtos.TrialRecord mapTrialRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AlphaRsiDtos.TrialRecord(
                rs.getString("trial_id"),
                rs.getString("campaign_id"),
                rs.getInt("generation"),
                rs.getInt("trial_seq_no"),
                rs.getString("parent_trial_id"),
                fromJsonMap(rs.getString("hypothesis_json")),
                rs.getString("mutation_type"),
                rs.getString("mutation_diff_text"),
                rs.getString("artifact_sha256"),
                rs.getString("artifact_rel_path"),
                rs.getBoolean("guardrail_passed"),
                fromJsonMap(rs.getString("guardrail_report_json")),
                rs.getString("critic_verdict"),
                rs.getString("critic_reason"),
                rs.getObject("compile_passed") != null ? rs.getBoolean("compile_passed") : null,
                rs.getInt("compile_retries"),
                rs.getString("mt5_job_id"),
                fromJsonMap(rs.getString("is_metrics_json")),
                fromJsonMap(rs.getString("oos_metrics_json")),
                fromJsonMap(rs.getString("stress_metrics_json")),
                fromJsonMap(rs.getString("plateau_metrics_json")),
                fromJsonMap(rs.getString("gates_verdict_json")),
                getNullableDouble(rs, "fitness_score"),
                getNullableDouble(rs, "deflated_penalty"),
                rs.getString("final_verdict"),
                rs.getString("reject_code"),
                rs.getString("reject_detail"),
                rs.getString("llm_trace_sha256"),
                rs.getInt("token_usage"),
                rs.getLong("duration_ms"),
                rs.getLong("created_at_utc_ms")
        );
    }

    public int countProfileCumulativeTrials(String profileId) {
        if (profileId == null || profileId.isBlank()) return 0;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT cumulative_trials_n
                    FROM t_rsi_ea_profile
                    WHERE profile_id = :profileId
                    """).param("profileId", profileId).query(Integer.class).list();
            return rows.isEmpty() || rows.get(0) == null ? 0 : rows.get(0);
        }
        var counter = memProfileCumulativeTrials.get(profileId);
        return counter != null ? counter.get() : 0;
    }

    public AlphaRsiDtos.EvolutionMemoryRecord appendMemory(AlphaRsiDtos.EvolutionMemoryRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_evolution_memory (
                        memory_id, campaign_id, trial_id, symbol, lesson_type,
                        factor_tags_json, summary_text, actionable_rule, confidence, created_at_utc_ms
                    ) VALUES (
                        :id, :campaignId, :trialId, :symbol, :lessonType,
                        CAST(:tagsJson AS jsonb), :summary, :rule, :confidence, :createdAt
                    )
                    """)
                    .param("id", rec.memoryId())
                    .param("campaignId", rec.campaignId())
                    .param("trialId", rec.trialId())
                    .param("symbol", rec.symbol())
                    .param("lessonType", rec.lessonType())
                    .param("tagsJson", toJson(rec.factorTags() != null ? rec.factorTags() : List.of()))
                    .param("summary", rec.summaryText())
                    .param("rule", rec.actionableRule())
                    .param("confidence", rec.confidence())
                    .param("createdAt", rec.createdAtUtcMs())
                    .update();
            return rec;
        }
        memMemories.add(0, rec);
        return rec;
    }

    public List<AlphaRsiDtos.EvolutionMemoryRecord> listMemories(String campaignId, int limit) {
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT memory_id, campaign_id, trial_id, symbol, lesson_type,
                           factor_tags_json::text, summary_text, actionable_rule, confidence, created_at_utc_ms
                    FROM t_rsi_evolution_memory
                    WHERE campaign_id = :campaignId
                    ORDER BY created_at_utc_ms DESC LIMIT :limit
                    """).param("campaignId", campaignId).param("limit", limit)
                    .query((rs, rowNum) -> new AlphaRsiDtos.EvolutionMemoryRecord(
                            rs.getString("memory_id"),
                            rs.getString("campaign_id"),
                            rs.getString("trial_id"),
                            rs.getString("symbol"),
                            rs.getString("lesson_type"),
                            fromJsonStringList(rs.getString("factor_tags_json")),
                            rs.getString("summary_text"),
                            rs.getString("actionable_rule"),
                            rs.getDouble("confidence"),
                            rs.getLong("created_at_utc_ms")
                    )).list();
        }
        return memMemories.stream()
                .filter(m -> campaignId.equals(m.campaignId()))
                .limit(limit)
                .toList();
    }

    public AlphaRsiDtos.HoldoutSlotRecord insertHoldoutSlot(AlphaRsiDtos.HoldoutSlotRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_holdout_slot (
                        holdout_slot_id, symbol, window_start_utc_ms, window_end_utc_ms,
                        dataset_sha256, status, consumed_by_promotion_id, consumed_at_utc_ms, created_at_utc_ms
                    ) VALUES (
                        :id, :symbol, :winStart, :winEnd,
                        :sha, :status, :consumedBy, :consumedAt, :createdAt
                    )
                    """)
                    .param("id", rec.holdoutSlotId())
                    .param("symbol", rec.symbol())
                    .param("winStart", rec.windowStartUtcMs())
                    .param("winEnd", rec.windowEndUtcMs())
                    .param("sha", rec.datasetSha256())
                    .param("status", rec.status())
                    .param("consumedBy", rec.consumedByPromotionId())
                    .param("consumedAt", rec.consumedAtUtcMs())
                    .param("createdAt", rec.createdAtUtcMs())
                    .update();
            return rec;
        }
        boolean duplicate = memHoldoutSlots.values().stream().anyMatch(existing ->
                existing.symbol().equalsIgnoreCase(rec.symbol())
                        && existing.windowStartUtcMs() == rec.windowStartUtcMs()
                        && existing.windowEndUtcMs() == rec.windowEndUtcMs()
                        && existing.datasetSha256().equalsIgnoreCase(rec.datasetSha256()));
        if (duplicate) {
            throw new BizException(ErrorCode.CONFLICT,
                    "已存在相同品种、时间窗与数据集哈希的 HOLDOUT 封存槽位，禁止重复登记。");
        }
        memHoldoutSlots.put(rec.holdoutSlotId(), rec);
        return rec;
    }

    public AlphaRsiDtos.HoldoutSlotRecord getHoldoutSlot(String slotId) {
        if (slotId == null || slotId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT holdout_slot_id, symbol, window_start_utc_ms, window_end_utc_ms,
                           dataset_sha256, status, consumed_by_promotion_id, consumed_at_utc_ms, created_at_utc_ms
                    FROM t_rsi_holdout_slot WHERE holdout_slot_id = :id
                    """).param("id", slotId).query((rs, rowNum) -> new AlphaRsiDtos.HoldoutSlotRecord(
                    rs.getString("holdout_slot_id"),
                    rs.getString("symbol"),
                    rs.getLong("window_start_utc_ms"),
                    rs.getLong("window_end_utc_ms"),
                    rs.getString("dataset_sha256"),
                    rs.getString("status"),
                    rs.getString("consumed_by_promotion_id"),
                    rs.getObject("consumed_at_utc_ms") != null ? rs.getLong("consumed_at_utc_ms") : null,
                    rs.getLong("created_at_utc_ms")
            )).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memHoldoutSlots.get(slotId);
    }

    public List<AlphaRsiDtos.HoldoutSlotRecord> listHoldoutSlots(String symbol) {
        if (jdbc != null) {
            boolean filterSym = symbol != null && !symbol.isBlank() && !"ALL".equalsIgnoreCase(symbol);
            String sql = filterSym
                    ? """
                      SELECT holdout_slot_id, symbol, window_start_utc_ms, window_end_utc_ms,
                             dataset_sha256, status, consumed_by_promotion_id, consumed_at_utc_ms, created_at_utc_ms
                      FROM t_rsi_holdout_slot WHERE symbol = :symbol ORDER BY created_at_utc_ms DESC
                      """
                    : """
                      SELECT holdout_slot_id, symbol, window_start_utc_ms, window_end_utc_ms,
                             dataset_sha256, status, consumed_by_promotion_id, consumed_at_utc_ms, created_at_utc_ms
                      FROM t_rsi_holdout_slot ORDER BY created_at_utc_ms DESC
                      """;
            var stmt = jdbc.sql(sql);
            if (filterSym) stmt = stmt.param("symbol", symbol.trim().toUpperCase());
            return stmt.query((rs, rowNum) -> new AlphaRsiDtos.HoldoutSlotRecord(
                    rs.getString("holdout_slot_id"),
                    rs.getString("symbol"),
                    rs.getLong("window_start_utc_ms"),
                    rs.getLong("window_end_utc_ms"),
                    rs.getString("dataset_sha256"),
                    rs.getString("status"),
                    rs.getString("consumed_by_promotion_id"),
                    rs.getObject("consumed_at_utc_ms") != null ? rs.getLong("consumed_at_utc_ms") : null,
                    rs.getLong("created_at_utc_ms")
            )).list();
        }
        return memHoldoutSlots.values().stream()
                .filter(s -> symbol == null || symbol.isBlank() || "ALL".equalsIgnoreCase(symbol) || symbol.equalsIgnoreCase(s.symbol()))
                .sorted(Comparator.comparingLong(AlphaRsiDtos.HoldoutSlotRecord::createdAtUtcMs).reversed())
                .toList();
    }

    public AlphaRsiDtos.HoldoutSlotRecord consumeHoldoutSlot(String slotId, String promotionId, long nowMs) {
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    UPDATE t_rsi_holdout_slot
                    SET status = 'CONSUMED',
                        consumed_by_promotion_id = :promotionId,
                        consumed_at_utc_ms = :nowMs
                    WHERE holdout_slot_id = :slotId
                      AND status = 'AVAILABLE'
                    RETURNING holdout_slot_id, symbol, window_start_utc_ms, window_end_utc_ms,
                              dataset_sha256, status, consumed_by_promotion_id, consumed_at_utc_ms, created_at_utc_ms
                    """)
                    .param("promotionId", promotionId)
                    .param("nowMs", nowMs)
                    .param("slotId", slotId)
                    .query((rs, rowNum) -> new AlphaRsiDtos.HoldoutSlotRecord(
                            rs.getString("holdout_slot_id"),
                            rs.getString("symbol"),
                            rs.getLong("window_start_utc_ms"),
                            rs.getLong("window_end_utc_ms"),
                            rs.getString("dataset_sha256"),
                            rs.getString("status"),
                            rs.getString("consumed_by_promotion_id"),
                            rs.getObject("consumed_at_utc_ms") != null ? rs.getLong("consumed_at_utc_ms") : null,
                            rs.getLong("created_at_utc_ms")
                    )).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        synchronized (memHoldoutSlots) {
            AlphaRsiDtos.HoldoutSlotRecord cur = memHoldoutSlots.get(slotId);
            if (cur == null || !"AVAILABLE".equals(cur.status())) return null;
            AlphaRsiDtos.HoldoutSlotRecord consumed = new AlphaRsiDtos.HoldoutSlotRecord(
                    cur.holdoutSlotId(), cur.symbol(), cur.windowStartUtcMs(), cur.windowEndUtcMs(),
                    cur.datasetSha256(), "CONSUMED", promotionId, nowMs, cur.createdAtUtcMs()
            );
            memHoldoutSlots.put(slotId, consumed);
            return consumed;
        }
    }

    public AlphaRsiDtos.DriftSnapshotRecord insertDriftSnapshot(AlphaRsiDtos.DriftSnapshotRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_drift_snapshot (
                        drift_id, promotion_id, account_id, run_mode, window_trades,
                        psi_score, cusum_stat, live_expectancy_r, oos_baseline_expectancy_r,
                        slippage_overrun_ratio, drift_state, evaluated_at_utc_ms
                    ) VALUES (
                        :id, :promotionId, :accountId, :runMode, :windowTrades,
                        :psi, :cusum, :liveExp, :oosBase, :slipRatio, :state, :evalAt
                    )
                    """)
                    .param("id", rec.driftId())
                    .param("promotionId", rec.promotionId())
                    .param("accountId", rec.accountId())
                    .param("runMode", rec.runMode())
                    .param("windowTrades", rec.windowTrades())
                    .param("psi", rec.psiScore())
                    .param("cusum", rec.cusumStat())
                    .param("liveExp", rec.liveExpectancyR())
                    .param("oosBase", rec.oosBaselineExpectancyR())
                    .param("slipRatio", rec.slippageOverrunRatio())
                    .param("state", rec.driftState())
                    .param("evalAt", rec.evaluatedAtUtcMs())
                    .update();
            return rec;
        }
        memDriftSnapshots.add(0, rec);
        return rec;
    }

    public List<AlphaRsiDtos.DriftSnapshotRecord> listDriftSnapshots(String promotionId, int limit) {
        if (jdbc != null) {
            boolean filterPromo = promotionId != null && !promotionId.isBlank();
            String sql = filterPromo
                    ? """
                      SELECT drift_id, promotion_id, account_id, run_mode, window_trades,
                             psi_score, cusum_stat, live_expectancy_r, oos_baseline_expectancy_r,
                             slippage_overrun_ratio, drift_state, evaluated_at_utc_ms
                      FROM t_rsi_drift_snapshot
                      WHERE promotion_id = :promotionId
                      ORDER BY evaluated_at_utc_ms DESC LIMIT :limit
                      """
                    : """
                      SELECT drift_id, promotion_id, account_id, run_mode, window_trades,
                             psi_score, cusum_stat, live_expectancy_r, oos_baseline_expectancy_r,
                             slippage_overrun_ratio, drift_state, evaluated_at_utc_ms
                      FROM t_rsi_drift_snapshot
                      ORDER BY evaluated_at_utc_ms DESC LIMIT :limit
                      """;
            var stmt = jdbc.sql(sql).param("limit", limit);
            if (filterPromo) stmt = stmt.param("promotionId", promotionId.trim());
            return stmt.query((rs, rowNum) -> new AlphaRsiDtos.DriftSnapshotRecord(
                    rs.getString("drift_id"),
                    rs.getString("promotion_id"),
                    rs.getString("account_id"),
                    rs.getString("run_mode"),
                    rs.getInt("window_trades"),
                    rs.getDouble("psi_score"),
                    rs.getDouble("cusum_stat"),
                    rs.getDouble("live_expectancy_r"),
                    rs.getDouble("oos_baseline_expectancy_r"),
                    rs.getDouble("slippage_overrun_ratio"),
                    rs.getString("drift_state"),
                    rs.getLong("evaluated_at_utc_ms")
            )).list();
        }
        return memDriftSnapshots.stream()
                .filter(d -> promotionId == null || promotionId.isBlank() || promotionId.equals(d.promotionId()))
                .limit(limit)
                .toList();
    }

    public AlphaRsiDtos.CandidatePromotionRecord upsertPromotion(AlphaRsiDtos.CandidatePromotionRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_candidate_promotion (
                        promotion_id, trial_id, profile_id, symbol, stage,
                        holdout_slot_id, holdout_prereg_id, holdout_pass, holdout_summary_json,
                        demo_account_id, demo_start_utc_ms, demo_trades_count,
                        export_bundle_sha256, export_manifest_json, reviewer_note, approved_by, approved_at_utc_ms,
                        created_at_utc_ms, updated_at_utc_ms
                    ) VALUES (
                        :id, :trialId, :profileId, :symbol, :stage,
                        :holdoutSlotId, :preregId, :holdoutPass, CAST(:holdoutSummary AS jsonb),
                        :demoAccount, :demoStart, :demoTrades,
                        :exportSha, CAST(:exportManifest AS jsonb), :note, :approvedBy, :approvedAt,
                        :createdAt, :updatedAt
                    ) ON CONFLICT (promotion_id) DO UPDATE SET
                        stage = EXCLUDED.stage,
                        holdout_slot_id = EXCLUDED.holdout_slot_id,
                        holdout_prereg_id = EXCLUDED.holdout_prereg_id,
                        holdout_pass = EXCLUDED.holdout_pass,
                        holdout_summary_json = EXCLUDED.holdout_summary_json,
                        demo_account_id = EXCLUDED.demo_account_id,
                        demo_start_utc_ms = EXCLUDED.demo_start_utc_ms,
                        demo_trades_count = EXCLUDED.demo_trades_count,
                        export_bundle_sha256 = EXCLUDED.export_bundle_sha256,
                        export_manifest_json = EXCLUDED.export_manifest_json,
                        reviewer_note = EXCLUDED.reviewer_note,
                        approved_by = EXCLUDED.approved_by,
                        approved_at_utc_ms = EXCLUDED.approved_at_utc_ms,
                        updated_at_utc_ms = EXCLUDED.updated_at_utc_ms
                    """)
                    .param("id", rec.promotionId())
                    .param("trialId", rec.trialId())
                    .param("profileId", rec.profileId())
                    .param("symbol", rec.symbol())
                    .param("stage", rec.stage())
                    .param("holdoutSlotId", rec.holdoutSlotId())
                    .param("preregId", rec.holdoutPreregId())
                    .param("holdoutPass", rec.holdoutPass())
                    .param("holdoutSummary", rec.holdoutSummary() != null ? toJson(rec.holdoutSummary()) : null)
                    .param("demoAccount", rec.demoAccountId())
                    .param("demoStart", rec.demoStartUtcMs())
                    .param("demoTrades", rec.demoTradesCount())
                    .param("exportSha", rec.exportBundleSha256())
                    .param("exportManifest", rec.exportManifestJson())
                    .param("note", rec.reviewerNote())
                    .param("approvedBy", rec.approvedBy())
                    .param("approvedAt", rec.approvedAtUtcMs())
                    .param("createdAt", rec.createdAtUtcMs())
                    .param("updatedAt", rec.updatedAtUtcMs())
                    .update();
            return rec;
        }
        memPromotions.put(rec.promotionId(), rec);
        return rec;
    }

    public AlphaRsiDtos.CandidatePromotionRecord findPromotionByTrialId(String trialId) {
        if (trialId == null || trialId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT promotion_id, trial_id, profile_id, symbol, stage,
                           holdout_slot_id, holdout_prereg_id, holdout_pass, holdout_summary_json::text,
                           demo_account_id, demo_start_utc_ms, demo_trades_count,
                           export_bundle_sha256, export_manifest_json::text, reviewer_note, approved_by, approved_at_utc_ms,
                           created_at_utc_ms, updated_at_utc_ms
                    FROM t_rsi_candidate_promotion WHERE trial_id = :trialId LIMIT 1
                    """).param("trialId", trialId).query(this::mapPromotionRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memPromotions.values().stream()
                .filter(p -> trialId.equals(p.trialId()))
                .findFirst()
                .orElse(null);
    }

    public AlphaRsiDtos.CandidatePromotionRecord getPromotion(String promotionId) {
        if (promotionId == null || promotionId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT promotion_id, trial_id, profile_id, symbol, stage,
                           holdout_slot_id, holdout_prereg_id, holdout_pass, holdout_summary_json::text,
                           demo_account_id, demo_start_utc_ms, demo_trades_count,
                           export_bundle_sha256, export_manifest_json::text, reviewer_note, approved_by, approved_at_utc_ms,
                           created_at_utc_ms, updated_at_utc_ms
                    FROM t_rsi_candidate_promotion WHERE promotion_id = :id
                    """).param("id", promotionId).query(this::mapPromotionRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memPromotions.get(promotionId);
    }

    public List<AlphaRsiDtos.CandidatePromotionRecord> listPromotions() {
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT promotion_id, trial_id, profile_id, symbol, stage,
                           holdout_slot_id, holdout_prereg_id, holdout_pass, holdout_summary_json::text,
                           demo_account_id, demo_start_utc_ms, demo_trades_count,
                           export_bundle_sha256, export_manifest_json::text, reviewer_note, approved_by, approved_at_utc_ms,
                           created_at_utc_ms, updated_at_utc_ms
                    FROM t_rsi_candidate_promotion ORDER BY updated_at_utc_ms DESC
                    """).query(this::mapPromotionRow).list();
        }
        return memPromotions.values().stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.CandidatePromotionRecord::updatedAtUtcMs).reversed())
                .toList();
    }

    private AlphaRsiDtos.CandidatePromotionRecord mapPromotionRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AlphaRsiDtos.CandidatePromotionRecord(
                rs.getString("promotion_id"),
                rs.getString("trial_id"),
                rs.getString("profile_id"),
                rs.getString("symbol"),
                rs.getString("stage"),
                rs.getString("holdout_prereg_id"),
                rs.getObject("holdout_pass") != null ? rs.getBoolean("holdout_pass") : null,
                fromJsonMap(rs.getString("holdout_summary_json")),
                rs.getString("demo_account_id"),
                rs.getObject("demo_start_utc_ms") != null ? rs.getLong("demo_start_utc_ms") : null,
                rs.getInt("demo_trades_count"),
                rs.getString("export_bundle_sha256"),
                rs.getString("reviewer_note"),
                rs.getString("approved_by"),
                rs.getObject("approved_at_utc_ms") != null ? rs.getLong("approved_at_utc_ms") : null,
                rs.getLong("created_at_utc_ms"),
                rs.getLong("updated_at_utc_ms"),
                rs.getString("holdout_slot_id"),
                rs.getString("export_manifest_json")
        );
    }

    private static Double getNullableDouble(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        Object v = rs.getObject(col);
        return v == null ? null : ((Number) v).doubleValue();
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> fromJsonMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private List<Map<String, Object>> fromJsonList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<String> fromJsonStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }
}
