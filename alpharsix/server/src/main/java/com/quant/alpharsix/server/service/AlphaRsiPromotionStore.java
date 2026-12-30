package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Cohesive persistence collaborator for candidate promotion, single-use HOLDOUT slots,
 * and live/demo drift radar snapshots.
 */
final class AlphaRsiPromotionStore {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final Map<String, AlphaRsiDtos.CandidatePromotionRecord> memPromotions = new ConcurrentHashMap<>();
    private final Map<String, AlphaRsiDtos.HoldoutSlotRecord> memHoldoutSlots = new ConcurrentHashMap<>();
    private final List<AlphaRsiDtos.DriftSnapshotRecord> memDriftSnapshots = new CopyOnWriteArrayList<>();

    AlphaRsiPromotionStore(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    int countPendingApprovals() {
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

    AlphaRsiDtos.HoldoutSlotRecord insertHoldoutSlot(AlphaRsiDtos.HoldoutSlotRecord rec) {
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

    AlphaRsiDtos.HoldoutSlotRecord getHoldoutSlot(String slotId) {
        if (slotId == null || slotId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT holdout_slot_id, symbol, window_start_utc_ms, window_end_utc_ms,
                           dataset_sha256, status, consumed_by_promotion_id, consumed_at_utc_ms, created_at_utc_ms
                    FROM t_rsi_holdout_slot WHERE holdout_slot_id = :id
                    """).param("id", slotId).query(this::mapHoldoutRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memHoldoutSlots.get(slotId);
    }

    List<AlphaRsiDtos.HoldoutSlotRecord> listHoldoutSlots(String symbol) {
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
            return stmt.query(this::mapHoldoutRow).list();
        }
        return memHoldoutSlots.values().stream()
                .filter(s -> symbol == null || symbol.isBlank() || "ALL".equalsIgnoreCase(symbol) || symbol.equalsIgnoreCase(s.symbol()))
                .sorted(Comparator.comparingLong(AlphaRsiDtos.HoldoutSlotRecord::createdAtUtcMs).reversed())
                .toList();
    }

    AlphaRsiDtos.HoldoutSlotRecord consumeHoldoutSlot(String slotId, String promotionId, long nowMs) {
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
                    .query(this::mapHoldoutRow).list();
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

    AlphaRsiDtos.DriftSnapshotRecord insertDriftSnapshot(AlphaRsiDtos.DriftSnapshotRecord rec) {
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

    List<AlphaRsiDtos.DriftSnapshotRecord> listDriftSnapshots(String promotionId, int limit) {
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

    AlphaRsiDtos.CandidatePromotionRecord upsertPromotion(AlphaRsiDtos.CandidatePromotionRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_candidate_promotion (
                        promotion_id, trial_id, profile_id, symbol, stage,
                        holdout_slot_id, holdout_prereg_id, holdout_pass, holdout_summary_json,
                        demo_account_id, demo_start_utc_ms, demo_trades_count,
                        export_bundle_sha256, export_manifest_json, reviewer_note, approved_by, approved_at_utc_ms,
                        created_at_utc_ms, updated_at_utc_ms, strategy_version_id
                    ) VALUES (
                        :id, :trialId, :profileId, :symbol, :stage,
                        :holdoutSlotId, :preregId, :holdoutPass, CAST(:holdoutSummary AS jsonb),
                        :demoAccount, :demoStart, :demoTrades,
                        :exportSha, CAST(:exportManifest AS jsonb), :note, :approvedBy, :approvedAt,
                        :createdAt, :updatedAt, :strategyVersionId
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
                        updated_at_utc_ms = EXCLUDED.updated_at_utc_ms,
                        strategy_version_id = COALESCE(t_rsi_candidate_promotion.strategy_version_id, EXCLUDED.strategy_version_id)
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
                    .param("strategyVersionId", rec.strategyVersionId())
                    .update();
            return rec;
        }
        memPromotions.put(rec.promotionId(), rec);
        return rec;
    }

    AlphaRsiDtos.CandidatePromotionRecord findPromotionByTrialId(String trialId) {
        if (trialId == null || trialId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT promotion_id, trial_id, profile_id, symbol, stage,
                           holdout_slot_id, holdout_prereg_id, holdout_pass, holdout_summary_json::text,
                           demo_account_id, demo_start_utc_ms, demo_trades_count,
                           export_bundle_sha256, export_manifest_json::text, reviewer_note, approved_by, approved_at_utc_ms,
                           created_at_utc_ms, updated_at_utc_ms, strategy_version_id
                    FROM t_rsi_candidate_promotion WHERE trial_id = :trialId LIMIT 1
                    """).param("trialId", trialId).query(this::mapPromotionRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memPromotions.values().stream()
                .filter(p -> trialId.equals(p.trialId()))
                .findFirst()
                .orElse(null);
    }

    AlphaRsiDtos.CandidatePromotionRecord getPromotion(String promotionId) {
        if (promotionId == null || promotionId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT promotion_id, trial_id, profile_id, symbol, stage,
                           holdout_slot_id, holdout_prereg_id, holdout_pass, holdout_summary_json::text,
                           demo_account_id, demo_start_utc_ms, demo_trades_count,
                           export_bundle_sha256, export_manifest_json::text, reviewer_note, approved_by, approved_at_utc_ms,
                           created_at_utc_ms, updated_at_utc_ms, strategy_version_id
                    FROM t_rsi_candidate_promotion WHERE promotion_id = :id
                    """).param("id", promotionId).query(this::mapPromotionRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memPromotions.get(promotionId);
    }

    List<AlphaRsiDtos.CandidatePromotionRecord> listPromotions() {
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT promotion_id, trial_id, profile_id, symbol, stage,
                           holdout_slot_id, holdout_prereg_id, holdout_pass, holdout_summary_json::text,
                           demo_account_id, demo_start_utc_ms, demo_trades_count,
                           export_bundle_sha256, export_manifest_json::text, reviewer_note, approved_by, approved_at_utc_ms,
                           created_at_utc_ms, updated_at_utc_ms, strategy_version_id
                    FROM t_rsi_candidate_promotion ORDER BY updated_at_utc_ms DESC
                    """).query(this::mapPromotionRow).list();
        }
        return memPromotions.values().stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.CandidatePromotionRecord::updatedAtUtcMs).reversed())
                .toList();
    }

    private AlphaRsiDtos.HoldoutSlotRecord mapHoldoutRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AlphaRsiDtos.HoldoutSlotRecord(
                rs.getString("holdout_slot_id"),
                rs.getString("symbol"),
                rs.getLong("window_start_utc_ms"),
                rs.getLong("window_end_utc_ms"),
                rs.getString("dataset_sha256"),
                rs.getString("status"),
                rs.getString("consumed_by_promotion_id"),
                rs.getObject("consumed_at_utc_ms") != null ? rs.getLong("consumed_at_utc_ms") : null,
                rs.getLong("created_at_utc_ms")
        );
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
                rs.getString("export_manifest_json"),
                rs.getString("strategy_version_id")
        );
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
