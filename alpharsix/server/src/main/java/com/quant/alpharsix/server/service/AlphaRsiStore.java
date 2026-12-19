package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Persistence facade for α-Rsi: uses PostgreSQL (V7 tables) when enabled,
 * with a clean in-memory fallback when ALPHARSIX_DB_ENABLED=false.
 */
@Component
public class AlphaRsiStore {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();

    // In-memory fallback stores (used when PostgreSQL is disabled)
    private final Map<String, AlphaRsiDtos.SnapshotRecord> memSnapshots = new ConcurrentHashMap<>();
    private final Map<String, AlphaRsiDtos.EaProfileRecord> memProfiles = new ConcurrentHashMap<>();
    private final List<AlphaRsiDtos.DiagnosisRecord> memDiagnoses = new CopyOnWriteArrayList<>();

    public AlphaRsiStore(ObjectProvider<JdbcClient> jdbcProvider) {
        this.jdbc = jdbcProvider.getIfAvailable();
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

    public int[] insertSnapshots(List<AlphaRsiDtos.SnapshotRecord> records, long nowMs) {
        int inserted = 0;
        int skipped = 0;
        if (jdbc != null) {
            for (AlphaRsiDtos.SnapshotRecord s : records) {
                int updated = jdbc.sql("""
                        INSERT INTO t_rsi_feature_snapshot (
                            schema_version, run_mode, dataset_role, source_ref_id, profile_id, signal_uid,
                            deal_ticket, magic_number, symbol, direction, signal_action,
                            open_time_utc_ms, close_time_utc_ms, session_bucket, hour_utc, weekday_utc,
                            atr_m1_pips, atr_m5_pips, atr_pct_rank_60m, move_5s_atr_ratio, move_30s_atr_ratio,
                            spread_atr_ratio, spread_pips, dist_ema20_atr, tick_rate_zscore_30s, regime_state,
                            expected_slippage_pips, net_profit_usd, r_multiple, mfe_atr, mae_atr,
                            hold_duration_sec, extra_features_json, ingested_at_utc_ms
                        ) VALUES (
                            :schemaVersion, :runMode, :datasetRole, :sourceRefId, :profileId, :signalUid,
                            :dealTicket, :magicNumber, :symbol, :direction, :signalAction,
                            :openTimeUtcMs, :closeTimeUtcMs, :sessionBucket, :hourUtc, :weekdayUtc,
                            :atrM1Pips, :atrM5Pips, :atrPctRank60m, :move5sAtrRatio, :move30sAtrRatio,
                            :spreadAtrRatio, :spreadPips, :distEma20Atr, :tickRateZscore30s, :regimeState,
                            :expectedSlippagePips, :netProfitUsd, :rMultiple, :mfeAtr, :maeAtr,
                            :holdDurationSec, CAST(:extraJson AS jsonb), :ingestedAt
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
                        .param("extraJson", toJson(s.extraFeatures() != null ? s.extraFeatures() : Map.of()))
                        .param("ingestedAt", nowMs)
                        .update();
                if (updated > 0) inserted++;
                else skipped++;
            }
            return new int[]{inserted, skipped};
        }

        for (AlphaRsiDtos.SnapshotRecord s : records) {
            String key = s.runMode() + "|" + s.sourceRefId() + "|" + s.signalUid();
            if (memSnapshots.putIfAbsent(key, s) == null) inserted++;
            else skipped++;
        }
        return new int[]{inserted, skipped};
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
                           hold_duration_sec, extra_features_json::text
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
        memDiagnoses.add(0, rec);
        if (memDiagnoses.size() > 50) {
            memDiagnoses.remove(memDiagnoses.size() - 1);
        }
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
