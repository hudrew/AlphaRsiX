package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

@Slf4j
@Service
public class AlphaRsiPolicyGuard {

    static final Set<String> FORBIDDEN_ROLES = Set.of("HOLDOUT", "BLIND", "TEST_HOLDOUT");
    static final Set<String> ALLOWED_TIMEFRAMES = Set.of("M1", "M5", "M10", "M15", "M30", "H1", "H4", "D1");
    private static final Set<String> ALLOWED_RESEARCH_MODES = Set.of("AUTO", "GUIDED");

    private final AlphaRsiStore store;
    private final AlpharsixServerProperties properties;
    private final AlpharsixPortalContext portalContext;
    private final AlphaRsiSidecarClient sidecarClient;
    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();
    private final AlphaRsiHarnessConfigStore harnessConfigStore;

    @Autowired
    public AlphaRsiPolicyGuard(
            AlphaRsiStore store,
            AlpharsixServerProperties properties,
            AlpharsixPortalContext portalContext,
            AlphaRsiSidecarClient sidecarClient) {
        this.store = store;
        this.properties = properties;
        this.portalContext = portalContext;
        this.sidecarClient = sidecarClient;
        this.harnessConfigStore = new AlphaRsiHarnessConfigStore(
                properties, portalContext, JsonYamlUtils.yamlMapper());
    }

    public List<AlphaRsiDtos.EaProfileRecord> listProfiles() {
        return store.listProfiles();
    }

    public List<AlphaRsiDtos.StrategyVersionRecord> listStrategyVersions(String profileId) {
        if (profileId == null || profileId.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "profileId is required");
        }
        AlphaRsiDtos.EaProfileRecord profile = store.getProfile(profileId.trim());
        if (profile == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "未找到 EA Profile: " + profileId);
        }
        List<AlphaRsiDtos.StrategyVersionRecord> versions = store.listStrategyVersions(profile.profileId());
        if (versions.isEmpty()) {
            AlphaRsiDtos.StrategyVersionRecord initial = ensureVersionForProfile(profile);
            return List.of(initial);
        }
        return versions;
    }

    public AlphaRsiDtos.StrategyVersionRecord getStrategyVersion(String versionId) {
        return store.getStrategyVersion(versionId);
    }

    public AlphaRsiDtos.StrategyVersionRecord createStrategyVersion(
            String profileId,
            AlphaRsiDtos.CreateStrategyVersionRequest req) {
        if (profileId == null || profileId.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "profileId is required");
        }
        if (req == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "版本创建请求不能为空");
        }
        AlphaRsiDtos.EaProfileRecord profile = store.getProfile(profileId.trim());
        if (profile == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "未找到 EA Profile: " + profileId);
        }
        String eaName = (req.eaName() == null || req.eaName().isBlank()) ? profile.eaName() : req.eaName().trim();
        String symbol = (req.symbol() == null || req.symbol().isBlank())
                ? profile.symbol() : normalizeBrokerSymbol(req.symbol());
        Long magicNumber = req.magicNumber() != null ? req.magicNumber() : profile.magicNumber();
        String basePath = req.baseMq5Path() != null ? req.baseMq5Path().trim() : profile.baseMq5Path();
        validateRelativeProjectPath(basePath, "baseMq5Path");

        List<String> coreFiles = (req.coreFiles() == null || req.coreFiles().isEmpty())
                ? profile.coreFiles()
                : req.coreFiles().stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String cf : coreFiles) {
            validateRelativeProjectPath(cf, "coreFiles");
        }
        List<String> slots = (req.evolvableSlots() == null || req.evolvableSlots().isEmpty())
                ? profile.evolvableSlots()
                : req.evolvableSlots().stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String sl : slots) {
            validateRelativeProjectPath(sl, "evolvableSlots");
            String norm = sl.replace('\\', '/').toLowerCase(Locale.ROOT);
            if (norm.startsWith("core/") || norm.contains("/core/")) {
                throw new BizException(ErrorCode.FORBIDDEN, "红线拦截：Core/ 只读底座文件严禁加入可进化插槽白名单: " + sl);
            }
        }
        Map<String, Object> bounds = req.paramBounds() != null
                ? sanitizeParamBounds(req.paramBounds())
                : (profile.paramBounds() != null ? profile.paramBounds() : Map.of());
        String setContent = req.baseSetContent() != null ? req.baseSetContent() : profile.baseSetContent();
        String coreShaInput = (req.coreManifestSha256() != null && !req.coreManifestSha256().isBlank())
                ? req.coreManifestSha256()
                : profile.coreManifestSha256();
        String resolvedCoreSha = resolveCoreManifestSha256(coreShaInput, basePath, coreFiles);

        String parentVersionId = (req.parentVersionId() != null && !req.parentVersionId().isBlank())
                ? req.parentVersionId().trim()
                : profile.activeVersionId();
        if (parentVersionId != null) {
            AlphaRsiDtos.StrategyVersionRecord parentVer = store.getStrategyVersion(parentVersionId);
            if (parentVer == null || !profile.profileId().equals(parentVer.profileId())) {
                throw new BizException(ErrorCode.BAD_REQUEST,
                        "父版本 parentVersionId 不存在或不属于同一策略族 (" + profile.profileId() + "): " + parentVersionId);
            }
        }
        String originTrialId = (req.originTrialId() != null && !req.originTrialId().isBlank())
                ? req.originTrialId().trim()
                : null;
        if (originTrialId != null) {
            AlphaRsiDtos.TrialRecord originTrial = store.getTrial(originTrialId);
            if (originTrial == null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "衍生来源 Trial 不存在: " + originTrialId);
            }
            AlphaRsiDtos.CampaignRecord originCamp = store.getCampaign(originTrial.campaignId());
            if (originCamp == null || !profile.profileId().equals(originCamp.profileId())) {
                throw new BizException(ErrorCode.FORBIDDEN,
                        "红线拦截：衍生来源 Trial (" + originTrialId + ") 不属于当前策略族 (" + profile.profileId() + ")");
            }
        }

        String baseSetSha = sha256Hex(setContent != null ? setContent : "");
        String searchSpaceSha = computeCanonicalJsonSha256(bounds);
        Map<String, Object> manifest = buildCanonicalManifest(
                basePath, resolvedCoreSha, coreFiles, slots, baseSetSha, searchSpaceSha);
        String manifestSha = computeCanonicalJsonSha256(manifest);
        String contentFingerprint = computeVersionContentFingerprint(
                symbol, magicNumber, basePath, resolvedCoreSha, coreFiles, slots, baseSetSha, searchSpaceSha);
        String changeReason = (req.changeReason() != null && !req.changeReason().isBlank())
                ? req.changeReason().trim()
                : "显式创建不可变策略版本";
        List<String> supportedTimeframes = sanitizeSupportedTimeframes(
                req.supportedTimeframes(), profile.supportedTimeframes());
        String defaultTimeframe = normalizeTimeframe(req.defaultTimeframe(), profile.defaultTimeframe());
        if (defaultTimeframe != null && !supportedTimeframes.isEmpty() && !supportedTimeframes.contains(defaultTimeframe)) {
            List<String> mergedTfs = new ArrayList<>(supportedTimeframes);
            mergedTfs.add(0, defaultTimeframe);
            supportedTimeframes = List.copyOf(mergedTfs);
        }
        final List<String> finalSupportedTfs = supportedTimeframes;
        final String finalDefaultTf = defaultTimeframe;
        boolean setAsActive = req.setAsActive() == null || Boolean.TRUE.equals(req.setAsActive());
        long now = System.currentTimeMillis();

        return store.inTransaction(() -> {
            AlphaRsiDtos.StrategyVersionRecord existingVer =
                    store.findStrategyVersionByFingerprint(profile.profileId(), contentFingerprint);
            AlphaRsiDtos.StrategyVersionRecord resolved;
            if (existingVer != null) {
                resolved = existingVer;
            } else {
                int nextVersionNo = store.nextStrategyVersionNo(profile.profileId());
                String versionId = "ver_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                AlphaRsiDtos.StrategyVersionRecord candidate = new AlphaRsiDtos.StrategyVersionRecord(
                        versionId,
                        profile.profileId(),
                        nextVersionNo,
                        parentVersionId,
                        originTrialId,
                        eaName,
                        symbol,
                        magicNumber,
                        basePath,
                        resolvedCoreSha,
                        coreFiles,
                        slots,
                        bounds,
                        setContent != null ? setContent : "",
                        baseSetSha,
                        searchSpaceSha,
                        manifest,
                        manifestSha,
                        contentFingerprint,
                        changeReason,
                        false,
                        now,
                        finalSupportedTfs,
                        finalDefaultTf
                );
                resolved = store.insertStrategyVersionIdempotent(candidate);
            }
            if (setAsActive) {
                // Update family active pointer & latest display baseline; NEVER mutates prior versions,
                // prior frozen campaign snapshots, or family-level cumulative_trials_n.
                store.upsertProfile(new AlphaRsiDtos.EaProfileRecord(
                        profile.profileId(),
                        eaName,
                        symbol,
                        magicNumber,
                        basePath,
                        resolvedCoreSha,
                        coreFiles,
                        slots,
                        bounds,
                        setContent != null ? setContent : "",
                        baseSetSha,
                        profile.status(),
                        profile.createdAtUtcMs(),
                        now,
                        resolved.versionId(),
                        finalSupportedTfs,
                        finalDefaultTf
                ));
            }
            return resolved;
        });
    }

    AlphaRsiDtos.StrategyVersionRecord ensureVersionForProfile(AlphaRsiDtos.EaProfileRecord profile) {
        if (profile == null) return null;
        if (profile.activeVersionId() != null && !profile.activeVersionId().isBlank()) {
            AlphaRsiDtos.StrategyVersionRecord active = store.getStrategyVersion(profile.activeVersionId());
            if (active != null && profile.profileId().equals(active.profileId())) {
                return active;
            }
        }
        String setContent = profile.baseSetContent() != null ? profile.baseSetContent() : "";
        String baseSetSha = (profile.baseSetSha256() != null && profile.baseSetSha256().matches("^[0-9a-f]{64}$"))
                ? profile.baseSetSha256()
                : sha256Hex(setContent);
        Map<String, Object> bounds = profile.paramBounds() != null ? profile.paramBounds() : Map.of();
        String searchSpaceSha = computeCanonicalJsonSha256(bounds);
        Map<String, Object> manifest = buildCanonicalManifest(
                profile.baseMq5Path(), profile.coreManifestSha256(), profile.coreFiles(),
                profile.evolvableSlots(), baseSetSha, searchSpaceSha);
        String manifestSha = computeCanonicalJsonSha256(manifest);
        String contentFingerprint = computeVersionContentFingerprint(
                profile.symbol(), profile.magicNumber(), profile.baseMq5Path(),
                profile.coreManifestSha256(), profile.coreFiles(), profile.evolvableSlots(),
                baseSetSha, searchSpaceSha);
        List<String> supportedTfs = profile.supportedTimeframes() != null ? profile.supportedTimeframes() : List.of();
        String defaultTf = profile.defaultTimeframe();
        long now = System.currentTimeMillis();
        return store.inTransaction(() -> {
            AlphaRsiDtos.StrategyVersionRecord existing =
                    store.findStrategyVersionByFingerprint(profile.profileId(), contentFingerprint);
            AlphaRsiDtos.StrategyVersionRecord resolved;
            if (existing != null) {
                resolved = existing;
            } else {
                int nextNo = store.nextStrategyVersionNo(profile.profileId());
                AlphaRsiDtos.StrategyVersionRecord candidate = new AlphaRsiDtos.StrategyVersionRecord(
                        "ver_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                        profile.profileId(),
                        nextNo,
                        null,
                        null,
                        profile.eaName(),
                        profile.symbol(),
                        profile.magicNumber(),
                        profile.baseMq5Path(),
                        profile.coreManifestSha256(),
                        profile.coreFiles() != null ? profile.coreFiles() : List.of(),
                        profile.evolvableSlots() != null ? profile.evolvableSlots() : List.of(),
                        bounds,
                        setContent,
                        baseSetSha,
                        searchSpaceSha,
                        manifest,
                        manifestSha,
                        contentFingerprint,
                        "初始基线版本自动固化",
                        false,
                        profile.createdAtUtcMs() > 0 ? profile.createdAtUtcMs() : now,
                        supportedTfs,
                        defaultTf
                );
                resolved = store.insertStrategyVersionIdempotent(candidate);
            }
            store.updateProfileActiveVersion(profile.profileId(), resolved.versionId(), now);
            return resolved;
        });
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

        String symbol = (req.symbol() == null || req.symbol().isBlank()) ? "XAUUSD" : normalizeBrokerSymbol(req.symbol());
        String basePath = (req.baseMq5Path() == null) ? "" : req.baseMq5Path().trim();
        validateRelativeProjectPath(basePath, "baseMq5Path");

        List<String> coreFiles = (req.coreFiles() == null || req.coreFiles().isEmpty())
                ? List.of("Core/FeatureExtractor.mqh", "Core/FeatureSnapshotLogger.mqh")
                : req.coreFiles().stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String cf : coreFiles) {
            validateRelativeProjectPath(cf, "coreFiles");
        }

        List<String> slots = (req.evolvableSlots() == null || req.evolvableSlots().isEmpty())
                ? List.of("Slots/AlphaParams.mqh", "Slots/AlphaEntryFilter.mqh", "Slots/AlphaExitRule.mqh")
                : req.evolvableSlots().stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String sl : slots) {
            validateRelativeProjectPath(sl, "evolvableSlots");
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

        String resolvedCoreSha = resolveCoreManifestSha256(req.coreManifestSha256(), basePath, coreFiles);
        String baseSetSha = sha256Hex(setContent);
        String searchSpaceSha = computeCanonicalJsonSha256(bounds);
        List<String> supportedTimeframes = sanitizeSupportedTimeframes(
                req.supportedTimeframes(), existing != null ? existing.supportedTimeframes() : List.of());
        String defaultTimeframe = normalizeTimeframe(
                req.defaultTimeframe(), existing != null ? existing.defaultTimeframe() : null);
        if (defaultTimeframe != null && !supportedTimeframes.isEmpty() && !supportedTimeframes.contains(defaultTimeframe)) {
            List<String> mergedTfs = new ArrayList<>(supportedTimeframes);
            mergedTfs.add(0, defaultTimeframe);
            supportedTimeframes = List.copyOf(mergedTfs);
        }
        final List<String> finalSupportedTfs = supportedTimeframes;
        final String finalDefaultTf = defaultTimeframe;
        String newFp = computeVersionContentFingerprint(
                symbol, req.magicNumber(), basePath, resolvedCoreSha, coreFiles, slots, baseSetSha, searchSpaceSha);

        if (existing != null) {
            String existingSetSha = existing.baseSetSha256() != null
                    ? existing.baseSetSha256()
                    : sha256Hex(existing.baseSetContent() != null ? existing.baseSetContent() : "");
            String existingSearchSha = computeCanonicalJsonSha256(
                    existing.paramBounds() != null ? existing.paramBounds() : Map.of());
            String existingFp = computeVersionContentFingerprint(
                    existing.symbol(), existing.magicNumber(), existing.baseMq5Path(),
                    existing.coreManifestSha256(), existing.coreFiles(), existing.evolvableSlots(),
                    existingSetSha, existingSearchSha);
            boolean executionChanged = !newFp.equalsIgnoreCase(existingFp);
            if (executionChanged && store.countCampaignsByProfile(id) > 0) {
                throw new BizException(ErrorCode.CONFLICT,
                        "红线拦截：该 EA Profile (" + id + ") 已被历史或运行中战役引用，禁止原地覆盖执行字段"
                                + "（品种/Magic/源码路径/Core/Slots/参数边界/基础 .set）；"
                                + "请调用「创建不可变新版本」接口保留旧版本历史隔离。");
            }
            if (!executionChanged) {
                // Pure display/status/timeframe metadata update in place: preserve activeVersionId
                AlphaRsiDtos.EaProfileRecord metaUpdated = new AlphaRsiDtos.EaProfileRecord(
                        id, req.eaName().trim(), existing.symbol(), existing.magicNumber(),
                        existing.baseMq5Path(), existing.coreManifestSha256(),
                        existing.coreFiles(), existing.evolvableSlots(), existing.paramBounds(),
                        existing.baseSetContent(), existingSetSha, status,
                        createdAt, now, existing.activeVersionId(),
                        finalSupportedTfs, finalDefaultTf
                );
                AlphaRsiDtos.EaProfileRecord saved = store.upsertProfile(metaUpdated);
                if (saved.activeVersionId() == null) {
                    AlphaRsiDtos.StrategyVersionRecord ver = ensureVersionForProfile(saved);
                    return store.getProfile(id) != null ? store.getProfile(id) : new AlphaRsiDtos.EaProfileRecord(
                            saved.profileId(), saved.eaName(), saved.symbol(), saved.magicNumber(),
                            saved.baseMq5Path(), saved.coreManifestSha256(), saved.coreFiles(),
                            saved.evolvableSlots(), saved.paramBounds(), saved.baseSetContent(),
                            saved.baseSetSha256(), saved.status(), saved.createdAtUtcMs(), now,
                            ver != null ? ver.versionId() : null,
                            saved.supportedTimeframes(), saved.defaultTimeframe());
                }
                return saved;
            }
        }

        AlphaRsiDtos.EaProfileRecord rec = new AlphaRsiDtos.EaProfileRecord(
                id,
                req.eaName().trim(),
                symbol,
                req.magicNumber(),
                basePath,
                resolvedCoreSha,
                coreFiles,
                slots,
                bounds,
                setContent,
                baseSetSha,
                status,
                createdAt,
                now,
                null,
                finalSupportedTfs,
                finalDefaultTf
        );
        return store.inTransaction(() -> {
            store.upsertProfile(rec);
            Map<String, Object> manifest = buildCanonicalManifest(
                    basePath, resolvedCoreSha, coreFiles, slots, baseSetSha, searchSpaceSha);
            String manifestSha = computeCanonicalJsonSha256(manifest);
            AlphaRsiDtos.StrategyVersionRecord existingVer = store.findStrategyVersionByFingerprint(id, newFp);
            AlphaRsiDtos.StrategyVersionRecord ver;
            if (existingVer != null) {
                ver = existingVer;
            } else {
                int nextNo = store.nextStrategyVersionNo(id);
                ver = store.insertStrategyVersionIdempotent(new AlphaRsiDtos.StrategyVersionRecord(
                        "ver_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                        id,
                        nextNo,
                        existing != null ? existing.activeVersionId() : null,
                        null,
                        rec.eaName(),
                        rec.symbol(),
                        rec.magicNumber(),
                        rec.baseMq5Path(),
                        rec.coreManifestSha256(),
                        rec.coreFiles(),
                        rec.evolvableSlots(),
                        rec.paramBounds(),
                        rec.baseSetContent(),
                        rec.baseSetSha256(),
                        searchSpaceSha,
                        manifest,
                        manifestSha,
                        newFp,
                        existing == null ? "首次登记 EA 策略基线" : "未引用档案基线更新",
                        false,
                        now,
                        finalSupportedTfs,
                        finalDefaultTf
                ));
            }
            store.updateProfileActiveVersion(id, ver.versionId(), now);
            return new AlphaRsiDtos.EaProfileRecord(
                    rec.profileId(), rec.eaName(), rec.symbol(), rec.magicNumber(), rec.baseMq5Path(),
                    rec.coreManifestSha256(), rec.coreFiles(), rec.evolvableSlots(), rec.paramBounds(),
                    rec.baseSetContent(), rec.baseSetSha256(), rec.status(), rec.createdAtUtcMs(),
                    now, ver.versionId(), finalSupportedTfs, finalDefaultTf
            );
        });
    }

    static Map<String, Object> buildCanonicalManifest(
            String baseMq5Path,
            String coreManifestSha256,
            List<String> coreFiles,
            List<String> evolvableSlots,
            String baseSetSha256,
            String searchSpaceSha256) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schema", "alpha-rsi-strategy-manifest-v1");
        manifest.put("base_mq5_path", baseMq5Path == null ? "" : baseMq5Path.replace('\\', '/').trim());
        manifest.put("core_manifest_sha256", coreManifestSha256 == null ? "" : coreManifestSha256.trim().toLowerCase(Locale.ROOT));
        manifest.put("core_files", coreFiles == null ? List.of() : coreFiles.stream().map(s -> s.replace('\\', '/').trim()).sorted().toList());
        manifest.put("evolvable_slots", evolvableSlots == null ? List.of() : evolvableSlots.stream().map(s -> s.replace('\\', '/').trim()).sorted().toList());
        manifest.put("base_set_sha256", baseSetSha256 == null ? "" : baseSetSha256.trim().toLowerCase(Locale.ROOT));
        manifest.put("search_space_sha256", searchSpaceSha256 == null ? "" : searchSpaceSha256.trim().toLowerCase(Locale.ROOT));
        return manifest;
    }

    String computeCanonicalJsonSha256(Object obj) {
        try {
            Object canonical = canonicalizeForHash(obj);
            return sha256Hex(jsonMapper.writeValueAsString(canonical));
        } catch (Exception ex) {
            return sha256Hex(String.valueOf(obj));
        }
    }

    String computeVersionContentFingerprint(
            String symbol,
            Long magicNumber,
            String baseMq5Path,
            String coreManifestSha256,
            List<String> coreFiles,
            List<String> evolvableSlots,
            String baseSetSha256,
            String searchSpaceSha256) {
        Map<String, Object> fp = new LinkedHashMap<>();
        fp.put("symbol", symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT));
        fp.put("magic_number", magicNumber);
        fp.put("manifest", buildCanonicalManifest(
                baseMq5Path, coreManifestSha256, coreFiles, evolvableSlots, baseSetSha256, searchSpaceSha256));
        return computeCanonicalJsonSha256(fp);
    }

    static Map<String, Object> buildFrozenProfileSnapshot(AlphaRsiDtos.StrategyVersionRecord ver) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("versionId", ver.versionId());
        snap.put("versionNo", ver.versionNo());
        snap.put("profileId", ver.profileId());
        snap.put("eaName", ver.eaName());
        snap.put("symbol", ver.symbol());
        snap.put("magicNumber", ver.magicNumber());
        snap.put("baseMq5Path", ver.baseMq5Path());
        snap.put("coreManifestSha256", ver.coreManifestSha256());
        snap.put("coreFiles", ver.coreFiles() != null ? ver.coreFiles() : List.of());
        snap.put("evolvableSlots", ver.evolvableSlots() != null ? ver.evolvableSlots() : List.of());
        snap.put("paramBounds", ver.paramBounds() != null ? ver.paramBounds() : Map.of());
        snap.put("baseSetContent", ver.baseSetContent() != null ? ver.baseSetContent() : "");
        snap.put("baseSetSha256", ver.baseSetSha256());
        snap.put("searchSpaceSha256", ver.searchSpaceSha256());
        snap.put("manifestSha256", ver.manifestSha256());
        snap.put("contentFingerprint", ver.contentFingerprint());
        snap.put("supportedTimeframes", ver.supportedTimeframes() != null ? ver.supportedTimeframes() : List.of());
        snap.put("defaultTimeframe", ver.defaultTimeframe());
        return snap;
    }

    static AlphaRsiDtos.EaProfileRecord reconstructProfileFromFrozenSnapshot(
            String fallbackProfileId,
            Map<String, Object> snap) {
        if (snap == null || snap.isEmpty()) return null;
        String profileId = strVal(snap, "profileId", fallbackProfileId);
        String eaName = strVal(snap, "eaName", "");
        String symbol = strVal(snap, "symbol", "XAUUSD");
        Long magic = nullableLong(snap, "magicNumber");
        String basePath = strVal(snap, "baseMq5Path", "");
        String coreSha = strVal(snap, "coreManifestSha256", "");
        List<String> coreFiles = toStringList(snap.get("coreFiles"));
        List<String> slots = toStringList(snap.get("evolvableSlots"));
        Map<String, Object> bounds = asMap(snap.get("paramBounds"));
        String baseSet = snap.get("baseSetContent") instanceof String s ? s : "";
        String baseSetSha = strVal(snap, "baseSetSha256", sha256Hex(baseSet));
        String versionId = strVal(snap, "versionId", null);
        List<String> supportedTfs = toStringList(snap.get("supportedTimeframes"));
        String defaultTf = strVal(snap, "defaultTimeframe", null);
        return new AlphaRsiDtos.EaProfileRecord(
                profileId, eaName, symbol, magic, basePath, coreSha, coreFiles, slots, bounds,
                baseSet, baseSetSha, "ACTIVE", 0L, 0L, versionId, supportedTfs, defaultTf
        );
    }

    private static Object canonicalizeForHash(Object value) {
        if (value == null) return null;
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (var e : map.entrySet()) {
                sorted.put(String.valueOf(e.getKey()), canonicalizeForHash(e.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonicalizeForHash(item));
            }
            return out;
        }
        if (value instanceof Double d && Double.isFinite(d)) {
            return Math.rint(d) == d ? Long.valueOf((long) d.doubleValue()) : d;
        }
        return value;
    }

    public AlphaRsiDtos.HarnessConfig getHarnessConfig() {
        return harnessConfigStore.get();
    }

    public AlphaRsiDtos.HarnessConfig updateHarnessConfig(AlphaRsiDtos.HarnessConfig cfg) {
        return harnessConfigStore.update(cfg);
    }

    public AlphaRsiDtos.HarnessConfig reloadHarnessConfigFromDisk() {
        return harnessConfigStore.reloadFromDisk();
    }

    private static void validateNoPathTraversal(String raw, String field) {
        if (raw == null || raw.isBlank()) return;
        String norm = raw.replace('\\', '/');
        if (norm.contains("..")) {
            throw new BizException(ErrorCode.BAD_REQUEST, field + " 严禁包含路径穿越片段 (..): " + raw);
        }
    }

    static void validateRelativeProjectPath(String raw, String field) {
        validateNoPathTraversal(raw, field);
        if (raw == null || raw.isBlank()) return;
        String norm = raw.trim().replace('\\', '/');
        if (norm.startsWith("/") || norm.matches("^[A-Za-z]:.*")) {
            throw new BizException(ErrorCode.BAD_REQUEST, field + " 必须为相对 EA 根目录的路径，严禁绝对路径: " + raw);
        }
    }

    static Map<String, Object> sanitizeParamBounds(Map<String, Object> rawBounds) {
        if (rawBounds == null || rawBounds.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (var entry : rawBounds.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim();
            if (key.isEmpty()) continue;
            if (!key.matches("^[A-Za-z_][A-Za-z0-9_]{0,63}$")) {
                throw new BizException(ErrorCode.BAD_REQUEST, "参数标识符非法: " + key);
            }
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
            if (m.get("description") instanceof String desc && !desc.isBlank()) {
                clean.put("description", sanitizePromptText(desc, 160));
            }
            if (m.get("group") instanceof String grp && !grp.isBlank()) {
                clean.put("group", sanitizePromptText(grp, 64));
            }
            out.put(key, clean);
        }
        return out;
    }

    static String normalizeTimeframe(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_TIMEFRAMES.contains(norm)) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "不支持的 K 线周期: " + raw + "（仅支持 M1/M5/M10/M15/M30/H1/H4/D1）");
        }
        return norm;
    }

    static List<String> sanitizeSupportedTimeframes(List<String> raw, List<String> fallback) {
        if (raw == null || raw.isEmpty()) {
            return fallback != null ? List.copyOf(fallback) : List.of();
        }
        List<String> out = new ArrayList<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) continue;
            String norm = normalizeTimeframe(item, null);
            if (norm != null && !out.contains(norm)) {
                out.add(norm);
            }
        }
        return List.copyOf(out);
    }

    static String normalizeResearchMode(String raw) {
        if (raw == null || raw.isBlank()) return "AUTO";
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_RESEARCH_MODES.contains(norm)) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "不支持的 AI 研究模式: " + raw + "（仅支持 AUTO 或 GUIDED）");
        }
        return norm;
    }

    static String sanitizePromptText(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) return null;
        String cleaned = raw
                .replaceAll("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]", " ")
                .trim();
        if (cleaned.isEmpty()) return null;
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen) : cleaned;
    }

    static Double toFiniteDouble(Object val) {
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


    static Integer nullableInteger(Map<String, Object> m, String key) {
        Long val = nullableLong(m, key);
        return val != null ? val.intValue() : null;
    }


    static List<String> toStringList(Object raw) {
        if (raw instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }


    static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) return "BACKTEST";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        return ("LIVE".equals(u) || "DEMO".equals(u) || "BACKTEST".equals(u)) ? u : "BACKTEST";
    }

    static String normalizeDatasetRole(String raw) {
        if (raw == null || raw.isBlank()) return "UNASSIGNED";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (FORBIDDEN_ROLES.contains(u) || u.contains("HOLDOUT") || u.contains("BLIND")) {
            throw new BizException(ErrorCode.FORBIDDEN, "红线拦截：严禁导入或向 α-Rsi 归因/进化模块喂入 HOLDOUT 盲测数据。");
        }
        return Set.of("UNASSIGNED", "TRAIN", "VALID", "LIVE_OBS").contains(u) ? u : "UNASSIGNED";
    }

    double resolveSymbolPipSize(String symbol) {
        try {
            if (portalContext != null) {
                var reg = portalContext.loadRegistrySafe();
                if (reg != null) {
                    var spec = reg.find(symbol);
                    if (spec != null && spec.pipSize() > 0.0) {
                        return spec.pipSize();
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("Failed to load InstrumentRegistry for {}: {}", symbol, ex.getMessage());
        }
        throw new BizException(ErrorCode.BAD_REQUEST,
                "未在品种注册表中找到品种 " + symbol + " 的 pipSize，严禁默认套用黄金点值，请显式传入 pipSize 或在 instruments.yaml 注册该品种。");
    }

    static String resolveSessionBucket(int hourUtc) {
        if (hourUtc == 21 || hourUtc == 22) return "ROLLOVER";
        if (hourUtc >= 23 || hourUtc < 7) return "ASIA";
        if (hourUtc >= 7 && hourUtc < 9) return "LONDON_OPEN";
        if (hourUtc >= 9 && hourUtc < 13) return "LONDON_CORE";
        if (hourUtc >= 13 && hourUtc < 17) return "NY_OVERLAP";
        return "NY_LATE";
    }

    static String normalizeBaseUrl(String raw) {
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

    static String strVal(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    static long longVal(Map<String, Object> m, String k, long def) {
        Long v = nullableLong(m, k);
        return v != null ? v : def;
    }

    static int intVal(Map<String, Object> m, String k, int def) {
        Long v = nullableLong(m, k);
        return v != null ? v.intValue() : def;
    }

    static Long nullableLong(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        return Long.parseLong(s);
    }

    static Double nullableDouble(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null) return null;
        if (v instanceof Number n) return n.doubleValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        return Double.parseDouble(s);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> asListOfMaps(Object obj) {
        return obj instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    static String normalizeBrokerSymbol(String raw) {
        if (raw == null || raw.isBlank()) {
            return "XAUUSD";
        }
        String trimmed = raw.trim();
        int dot = trimmed.indexOf('.');
        if (dot > 0) {
            return trimmed.substring(0, dot).toUpperCase(Locale.ROOT) + trimmed.substring(dot);
        }
        return trimmed.toUpperCase(Locale.ROOT);
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "0".repeat(64);
        }
    }


    Map<String, Object> runMql5Audit(String source) {
        return AlphaRsiMql5AuditGuard.runMql5Audit(sidecarClient, source);
    }

    private String resolveCoreManifestSha256(String explicitSha, String baseMq5Path, List<String> coreFiles) {
        return AlphaRsiMql5AuditGuard.resolveCoreManifestSha256(properties, explicitSha, baseMq5Path, coreFiles);
    }

    AlphaRsiDtos.HarnessConfig effectiveCampaignPolicy(AlphaRsiDtos.CampaignRecord campaign) {
        return harnessConfigStore.effectiveCampaignPolicy(campaign);
    }

    static double doubleVal(Map<String, Object> m, String k, double def) {
        Double v = nullableDouble(m, k);
        return v != null ? v : def;
    }


    static double quantile(List<Double> sorted, double q) {
        if (sorted == null || sorted.isEmpty()) return 0.0;
        if (sorted.size() == 1) return round4(sorted.get(0));
        double pos = q * (sorted.size() - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        if (lo == hi) return round4(sorted.get(lo));
        double frac = pos - lo;
        return round4(sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * frac);
    }

    static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }

}
