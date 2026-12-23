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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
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
public class AlphaRsiPolicyGuard {

    private static final String HARNESS_CONFIG_FILE = "alpha-rsi-harness.yaml";
    private static final String HARNESS_CONFIG_KEY = "alpha_rsi_harness";
    static final Set<String> FORBIDDEN_ROLES = Set.of("HOLDOUT", "BLIND", "TEST_HOLDOUT");
    private static final Set<String> ALLOWED_PROVIDERS = Set.of(
            "auto", "deepseek", "dashscope", "openai", "openrouter", "ollama", "mock"
    );

    private static final java.util.regex.Pattern COMMENT_PATTERN =
            java.util.regex.Pattern.compile("//[^\\n]*|/\\*[\\s\\S]*?\\*/");
    private static final java.util.regex.Pattern RULE_NO_DLL =
            java.util.regex.Pattern.compile("#import\\s+\"[^\"]*\\.dll\"", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern RULE_NO_ESCAPE =
            java.util.regex.Pattern.compile("\\b(WebRequest|ShellExecute[AW]?|FileDelete|SendFTP|SendMail)\\s*\\(", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern RULE_NO_ORDER =
            java.util.regex.Pattern.compile("\\b(OrderSend|OrderSendAsync|PositionClose|CTrade)\\b");
    private static final java.util.regex.Pattern RULE_NO_MACRO =
            java.util.regex.Pattern.compile(
                    "#define\\s+\\w+\\s+[^\\n]*\\b(OrderSend|OrderSendAsync|PositionClose|CTrade|WebRequest|ShellExecute[AW]?|FileDelete|SendFTP|SendMail|iClose|iOpen|iHigh|iLow|iTime|CopyBuffer|CopyRates)\\b",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern RULE_NO_NEG_SHIFT =
            java.util.regex.Pattern.compile("\\b(iClose|iOpen|iHigh|iLow|iTime|CopyBuffer|CopyRates)\\s*\\([^;]*,\\s*-\\d+", java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern RULE_NO_ZERO_SHIFT =
            java.util.regex.Pattern.compile(
                    "\\b(?:iClose|iOpen|iHigh|iLow|iTime)\\s*\\(\\s*[^,;]+,\\s*[^,;]+,\\s*\\(?\\s*0\\s*\\)?\\s*\\)"
                            + "|\\b(?:CopyBuffer|CopyRates)\\s*\\(\\s*[^,;]+,\\s*[^,;]+,\\s*\\(?\\s*0\\s*\\)?\\s*,"
                            + "|\\b(?:iHighest|iLowest)\\s*\\(\\s*[^,;]+,\\s*[^,;]+,\\s*[^,;]+,\\s*[^,;]+,\\s*\\(?\\s*0\\s*\\)?\\s*\\)",
                    java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern RULE_NO_ABS_PRICE =
            java.util.regex.Pattern.compile(
                    "\\b(Bid|Ask|Close|iClose\\s*\\([^)]*\\)|SymbolInfoDouble\\s*\\([^)]*SYMBOL_(?:BID|ASK)[^)]*\\))\\s*"
                            + "(==|!=|>=|<=|>|<)\\s*[1-9]\\d{2,}(?:\\.\\d+)?\\b"
                            + "|\\b[1-9]\\d{2,}(?:\\.\\d+)?\\s*(==|!=|>=|<=|>|<)\\s*"
                            + "(Bid|Ask|Close|iClose\\s*\\([^)]*\\)|SymbolInfoDouble\\s*\\([^)]*SYMBOL_(?:BID|ASK)[^)]*\\))\\b",
                    java.util.regex.Pattern.DOTALL);

    private final AlphaRsiStore store;
    private final AlpharsixServerProperties properties;
    private final AlpharsixPortalContext portalContext;
    private final RestClient restClient;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();
    private final ObjectMapper yamlMapper = JsonYamlUtils.yamlMapper();
    private final AtomicReference<AlphaRsiDtos.HarnessConfig> harnessConfig = new AtomicReference<>(
            AlphaRsiDtos.HarnessConfig.defaults()
    );

    @Autowired
    public AlphaRsiPolicyGuard(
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

    public AlphaRsiDtos.HarnessConfig reloadHarnessConfigFromDisk() {
        AlphaRsiDtos.HarnessConfig reloaded = loadHarnessConfigSafe();
        harnessConfig.set(reloaded);
        return reloaded;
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
        double stressMult = cfg.slippageStressMultiplier() != null ? cfg.slippageStressMultiplier() : def.slippageStressMultiplier();
        double plateauPerturb = cfg.plateauPerturbRatio() != null ? cfg.plateauPerturbRatio() : def.plateauPerturbRatio();
        Map<String, String> cleanRoles = new LinkedHashMap<>();
        if (cfg.roleModels() != null) {
            for (String roleKey : List.of("analyst", "strategist", "critic", "reflector")) {
                String v = cfg.roleModels().get(roleKey);
                if (v != null && !v.isBlank()) {
                    cleanRoles.put(roleKey, v.trim());
                }
            }
        }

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
                Math.min(480, Math.max(10, maxWallMin)),
                round4(Math.min(5.0, Math.max(1.0, stressMult))),
                round4(Math.min(0.30, Math.max(0.05, plateauPerturb))),
                cleanRoles
        );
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

    static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "0".repeat(64);
        }
    }


    Map<String, Object> runMql5Audit(String source) {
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
        String cleaned = stripCommentsPreserveLines(source);
        List<String> violations = new ArrayList<>();
        if (RULE_NO_DLL.matcher(cleaned).find()) {
            violations.add("NO_DLL_IMPORT");
        }
        if (RULE_NO_ESCAPE.matcher(cleaned).find()) {
            violations.add("NO_EXTERNAL_ESCAPE");
        }
        if (RULE_NO_ORDER.matcher(cleaned).find()) {
            violations.add("NO_SLOT_ORDER_EXEC");
        }
        if (RULE_NO_MACRO.matcher(cleaned).find()) {
            violations.add("NO_MACRO_OBFUSCATION");
        }
        if (RULE_NO_NEG_SHIFT.matcher(cleaned).find()) {
            violations.add("NO_LOOKAHEAD_NEGATIVE_SHIFT");
        }
        if (RULE_NO_ZERO_SHIFT.matcher(cleaned).find()) {
            violations.add("NO_UNCLOSED_BAR_SHIFT_ZERO");
        }
        if (RULE_NO_ABS_PRICE.matcher(cleaned).find()) {
            violations.add("NO_ABSOLUTE_PRICE_HARDCODE");
        }
        return Map.of("passed", violations.isEmpty(), "violations", violations);
    }

    private static String stripCommentsPreserveLines(String source) {
        if (source == null || source.isEmpty()) return "";
        return COMMENT_PATTERN
                .matcher(source)
                .replaceAll(mr -> "\n".repeat((int) mr.group().chars().filter(ch -> ch == '\n').count()));
    }

    private String resolveCoreManifestSha256(String explicitSha, String baseMq5Path, List<String> coreFiles) {
        if (explicitSha != null && !explicitSha.isBlank()) {
            String normalized = explicitSha.trim().toLowerCase(Locale.ROOT);
            if (!normalized.matches("^[0-9a-f]{64}$")) {
                throw new BizException(ErrorCode.BAD_REQUEST,
                        "coreManifestSha256 必须为合法的 64 位十六进制 SHA-256 摘要（可由 MT5 主机执行 alpha_rsi_harness.py --print-core-sha 生成）");
            }
            return normalized;
        }
        String configuredRoot = properties != null ? properties.getRsiEaRootDir() : "";
        if (configuredRoot != null && !configuredRoot.isBlank()) {
            Path eaRoot = Path.of(configuredRoot.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(eaRoot)) {
                List<String> sorted = coreFiles.stream()
                        .map(p -> p.replace('\\', '/'))
                        .sorted()
                        .toList();
                try {
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    for (String rel : sorted) {
                        Path full = eaRoot.resolve(rel).toAbsolutePath().normalize();
                        if (!full.startsWith(eaRoot) || !Files.isRegularFile(full)) {
                            throw new BizException(ErrorCode.BAD_REQUEST,
                                    "本机 EA 根目录缺少或越界 Core/ 文件: " + rel + "，请确认文件存在或由 MT5 主机显式提交 coreManifestSha256");
                        }
                        String fileSha = HexFormat.of().formatHex(
                                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(full)));
                        md.update((rel + ":" + fileSha + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                    return HexFormat.of().formatHex(md.digest());
                } catch (BizException be) {
                    throw be;
                } catch (Exception ex) {
                    throw new BizException(ErrorCode.INTERNAL_ERROR, "计算本机 Core/ SHA-256 失败: " + ex.getMessage());
                }
            }
        }
        throw new BizException(ErrorCode.BAD_REQUEST,
                "跨主机部署无法在服务端直接读取 Core/ 文件：请在 Windows MT5 主机运行 alpha_rsi_harness.py --print-core-sha 获取 64 位 coreManifestSha256 并显式提交，或在服务端配置 alpharsix.server.rsi-ea-root-dir。");
    }


    AlphaRsiDtos.HarnessConfig effectiveCampaignPolicy(AlphaRsiDtos.CampaignRecord campaign) {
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
                live.maxWallTimeMin(),
                doubleVal(p, "slippage_stress_multiplier", live.slippageStressMultiplier() != null ? live.slippageStressMultiplier() : 1.5),
                doubleVal(p, "plateau_perturb_ratio", live.plateauPerturbRatio() != null ? live.plateauPerturbRatio() : 0.10),
                live.roleModels()
        ));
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
