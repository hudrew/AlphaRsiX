package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Persistence facade for α-Rsi: uses PostgreSQL (V7–V9 tables) when enabled,
 * with a clean in-memory fallback when ALPHARSIX_DB_ENABLED=false.
 * Delegates snapshot persistence (with chunked batch upsert) to {@link AlphaRsiSnapshotStore}
 * and promotion / HOLDOUT / drift persistence to {@link AlphaRsiPromotionStore}.
 */
@Component
public class AlphaRsiStore {

    private final JdbcClient jdbc;
    private final TransactionOperations tx;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();
    private final AlphaRsiSnapshotStore snapshotStore;
    private final AlphaRsiPromotionStore promotionStore;

    // In-memory fallback stores (used when PostgreSQL is disabled)
    private final Map<String, AlphaRsiDtos.EaProfileRecord> memProfiles = new ConcurrentHashMap<>();
    private final Map<String, AlphaRsiDtos.StrategyVersionRecord> memStrategyVersions = new ConcurrentHashMap<>();
    private final List<AlphaRsiDtos.DiagnosisRecord> memDiagnoses = new CopyOnWriteArrayList<>();
    private final Map<String, AlphaRsiDtos.CampaignRecord> memCampaigns = new ConcurrentHashMap<>();
    private final List<AlphaRsiDtos.TrialRecord> memTrials = new CopyOnWriteArrayList<>();
    private final List<AlphaRsiDtos.EvolutionMemoryRecord> memMemories = new CopyOnWriteArrayList<>();
    private final Map<String, AlphaRsiDtos.PendingDispatchRecord> memPendingDispatches = new ConcurrentHashMap<>();
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> memProfileCumulativeTrials = new ConcurrentHashMap<>();

    public AlphaRsiStore(ObjectProvider<JdbcClient> jdbcProvider) {
        this.jdbc = jdbcProvider.getIfAvailable();
        this.tx = null;
        this.snapshotStore = new AlphaRsiSnapshotStore(this.jdbc, this.mapper);
        this.promotionStore = new AlphaRsiPromotionStore(this.jdbc, this.mapper);
    }

    @Autowired
    public AlphaRsiStore(
            ObjectProvider<JdbcClient> jdbcProvider,
            ObjectProvider<TransactionOperations> txProvider) {
        this.jdbc = jdbcProvider.getIfAvailable();
        this.tx = txProvider.getIfAvailable();
        this.snapshotStore = new AlphaRsiSnapshotStore(this.jdbc, this.mapper);
        this.promotionStore = new AlphaRsiPromotionStore(this.jdbc, this.mapper);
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
        return snapshotStore.countSnapshots();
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
        return promotionStore.countPendingApprovals();
    }

    public AlphaRsiDtos.EaProfileRecord getProfile(String profileId) {
        if (profileId == null || profileId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT profile_id, ea_name, symbol, magic_number, base_mq5_path,
                           core_manifest_sha256, core_files_json::text, evolvable_slots_json::text,
                           param_bounds_json::text, base_set_content, base_set_sha256, status,
                           created_at_utc_ms, updated_at_utc_ms, active_version_id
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
                    rs.getLong("updated_at_utc_ms"),
                    rs.getString("active_version_id")
            )).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memProfiles.get(profileId);
    }

    public int countCampaignsByProfile(String profileId) {
        if (profileId == null || profileId.isBlank()) return 0;
        if (jdbc != null) {
            Integer cnt = jdbc.sql("SELECT COUNT(*) FROM t_rsi_campaign WHERE profile_id = :profileId")
                    .param("profileId", profileId).query(Integer.class).single();
            return cnt != null ? cnt : 0;
        }
        return (int) memCampaigns.values().stream()
                .filter(c -> profileId.equals(c.profileId()))
                .count();
    }

    public AlphaRsiDtos.StrategyVersionRecord findStrategyVersionByFingerprint(String profileId, String contentFingerprint) {
        if (profileId == null || profileId.isBlank() || contentFingerprint == null || contentFingerprint.isBlank()) {
            return null;
        }
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT version_id, profile_id, version_no, parent_version_id, origin_trial_id,
                           ea_name, symbol, magic_number, base_mq5_path, core_manifest_sha256,
                           core_files_json::text, evolvable_slots_json::text, param_bounds_json::text,
                           base_set_content, base_set_sha256, search_space_sha256, manifest_json::text,
                           manifest_sha256, content_fingerprint, change_reason, legacy_unverified, created_at_utc_ms
                    FROM t_rsi_strategy_version
                    WHERE profile_id = :profileId AND content_fingerprint = :fp
                    LIMIT 1
                    """).param("profileId", profileId).param("fp", contentFingerprint)
                    .query(this::mapStrategyVersionRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memStrategyVersions.values().stream()
                .filter(v -> profileId.equals(v.profileId()) && contentFingerprint.equalsIgnoreCase(v.contentFingerprint()))
                .findFirst()
                .orElse(null);
    }

    public AlphaRsiDtos.StrategyVersionRecord getStrategyVersion(String versionId) {
        if (versionId == null || versionId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT version_id, profile_id, version_no, parent_version_id, origin_trial_id,
                           ea_name, symbol, magic_number, base_mq5_path, core_manifest_sha256,
                           core_files_json::text, evolvable_slots_json::text, param_bounds_json::text,
                           base_set_content, base_set_sha256, search_space_sha256, manifest_json::text,
                           manifest_sha256, content_fingerprint, change_reason, legacy_unverified, created_at_utc_ms
                    FROM t_rsi_strategy_version
                    WHERE version_id = :id
                    """).param("id", versionId).query(this::mapStrategyVersionRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memStrategyVersions.get(versionId);
    }

    public List<AlphaRsiDtos.StrategyVersionRecord> listStrategyVersions(String profileId) {
        if (profileId == null || profileId.isBlank()) return List.of();
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT version_id, profile_id, version_no, parent_version_id, origin_trial_id,
                           ea_name, symbol, magic_number, base_mq5_path, core_manifest_sha256,
                           core_files_json::text, evolvable_slots_json::text, param_bounds_json::text,
                           base_set_content, base_set_sha256, search_space_sha256, manifest_json::text,
                           manifest_sha256, content_fingerprint, change_reason, legacy_unverified, created_at_utc_ms
                    FROM t_rsi_strategy_version
                    WHERE profile_id = :profileId
                    ORDER BY version_no DESC
                    """).param("profileId", profileId).query(this::mapStrategyVersionRow).list();
        }
        return memStrategyVersions.values().stream()
                .filter(v -> profileId.equals(v.profileId()))
                .sorted(Comparator.comparingInt(AlphaRsiDtos.StrategyVersionRecord::versionNo).reversed())
                .toList();
    }

    public int nextStrategyVersionNo(String profileId) {
        if (profileId == null || profileId.isBlank()) return 1;
        if (jdbc != null) {
            Integer maxNo = jdbc.sql("""
                    SELECT COALESCE(MAX(version_no), 0)
                    FROM t_rsi_strategy_version
                    WHERE profile_id = :profileId
                    """).param("profileId", profileId).query(Integer.class).single();
            return (maxNo != null ? maxNo : 0) + 1;
        }
        return memStrategyVersions.values().stream()
                .filter(v -> profileId.equals(v.profileId()))
                .mapToInt(AlphaRsiDtos.StrategyVersionRecord::versionNo)
                .max()
                .orElse(0) + 1;
    }

    /**
     * Inserts an immutable strategy version idempotently keyed by (profile_id, content_fingerprint).
     * Never overwrites existing version rows.
     */
    public AlphaRsiDtos.StrategyVersionRecord insertStrategyVersionIdempotent(AlphaRsiDtos.StrategyVersionRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_strategy_version (
                        version_id, profile_id, version_no, parent_version_id, origin_trial_id,
                        ea_name, symbol, magic_number, base_mq5_path, core_manifest_sha256,
                        core_files_json, evolvable_slots_json, param_bounds_json,
                        base_set_content, base_set_sha256, search_space_sha256, manifest_json,
                        manifest_sha256, content_fingerprint, change_reason, legacy_unverified, created_at_utc_ms
                    ) VALUES (
                        :versionId, :profileId, :versionNo, :parentVersionId, :originTrialId,
                        :eaName, :symbol, :magicNumber, :baseMq5Path, :coreSha,
                        CAST(:coreFiles AS jsonb), CAST(:slots AS jsonb), CAST(:bounds AS jsonb),
                        :setContent, :setSha, :searchSpaceSha, CAST(:manifestJson AS jsonb),
                        :manifestSha, :fp, :changeReason, :legacy, :createdAt
                    ) ON CONFLICT (profile_id, content_fingerprint) DO NOTHING
                    """)
                    .param("versionId", rec.versionId())
                    .param("profileId", rec.profileId())
                    .param("versionNo", rec.versionNo())
                    .param("parentVersionId", rec.parentVersionId())
                    .param("originTrialId", rec.originTrialId())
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
                    .param("searchSpaceSha", rec.searchSpaceSha256())
                    .param("manifestJson", toJson(rec.manifest() != null ? rec.manifest() : Map.of()))
                    .param("manifestSha", rec.manifestSha256())
                    .param("fp", rec.contentFingerprint())
                    .param("changeReason", rec.changeReason())
                    .param("legacy", rec.legacyUnverified())
                    .param("createdAt", rec.createdAtUtcMs())
                    .update();
            AlphaRsiDtos.StrategyVersionRecord persisted = findStrategyVersionByFingerprint(rec.profileId(), rec.contentFingerprint());
            return persisted != null ? persisted : rec;
        }
        synchronized (memStrategyVersions) {
            AlphaRsiDtos.StrategyVersionRecord existing = findStrategyVersionByFingerprint(rec.profileId(), rec.contentFingerprint());
            if (existing != null) {
                return existing;
            }
            memStrategyVersions.put(rec.versionId(), rec);
            return rec;
        }
    }

    public void updateProfileActiveVersion(String profileId, String versionId, long nowMs) {
        if (profileId == null || profileId.isBlank()) return;
        if (jdbc != null) {
            jdbc.sql("""
                    UPDATE t_rsi_ea_profile
                    SET active_version_id = :versionId,
                        updated_at_utc_ms = :nowMs
                    WHERE profile_id = :profileId
                    """)
                    .param("versionId", versionId)
                    .param("nowMs", nowMs)
                    .param("profileId", profileId)
                    .update();
            return;
        }
        memProfiles.computeIfPresent(profileId, (k, p) -> new AlphaRsiDtos.EaProfileRecord(
                p.profileId(), p.eaName(), p.symbol(), p.magicNumber(), p.baseMq5Path(),
                p.coreManifestSha256(), p.coreFiles(), p.evolvableSlots(), p.paramBounds(),
                p.baseSetContent(), p.baseSetSha256(), p.status(), p.createdAtUtcMs(), nowMs, versionId));
    }

    private AlphaRsiDtos.StrategyVersionRecord mapStrategyVersionRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AlphaRsiDtos.StrategyVersionRecord(
                rs.getString("version_id"),
                rs.getString("profile_id"),
                rs.getInt("version_no"),
                rs.getString("parent_version_id"),
                rs.getString("origin_trial_id"),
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
                rs.getString("search_space_sha256"),
                fromJsonMap(rs.getString("manifest_json")),
                rs.getString("manifest_sha256"),
                rs.getString("content_fingerprint"),
                rs.getString("change_reason"),
                rs.getBoolean("legacy_unverified"),
                rs.getLong("created_at_utc_ms")
        );
    }

    public int[] insertSnapshots(List<AlphaRsiDtos.SnapshotRecord> records, long nowMs) {
        return snapshotStore.insertSnapshots(records, nowMs, this::inTransaction);
    }

    public boolean updateShadowOutcome(
            String runMode, String sourceRefId, String signalUid,
            double shadowR, double shadowMfeAtr, double shadowMaeAtr) {
        return snapshotStore.updateShadowOutcome(runMode, sourceRefId, signalUid, shadowR, shadowMfeAtr, shadowMaeAtr);
    }

    public List<AlphaRsiDtos.SnapshotRecord> querySnapshots(
            String symbol, String runMode, Long magicNumber, String signalAction, Long fromUtcMs, Long toUtcMs) {
        return snapshotStore.querySnapshots(symbol, runMode, magicNumber, signalAction, fromUtcMs, toUtcMs);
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
                        base_set_content, base_set_sha256, status, created_at_utc_ms, updated_at_utc_ms,
                        active_version_id
                    ) VALUES (
                        :id, :eaName, :symbol, :magicNumber, :baseMq5Path,
                        :coreSha, CAST(:coreFiles AS jsonb), CAST(:slots AS jsonb), CAST(:bounds AS jsonb),
                        :setContent, :setSha, :status, :createdAt, :updatedAt, :activeVersionId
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
                        updated_at_utc_ms = EXCLUDED.updated_at_utc_ms,
                        active_version_id = COALESCE(EXCLUDED.active_version_id, t_rsi_ea_profile.active_version_id)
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
                    .param("activeVersionId", rec.activeVersionId())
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
                           created_at_utc_ms, updated_at_utc_ms, active_version_id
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
                    rs.getLong("updated_at_utc_ms"),
                    rs.getString("active_version_id")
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
                        created_by, created_at_utc_ms, updated_at_utc_ms,
                        strategy_version_id, frozen_profile_snapshot_json, manifest_sha256,
                        base_set_sha256, search_space_sha256, policy_sha256, legacy_unverified
                    ) VALUES (
                        :id, :name, :profileId, :seedDiagId, :symbol,
                        :level, :role, :trainStart, :trainEnd,
                        :validStart, :validEnd, :embargoSec, :datasetSha, :regimeFilter,
                        :activeJobId, :wfaFolds, CAST(:policyJson AS jsonb),
                        CAST(:budgetJson AS jsonb), :maxGen, :curGen, :totalTrials,
                        :tokenTotal, :bestTrialId, :bestFitness, :status, :stopReason,
                        :createdBy, :createdAt, :updatedAt,
                        :strategyVersionId, CAST(:frozenProfileJson AS jsonb), :manifestSha,
                        :baseSetSha, :searchSpaceSha, :policySha, :legacyUnverified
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
                    .param("strategyVersionId", rec.strategyVersionId())
                    .param("frozenProfileJson", rec.frozenProfileSnapshot() != null ? toJson(rec.frozenProfileSnapshot()) : null)
                    .param("manifestSha", rec.manifestSha256())
                    .param("baseSetSha", rec.baseSetSha256())
                    .param("searchSpaceSha", rec.searchSpaceSha256())
                    .param("policySha", rec.policySha256())
                    .param("legacyUnverified", rec.legacyUnverified())
                    .update();
            return rec;
        }
        // Preserve immutable campaign snapshot fields if already present in memory
        memCampaigns.compute(rec.campaignId(), (k, existing) -> {
            if (existing == null) return rec;
            return new AlphaRsiDtos.CampaignRecord(
                    existing.campaignId(), existing.campaignName(), existing.profileId(), existing.seedDiagnosisId(),
                    existing.symbol(), existing.evolutionLevel(), existing.datasetRole(),
                    existing.trainStartUtcMs(), existing.trainEndUtcMs(),
                    existing.validStartUtcMs(), existing.validEndUtcMs(),
                    existing.embargoSec(), existing.wfaFolds(), existing.harnessPolicy(), existing.budgetConfig(),
                    existing.maxGenerations(), rec.currentGeneration(), rec.totalTrialsN(), rec.tokenUsageTotal(),
                    rec.bestTrialId(), rec.bestFitnessScore(), rec.status(), rec.stopReason(),
                    existing.createdBy(), existing.createdAtUtcMs(), rec.updatedAtUtcMs(),
                    existing.datasetVersionSha256(), existing.regimeFilter(), rec.activeMt5JobId(),
                    existing.strategyVersionId() != null ? existing.strategyVersionId() : rec.strategyVersionId(),
                    existing.frozenProfileSnapshot() != null ? existing.frozenProfileSnapshot() : rec.frozenProfileSnapshot(),
                    existing.manifestSha256() != null ? existing.manifestSha256() : rec.manifestSha256(),
                    existing.baseSetSha256() != null ? existing.baseSetSha256() : rec.baseSetSha256(),
                    existing.searchSpaceSha256() != null ? existing.searchSpaceSha256() : rec.searchSpaceSha256(),
                    existing.policySha256() != null ? existing.policySha256() : rec.policySha256(),
                    existing.legacyUnverified()
            );
        });
        return memCampaigns.get(rec.campaignId());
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
                           created_by, created_at_utc_ms, updated_at_utc_ms,
                           strategy_version_id, frozen_profile_snapshot_json::text, manifest_sha256,
                           base_set_sha256, search_space_sha256, policy_sha256, legacy_unverified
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
                           created_by, created_at_utc_ms, updated_at_utc_ms,
                           strategy_version_id, frozen_profile_snapshot_json::text, manifest_sha256,
                           base_set_sha256, search_space_sha256, policy_sha256, legacy_unverified
                    FROM t_rsi_campaign ORDER BY updated_at_utc_ms DESC
                    """).query(this::mapCampaignRow).list();
        }
        return memCampaigns.values().stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.CampaignRecord::updatedAtUtcMs).reversed())
                .toList();
    }

    public List<AlphaRsiDtos.CampaignRecord> listCampaignsByVersion(String strategyVersionId) {
        if (strategyVersionId == null || strategyVersionId.isBlank()) return List.of();
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT campaign_id, campaign_name, profile_id, seed_diagnosis_id, symbol,
                           evolution_level, dataset_role, train_start_utc_ms, train_end_utc_ms,
                           valid_start_utc_ms, valid_end_utc_ms, embargo_sec, dataset_version_sha256, regime_filter,
                           active_mt5_job_id, wfa_folds, harness_policy_json::text,
                           budget_config_json::text, max_generations, current_generation, total_trials_n,
                           token_usage_total, best_trial_id, best_fitness_score, status, stop_reason,
                           created_by, created_at_utc_ms, updated_at_utc_ms,
                           strategy_version_id, frozen_profile_snapshot_json::text, manifest_sha256,
                           base_set_sha256, search_space_sha256, policy_sha256, legacy_unverified
                    FROM t_rsi_campaign
                    WHERE strategy_version_id = :versionId
                    ORDER BY updated_at_utc_ms DESC
                    """).param("versionId", strategyVersionId).query(this::mapCampaignRow).list();
        }
        return memCampaigns.values().stream()
                .filter(c -> strategyVersionId.equals(c.strategyVersionId()))
                .sorted(Comparator.comparingLong(AlphaRsiDtos.CampaignRecord::updatedAtUtcMs).reversed())
                .toList();
    }

    private AlphaRsiDtos.CampaignRecord mapCampaignRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String frozenJson = rs.getString("frozen_profile_snapshot_json");
        Map<String, Object> frozenMap = (frozenJson == null || frozenJson.isBlank()) ? null : fromJsonMap(frozenJson);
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
                rs.getString("active_mt5_job_id"),
                rs.getString("strategy_version_id"),
                frozenMap,
                rs.getString("manifest_sha256"),
                rs.getString("base_set_sha256"),
                rs.getString("search_space_sha256"),
                rs.getString("policy_sha256"),
                rs.getBoolean("legacy_unverified")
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
                        reject_code, reject_detail, llm_trace_sha256, token_usage, duration_ms, created_at_utc_ms,
                        mutated_params_json, artifact_content, slot_rel_path,
                        strategy_version_id, manifest_sha256
                    ) VALUES (
                        :id, :campaignId, :gen, :seqNo, :parentId,
                        CAST(:hypJson AS jsonb), :mutType, :diffText, :artSha, :artPath,
                        :guardOk, CAST(:guardJson AS jsonb), :criticVerdict, :criticReason,
                        :compileOk, :compileRetries, :mt5JobId,
                        CAST(:isJson AS jsonb), CAST(:oosJson AS jsonb), CAST(:stressJson AS jsonb), CAST(:plateauJson AS jsonb),
                        CAST(:gatesJson AS jsonb), :fitness, :deflated, :finalVerdict,
                        :rejectCode, :rejectDetail, :llmSha, :tokenUsage, :durationMs, :createdAt,
                        CAST(:mutParamsJson AS jsonb), :artContent, :slotRelPath,
                        :strategyVersionId, :manifestSha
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
                    .param("mutParamsJson", rec.mutatedParams() != null && !rec.mutatedParams().isEmpty() ? toJson(rec.mutatedParams()) : null)
                    .param("artContent", rec.artifactContent())
                    .param("slotRelPath", rec.slotRelPath())
                    .param("strategyVersionId", rec.strategyVersionId())
                    .param("manifestSha", rec.manifestSha256())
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
                           reject_code, reject_detail, llm_trace_sha256, token_usage, duration_ms, created_at_utc_ms,
                           mutated_params_json::text, artifact_content, slot_rel_path,
                           strategy_version_id, manifest_sha256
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
                           reject_code, reject_detail, llm_trace_sha256, token_usage, duration_ms, created_at_utc_ms,
                           mutated_params_json::text, artifact_content, slot_rel_path,
                           strategy_version_id, manifest_sha256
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
                           reject_code, reject_detail, llm_trace_sha256, token_usage, duration_ms, created_at_utc_ms,
                           mutated_params_json::text, artifact_content, slot_rel_path,
                           strategy_version_id, manifest_sha256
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
                rs.getLong("created_at_utc_ms"),
                fromJsonMap(rs.getString("mutated_params_json")),
                rs.getString("artifact_content"),
                rs.getString("slot_rel_path"),
                rs.getString("strategy_version_id"),
                rs.getString("manifest_sha256")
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
        return promotionStore.insertHoldoutSlot(rec);
    }

    public AlphaRsiDtos.HoldoutSlotRecord getHoldoutSlot(String slotId) {
        return promotionStore.getHoldoutSlot(slotId);
    }

    public List<AlphaRsiDtos.HoldoutSlotRecord> listHoldoutSlots(String symbol) {
        return promotionStore.listHoldoutSlots(symbol);
    }

    public AlphaRsiDtos.HoldoutSlotRecord consumeHoldoutSlot(String slotId, String promotionId, long nowMs) {
        return promotionStore.consumeHoldoutSlot(slotId, promotionId, nowMs);
    }

    public AlphaRsiDtos.DriftSnapshotRecord insertDriftSnapshot(AlphaRsiDtos.DriftSnapshotRecord rec) {
        return promotionStore.insertDriftSnapshot(rec);
    }

    public List<AlphaRsiDtos.DriftSnapshotRecord> listDriftSnapshots(String promotionId, int limit) {
        return promotionStore.listDriftSnapshots(promotionId, limit);
    }

    public AlphaRsiDtos.CandidatePromotionRecord upsertPromotion(AlphaRsiDtos.CandidatePromotionRecord rec) {
        return promotionStore.upsertPromotion(rec);
    }

    public AlphaRsiDtos.CandidatePromotionRecord findPromotionByTrialId(String trialId) {
        return promotionStore.findPromotionByTrialId(trialId);
    }

    public AlphaRsiDtos.CandidatePromotionRecord getPromotion(String promotionId) {
        return promotionStore.getPromotion(promotionId);
    }

    public List<AlphaRsiDtos.CandidatePromotionRecord> listPromotions() {
        return promotionStore.listPromotions();
    }

    public void savePendingDispatch(AlphaRsiDtos.PendingDispatchRecord rec) {
        if (rec == null || rec.mt5JobId() == null || rec.mt5JobId().isBlank()) return;
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_pending_dispatch (
                        mt5_job_id, campaign_id, parent_trial_id, hypothesis_json, mutation_diff_text,
                        mutated_params_json, artifact_content, slot_rel_path, llm_trace_sha256,
                        token_usage, created_at_utc_ms,
                        strategy_version_id, manifest_sha256, expected_artifact_sha256
                    ) VALUES (
                        :jobId, :campaignId, :parentId, CAST(:hypJson AS jsonb), :diffText,
                        CAST(:paramsJson AS jsonb), :artContent, :slotRelPath, :traceSha,
                        :tokenUsage, :createdAt,
                        :strategyVersionId, :manifestSha, :expectedArtSha
                    ) ON CONFLICT (mt5_job_id) DO UPDATE SET
                        hypothesis_json = EXCLUDED.hypothesis_json,
                        mutation_diff_text = EXCLUDED.mutation_diff_text,
                        mutated_params_json = EXCLUDED.mutated_params_json,
                        artifact_content = EXCLUDED.artifact_content,
                        slot_rel_path = EXCLUDED.slot_rel_path,
                        llm_trace_sha256 = EXCLUDED.llm_trace_sha256,
                        token_usage = EXCLUDED.token_usage,
                        strategy_version_id = EXCLUDED.strategy_version_id,
                        manifest_sha256 = EXCLUDED.manifest_sha256,
                        expected_artifact_sha256 = EXCLUDED.expected_artifact_sha256
                    """)
                    .param("jobId", rec.mt5JobId())
                    .param("campaignId", rec.campaignId())
                    .param("parentId", rec.parentTrialId())
                    .param("hypJson", toJson(rec.hypothesis() != null ? rec.hypothesis() : Map.of()))
                    .param("diffText", rec.mutationDiffText())
                    .param("paramsJson", toJson(rec.mutatedParams() != null ? rec.mutatedParams() : Map.of()))
                    .param("artContent", rec.artifactContent())
                    .param("slotRelPath", rec.slotRelPath())
                    .param("traceSha", rec.llmTraceSha256())
                    .param("tokenUsage", rec.tokenUsage())
                    .param("createdAt", rec.createdAtUtcMs())
                    .param("strategyVersionId", rec.strategyVersionId())
                    .param("manifestSha", rec.manifestSha256())
                    .param("expectedArtSha", rec.expectedArtifactSha256())
                    .update();
            return;
        }
        memPendingDispatches.put(rec.mt5JobId(), rec);
    }

    public AlphaRsiDtos.PendingDispatchRecord getPendingDispatch(String mt5JobId) {
        if (mt5JobId == null || mt5JobId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT mt5_job_id, campaign_id, parent_trial_id, hypothesis_json::text,
                           mutation_diff_text, mutated_params_json::text, artifact_content,
                           slot_rel_path, llm_trace_sha256, token_usage, created_at_utc_ms,
                           strategy_version_id, manifest_sha256, expected_artifact_sha256
                    FROM t_rsi_pending_dispatch
                    WHERE mt5_job_id = :jobId
                    """).param("jobId", mt5JobId).query(this::mapPendingDispatchRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memPendingDispatches.get(mt5JobId);
    }

    public AlphaRsiDtos.PendingDispatchRecord consumePendingDispatch(String mt5JobId) {
        if (mt5JobId == null || mt5JobId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    DELETE FROM t_rsi_pending_dispatch
                    WHERE mt5_job_id = :jobId
                    RETURNING mt5_job_id, campaign_id, parent_trial_id, hypothesis_json::text,
                              mutation_diff_text, mutated_params_json::text, artifact_content,
                              slot_rel_path, llm_trace_sha256, token_usage, created_at_utc_ms,
                              strategy_version_id, manifest_sha256, expected_artifact_sha256
                    """).param("jobId", mt5JobId).query(this::mapPendingDispatchRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memPendingDispatches.remove(mt5JobId);
    }

    private AlphaRsiDtos.PendingDispatchRecord mapPendingDispatchRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AlphaRsiDtos.PendingDispatchRecord(
                rs.getString("mt5_job_id"),
                rs.getString("campaign_id"),
                rs.getString("parent_trial_id"),
                fromJsonMap(rs.getString("hypothesis_json")),
                rs.getString("mutation_diff_text"),
                fromJsonMap(rs.getString("mutated_params_json")),
                rs.getString("artifact_content"),
                rs.getString("slot_rel_path"),
                rs.getString("llm_trace_sha256"),
                rs.getInt("token_usage"),
                rs.getLong("created_at_utc_ms"),
                rs.getString("strategy_version_id"),
                rs.getString("manifest_sha256"),
                rs.getString("expected_artifact_sha256")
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
