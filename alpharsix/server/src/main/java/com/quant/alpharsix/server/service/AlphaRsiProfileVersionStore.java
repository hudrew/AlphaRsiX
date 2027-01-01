package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cohesive persistence collaborator for EA profiles, immutable V12 strategy versions,
 * cumulative profile trial counters, and AI diagnosis reports (Architecture Refactoring Plan P2-3).
 *
 * <p>Transaction boundaries remain owned by {@link AlphaRsiStore}.</p>
 */
final class AlphaRsiProfileVersionStore {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final Map<String, AlphaRsiDtos.EaProfileRecord> memProfiles = new ConcurrentHashMap<>();
    private final Map<String, AlphaRsiDtos.StrategyVersionRecord> memStrategyVersions = new ConcurrentHashMap<>();
    private final List<AlphaRsiDtos.DiagnosisRecord> memDiagnoses = new CopyOnWriteArrayList<>();
    private final Map<String, AtomicInteger> memProfileCumulativeTrials = new ConcurrentHashMap<>();

    AlphaRsiProfileVersionStore(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    int countProfiles() {
        if (jdbc != null) {
            Integer cnt = jdbc.sql("SELECT COUNT(*) FROM t_rsi_ea_profile WHERE status = 'ACTIVE'")
                    .query(Integer.class).single();
            return cnt != null ? cnt : 0;
        }
        return (int) memProfiles.values().stream().filter(p -> "ACTIVE".equals(p.status())).count();
    }

    AlphaRsiDtos.EaProfileRecord getProfile(String profileId) {
        if (profileId == null || profileId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT profile_id, ea_name, symbol, magic_number, base_mq5_path,
                           core_manifest_sha256, core_files_json::text, evolvable_slots_json::text,
                           param_bounds_json::text, base_set_content, base_set_sha256, status,
                           created_at_utc_ms, updated_at_utc_ms, active_version_id,
                           supported_timeframes_json::text, default_timeframe
                    FROM t_rsi_ea_profile WHERE profile_id = :id
                    """).param("id", profileId).query(this::mapProfileRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memProfiles.get(profileId);
    }

    AlphaRsiDtos.EaProfileRecord upsertProfile(AlphaRsiDtos.EaProfileRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_ea_profile (
                        profile_id, ea_name, symbol, magic_number, base_mq5_path,
                        core_manifest_sha256, core_files_json, evolvable_slots_json, param_bounds_json,
                        base_set_content, base_set_sha256, status, created_at_utc_ms, updated_at_utc_ms,
                        active_version_id, supported_timeframes_json, default_timeframe
                    ) VALUES (
                        :id, :eaName, :symbol, :magicNumber, :baseMq5Path,
                        :coreSha, CAST(:coreFiles AS jsonb), CAST(:slots AS jsonb), CAST(:bounds AS jsonb),
                        :setContent, :setSha, :status, :createdAt, :updatedAt, :activeVersionId,
                        CAST(:supportedTimeframes AS jsonb), :defaultTimeframe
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
                        active_version_id = COALESCE(EXCLUDED.active_version_id, t_rsi_ea_profile.active_version_id),
                        supported_timeframes_json = EXCLUDED.supported_timeframes_json,
                        default_timeframe = EXCLUDED.default_timeframe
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
                    .param("supportedTimeframes", toJson(rec.supportedTimeframes() != null ? rec.supportedTimeframes() : List.of()))
                    .param("defaultTimeframe", rec.defaultTimeframe())
                    .update();
            return rec;
        }
        memProfiles.put(rec.profileId(), rec);
        return rec;
    }

    List<AlphaRsiDtos.EaProfileRecord> listProfiles() {
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT profile_id, ea_name, symbol, magic_number, base_mq5_path,
                           core_manifest_sha256, core_files_json::text, evolvable_slots_json::text,
                           param_bounds_json::text, base_set_content, base_set_sha256, status,
                           created_at_utc_ms, updated_at_utc_ms, active_version_id,
                           supported_timeframes_json::text, default_timeframe
                    FROM t_rsi_ea_profile ORDER BY updated_at_utc_ms DESC
                    """).query(this::mapProfileRow).list();
        }
        return memProfiles.values().stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.EaProfileRecord::updatedAtUtcMs).reversed())
                .toList();
    }

    void updateProfileActiveVersion(String profileId, String versionId, long nowMs) {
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
                p.baseSetContent(), p.baseSetSha256(), p.status(), p.createdAtUtcMs(), nowMs, versionId,
                p.supportedTimeframes(), p.defaultTimeframe()));
    }

    void incrementProfileCumulativeTrials(String profileId, long nowMs) {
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
                .computeIfAbsent(profileId, k -> new AtomicInteger(0))
                .incrementAndGet();
    }

    int countProfileCumulativeTrials(String profileId) {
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

    AlphaRsiDtos.StrategyVersionRecord findStrategyVersionByFingerprint(String profileId, String contentFingerprint) {
        if (profileId == null || profileId.isBlank() || contentFingerprint == null || contentFingerprint.isBlank()) {
            return null;
        }
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT version_id, profile_id, version_no, parent_version_id, origin_trial_id,
                           ea_name, symbol, magic_number, base_mq5_path, core_manifest_sha256,
                           core_files_json::text, evolvable_slots_json::text, param_bounds_json::text,
                           base_set_content, base_set_sha256, search_space_sha256, manifest_json::text,
                           manifest_sha256, content_fingerprint, change_reason, legacy_unverified, created_at_utc_ms,
                           supported_timeframes_json::text, default_timeframe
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

    AlphaRsiDtos.StrategyVersionRecord getStrategyVersion(String versionId) {
        if (versionId == null || versionId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT version_id, profile_id, version_no, parent_version_id, origin_trial_id,
                           ea_name, symbol, magic_number, base_mq5_path, core_manifest_sha256,
                           core_files_json::text, evolvable_slots_json::text, param_bounds_json::text,
                           base_set_content, base_set_sha256, search_space_sha256, manifest_json::text,
                           manifest_sha256, content_fingerprint, change_reason, legacy_unverified, created_at_utc_ms,
                           supported_timeframes_json::text, default_timeframe
                    FROM t_rsi_strategy_version
                    WHERE version_id = :id
                    """).param("id", versionId).query(this::mapStrategyVersionRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memStrategyVersions.get(versionId);
    }

    List<AlphaRsiDtos.StrategyVersionRecord> listStrategyVersions(String profileId) {
        if (profileId == null || profileId.isBlank()) return List.of();
        if (jdbc != null) {
            return jdbc.sql("""
                    SELECT version_id, profile_id, version_no, parent_version_id, origin_trial_id,
                           ea_name, symbol, magic_number, base_mq5_path, core_manifest_sha256,
                           core_files_json::text, evolvable_slots_json::text, param_bounds_json::text,
                           base_set_content, base_set_sha256, search_space_sha256, manifest_json::text,
                           manifest_sha256, content_fingerprint, change_reason, legacy_unverified, created_at_utc_ms,
                           supported_timeframes_json::text, default_timeframe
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

    int nextStrategyVersionNo(String profileId) {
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

    AlphaRsiDtos.StrategyVersionRecord insertStrategyVersionIdempotent(AlphaRsiDtos.StrategyVersionRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_strategy_version (
                        version_id, profile_id, version_no, parent_version_id, origin_trial_id,
                        ea_name, symbol, magic_number, base_mq5_path, core_manifest_sha256,
                        core_files_json, evolvable_slots_json, param_bounds_json,
                        base_set_content, base_set_sha256, search_space_sha256, manifest_json,
                        manifest_sha256, content_fingerprint, change_reason, legacy_unverified, created_at_utc_ms,
                        supported_timeframes_json, default_timeframe
                    ) VALUES (
                        :versionId, :profileId, :versionNo, :parentVersionId, :originTrialId,
                        :eaName, :symbol, :magicNumber, :baseMq5Path, :coreSha,
                        CAST(:coreFiles AS jsonb), CAST(:slots AS jsonb), CAST(:bounds AS jsonb),
                        :setContent, :setSha, :searchSpaceSha, CAST(:manifestJson AS jsonb),
                        :manifestSha, :fp, :changeReason, :legacy, :createdAt,
                        CAST(:supportedTimeframes AS jsonb), :defaultTimeframe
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
                    .param("supportedTimeframes", toJson(rec.supportedTimeframes() != null ? rec.supportedTimeframes() : List.of()))
                    .param("defaultTimeframe", rec.defaultTimeframe())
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

    void saveDiagnosis(AlphaRsiDtos.DiagnosisRecord rec) {
        if (jdbc != null) {
            jdbc.sql("""
                    INSERT INTO t_rsi_diagnosis_report (
                        diagnosis_id, profile_id, symbol, query_filter_json, input_stats_sha256,
                        sample_count, provider, model, prompt_version, findings_json, hypotheses_json,
                        token_usage, latency_ms, created_by, created_at_utc_ms,
                        research_mode, user_prompt, timeframe
                    ) VALUES (
                        :id, :profileId, :symbol, CAST(:queryJson AS jsonb), :sha,
                        :sampleCount, :provider, :model, :promptVersion, CAST(:findingsJson AS jsonb), CAST(:hypJson AS jsonb),
                        :tokenUsage, :latencyMs, :createdBy, :createdAt,
                        :researchMode, :userPrompt, :timeframe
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
                    .param("researchMode", rec.researchMode() != null ? rec.researchMode() : "AUTO")
                    .param("userPrompt", rec.userPrompt())
                    .param("timeframe", rec.timeframe())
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

    AlphaRsiDtos.DiagnosisRecord getDiagnosis(String diagnosisId) {
        if (diagnosisId == null || diagnosisId.isBlank()) return null;
        if (jdbc != null) {
            var rows = jdbc.sql("""
                    SELECT diagnosis_id, profile_id, symbol, query_filter_json::text, input_stats_sha256,
                           sample_count, provider, model, prompt_version, findings_json::text, hypotheses_json::text,
                           token_usage, latency_ms, created_by, created_at_utc_ms,
                           research_mode, user_prompt, timeframe
                    FROM t_rsi_diagnosis_report WHERE diagnosis_id = :id
                    """).param("id", diagnosisId).query(this::mapDiagnosisRow).list();
            return rows.isEmpty() ? null : rows.get(0);
        }
        return memDiagnoses.stream().filter(d -> diagnosisId.equals(d.diagnosisId())).findFirst().orElse(null);
    }

    List<AlphaRsiDtos.DiagnosisRecord> listDiagnoses(String symbol, int limit) {
        if (jdbc != null) {
            String sql = (symbol != null && !symbol.isBlank() && !"ALL".equalsIgnoreCase(symbol))
                    ? "SELECT diagnosis_id, profile_id, symbol, query_filter_json::text, input_stats_sha256, sample_count, provider, model, prompt_version, findings_json::text, hypotheses_json::text, token_usage, latency_ms, created_by, created_at_utc_ms, research_mode, user_prompt, timeframe FROM t_rsi_diagnosis_report WHERE symbol = :symbol ORDER BY created_at_utc_ms DESC LIMIT :limit"
                    : "SELECT diagnosis_id, profile_id, symbol, query_filter_json::text, input_stats_sha256, sample_count, provider, model, prompt_version, findings_json::text, hypotheses_json::text, token_usage, latency_ms, created_by, created_at_utc_ms, research_mode, user_prompt, timeframe FROM t_rsi_diagnosis_report ORDER BY created_at_utc_ms DESC LIMIT :limit";
            var stmt = jdbc.sql(sql).param("limit", limit);
            if (symbol != null && !symbol.isBlank() && !"ALL".equalsIgnoreCase(symbol)) {
                stmt = stmt.param("symbol", symbol.trim().toUpperCase());
            }
            return stmt.query(this::mapDiagnosisRow).list();
        }
        return memDiagnoses.stream()
                .filter(d -> symbol == null || symbol.isBlank() || "ALL".equalsIgnoreCase(symbol) || symbol.equalsIgnoreCase(d.symbol()))
                .limit(limit)
                .toList();
    }

    private AlphaRsiDtos.EaProfileRecord mapProfileRow(ResultSet rs, int rowNum) throws SQLException {
        return new AlphaRsiDtos.EaProfileRecord(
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
                rs.getString("active_version_id"),
                fromJsonStringList(rs.getString("supported_timeframes_json")),
                rs.getString("default_timeframe")
        );
    }

    private AlphaRsiDtos.StrategyVersionRecord mapStrategyVersionRow(ResultSet rs, int rowNum) throws SQLException {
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
                rs.getLong("created_at_utc_ms"),
                fromJsonStringList(rs.getString("supported_timeframes_json")),
                rs.getString("default_timeframe")
        );
    }

    private AlphaRsiDtos.DiagnosisRecord mapDiagnosisRow(ResultSet rs, int rowNum) throws SQLException {
        String mode = rs.getString("research_mode");
        return new AlphaRsiDtos.DiagnosisRecord(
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
                rs.getLong("created_at_utc_ms"),
                mode != null && !mode.isBlank() ? mode : "AUTO",
                rs.getString("user_prompt"),
                rs.getString("timeframe")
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
