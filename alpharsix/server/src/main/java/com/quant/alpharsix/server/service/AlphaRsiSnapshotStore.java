package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Cohesive persistence collaborator for feature snapshots ({@code t_rsi_feature_snapshot}).
 * Uses chunked multi-row batch inserts in PostgreSQL mode to avoid N-roundtrip overhead.
 */
final class AlphaRsiSnapshotStore {

    private static final int BATCH_CHUNK_SIZE = 200;

    private static final String INSERT_PREFIX = """
            INSERT INTO t_rsi_feature_snapshot (
                schema_version, run_mode, dataset_role, source_ref_id, profile_id, signal_uid,
                deal_ticket, magic_number, symbol, direction, signal_action,
                open_time_utc_ms, close_time_utc_ms, session_bucket, hour_utc, weekday_utc,
                atr_m1_pips, atr_m5_pips, atr_pct_rank_60m, move_5s_atr_ratio, move_30s_atr_ratio,
                spread_atr_ratio, spread_pips, dist_ema20_atr, tick_rate_zscore_30s, regime_state,
                expected_slippage_pips, net_profit_usd, r_multiple, mfe_atr, mae_atr,
                hold_duration_sec, mins_to_high_impact_event, mins_since_high_impact_event,
                shadow_r_multiple, shadow_mfe_atr, shadow_mae_atr, extra_features_json, ingested_at_utc_ms
            ) VALUES 
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final Map<String, AlphaRsiDtos.SnapshotRecord> memSnapshots = new ConcurrentHashMap<>();

    AlphaRsiSnapshotStore(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    int countSnapshots() {
        if (jdbc != null) {
            Integer cnt = jdbc.sql("SELECT COUNT(*) FROM t_rsi_feature_snapshot").query(Integer.class).single();
            return cnt != null ? cnt : 0;
        }
        return memSnapshots.size();
    }

    int[] insertSnapshots(
            List<AlphaRsiDtos.SnapshotRecord> records,
            long nowMs,
            java.util.function.Function<Supplier<int[]>, int[]> txRunner) {
        if (records == null || records.isEmpty()) {
            return new int[]{0, 0};
        }
        if (jdbc != null) {
            return txRunner.apply(() -> {
                int ins = 0;
                for (int start = 0; start < records.size(); start += BATCH_CHUNK_SIZE) {
                    List<AlphaRsiDtos.SnapshotRecord> chunk =
                            records.subList(start, Math.min(records.size(), start + BATCH_CHUNK_SIZE));
                    ins += insertChunkPg(chunk, nowMs);
                }
                return new int[]{ins, Math.max(0, records.size() - ins)};
            });
        }

        int inserted = 0;
        int skipped = 0;
        for (AlphaRsiDtos.SnapshotRecord s : records) {
            String key = s.runMode() + "|" + s.sourceRefId() + "|" + s.signalUid();
            if (memSnapshots.putIfAbsent(key, s) == null) inserted++;
            else skipped++;
        }
        return new int[]{inserted, skipped};
    }

    private int insertChunkPg(List<AlphaRsiDtos.SnapshotRecord> chunk, long nowMs) {
        StringBuilder sql = new StringBuilder(INSERT_PREFIX);
        List<Object> positionalParams = new ArrayList<>(chunk.size() * 39);
        for (int i = 0; i < chunk.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)");
            AlphaRsiDtos.SnapshotRecord s = chunk.get(i);
            positionalParams.add(s.schemaVersion());
            positionalParams.add(s.runMode());
            positionalParams.add(s.datasetRole());
            positionalParams.add(s.sourceRefId());
            positionalParams.add(s.profileId());
            positionalParams.add(s.signalUid());
            positionalParams.add(s.dealTicket());
            positionalParams.add(s.magicNumber());
            positionalParams.add(s.symbol());
            positionalParams.add(s.direction());
            positionalParams.add(s.signalAction());
            positionalParams.add(s.openTimeUtcMs());
            positionalParams.add(s.closeTimeUtcMs());
            positionalParams.add(s.sessionBucket());
            positionalParams.add(s.hourUtc());
            positionalParams.add(s.weekdayUtc());
            positionalParams.add(s.atrM1Pips());
            positionalParams.add(s.atrM5Pips());
            positionalParams.add(s.atrPctRank60m());
            positionalParams.add(s.move5sAtrRatio());
            positionalParams.add(s.move30sAtrRatio());
            positionalParams.add(s.spreadAtrRatio());
            positionalParams.add(s.spreadPips());
            positionalParams.add(s.distEma20Atr());
            positionalParams.add(s.tickRateZscore30s());
            positionalParams.add(s.regimeState());
            positionalParams.add(s.expectedSlippagePips());
            positionalParams.add(s.netProfitUsd());
            positionalParams.add(s.rMultiple());
            positionalParams.add(s.mfeAtr());
            positionalParams.add(s.maeAtr());
            positionalParams.add(s.holdDurationSec());
            positionalParams.add(s.minsToHighImpactEvent());
            positionalParams.add(s.minsSinceHighImpactEvent());
            positionalParams.add(s.shadowRMultiple());
            positionalParams.add(s.shadowMfeAtr());
            positionalParams.add(s.shadowMaeAtr());
            positionalParams.add(toJson(s.extraFeatures() != null ? s.extraFeatures() : Map.of()));
            positionalParams.add(nowMs);
        }
        sql.append(" ON CONFLICT (run_mode, source_ref_id, signal_uid) DO NOTHING");
        return jdbc.sql(sql.toString()).params(positionalParams).update();
    }

    boolean updateShadowOutcome(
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

    List<AlphaRsiDtos.SnapshotRecord> querySnapshots(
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
}
