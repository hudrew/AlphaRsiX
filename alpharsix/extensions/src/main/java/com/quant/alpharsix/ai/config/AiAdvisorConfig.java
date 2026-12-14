package com.quant.alpharsix.ai.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.quant.alpharsix.common.enums.Timeframe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Configuration model for alpharsix-ai (loaded from config/ai-advisor-default.yaml).
 * Supports multi-model profiles, per-task model routing, fallback failover,
 * isolated local secret resolution (config/ai-secrets.local.yaml), and full
 * backward compatibility with legacy dashscope/openai/ollama sections.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class AiAdvisorConfig {
    public static final Set<String> SUPPORTED_MODES = Set.of("off", "mock", "cache-only", "live");
    public static final Set<String> SUPPORTED_PROTOCOLS = Set.of("OPENAI_COMPATIBLE", "DASHSCOPE", "OLLAMA");
    public static final Set<String> SUPPORTED_RESPONSE_FORMATS = Set.of("AUTO", "JSON_SCHEMA", "JSON_OBJECT", "TEXT");

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    private String mode = "mock"; // off | mock | cache-only | live
    private String provider = "dashscope"; // Legacy field kept synced with active model vendor
    private String activeModelId = "";
    private String fallbackModelId = "";
    private String promptVersion = "v1.8-masked";
    private long timeoutMs = 2000L;
    private String cacheFilePath = "output/ai_cache.jsonl";

    private double grayZoneConfidenceMin = 0.45;
    private double grayZoneConfidenceMax = 0.72;
    private List<Timeframe> triggerOnHighTimeframeClose = new ArrayList<>(List.of(
            Timeframe.M15, Timeframe.M30, Timeframe.H1, Timeframe.H4, Timeframe.D1
    ));
    private boolean triggerOnMacroConflict = true;
    private boolean allowGrayZoneVeto = true;

    private TaskRoutes taskRoutes = new TaskRoutes();
    private List<ModelProfile> models = new ArrayList<>();

    // Legacy single-slot provider configs (kept for backward compatibility with older YAML files)
    private DashScopeProperties dashscope = new DashScopeProperties();
    private OpenAiProperties openai = new OpenAiProperties();
    private OllamaProperties ollama = new OllamaProperties();

    @JsonIgnore
    private Path sourceConfigPath;

    @JsonIgnore
    private Map<String, String> runtimeSecrets = new LinkedHashMap<>();

    public static AiAdvisorConfig defaults() {
        AiAdvisorConfig cfg = new AiAdvisorConfig();
        cfg.models = builtInDefaultModels();
        cfg.activeModelId = "dashscope-qwen-plus";
        cfg.ensureNormalized();
        return cfg;
    }

    public static AiAdvisorConfig loadYaml(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return defaults();
        }
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return defaults();
        }
        AiAdvisorConfig cfg = YAML_MAPPER.readValue(raw, AiAdvisorConfig.class);
        if (cfg == null) {
            return defaults();
        }
        cfg.sourceConfigPath = path;
        cfg.runtimeSecrets = AiSecretStore.load(AiSecretStore.defaultSecretPath(path));
        cfg.ensureNormalized();
        return cfg;
    }

    public static void saveYamlAtomic(Path path, AiAdvisorConfig config) throws IOException {
        if (config == null) {
            throw new IllegalArgumentException("AI config cannot be null");
        }
        config.ensureNormalized();
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String yaml = "# AI Cognitive Advisor Configuration (alpharsix-ai: Spring AI Alibaba 2.0 + LangChain4j)\n"
                + "# Local direct-entered API keys are stored separately in ai-secrets.local.yaml (gitignored).\n"
                + YAML_MAPPER.writeValueAsString(config);
        Path tmp = (parent != null ? parent : Path.of("."))
                .resolve("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, yaml, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static List<ModelProfile> builtInDefaultModels() {
        List<ModelProfile> list = new ArrayList<>();
        list.add(ModelProfile.of(
                "dashscope-qwen-plus",
                "通义千问 Qwen-Plus (DashScope)",
                "DASHSCOPE",
                "dashscope",
                true,
                "qwen-plus",
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "",
                "DASHSCOPE_API_KEY",
                0.1,
                null,
                1024,
                0L,
                0,
                "AUTO",
                "阿里云百炼主力模型，低延迟适合灰区复核与常规结构分析"
        ));
        list.add(ModelProfile.of(
                "deepseek-chat",
                "DeepSeek-V3 (OpenAI 兼容)",
                "OPENAI_COMPATIBLE",
                "deepseek",
                true,
                "deepseek-chat",
                "https://api.deepseek.com/v1",
                "",
                "DEEPSEEK_API_KEY",
                0.1,
                null,
                1536,
                0L,
                0,
                "JSON_OBJECT",
                "高性价比中文金融研判模型，支持配置为三盘前瞻或备选降级模型"
        ));
        list.add(ModelProfile.of(
                "ollama-qwen25",
                "本地 Ollama Qwen2.5 14B",
                "OLLAMA",
                "ollama",
                true,
                "qwen2.5:14b",
                "http://127.0.0.1:11434",
                "OLLAMA_BASE_URL",
                "",
                0.1,
                null,
                1024,
                0L,
                0,
                "AUTO",
                "零 API Key 本地私有化推理模型，适合完全离线环境"
        ));
        return list;
    }

    public static List<VendorPreset> builtInVendorPresets() {
        return List.of(
                new VendorPreset("dashscope", "通义千问 (DashScope)", "DASHSCOPE",
                        "https://dashscope.aliyuncs.com/compatible-mode/v1", "", "DASHSCOPE_API_KEY", "AUTO",
                        List.of("qwen-plus", "qwen-max", "qwen-turbo", "qwq-plus", "qwen3-max"),
                        "阿里云百炼 OpenAI 兼容接口，中文金融结构理解稳定"),
                new VendorPreset("deepseek", "DeepSeek 官方 API", "OPENAI_COMPATIBLE",
                        "https://api.deepseek.com/v1", "", "DEEPSEEK_API_KEY", "JSON_OBJECT",
                        List.of("deepseek-chat", "deepseek-reasoner"),
                        "高性价比推理与中文研判，建议 deepseek-chat 跑实时复核、deepseek-reasoner 跑三盘前瞻"),
                new VendorPreset("openai", "OpenAI 官方 API", "OPENAI_COMPATIBLE",
                        "https://api.openai.com/v1", "", "OPENAI_API_KEY", "AUTO",
                        List.of("gpt-4o-mini", "gpt-4.1-mini", "gpt-4.1", "o4-mini"),
                        "原生 OpenAI 端点，支持完整 Structured Output"),
                new VendorPreset("zhipu", "智谱清言 (BigModel)", "OPENAI_COMPATIBLE",
                        "https://open.bigmodel.cn/api/paas/v4", "", "ZHIPU_API_KEY", "JSON_OBJECT",
                        List.of("glm-4-plus", "glm-4-air", "glm-4-flash"),
                        "智谱 OpenAI 兼容协议，GLM-4-Flash 适合高频低成本评估"),
                new VendorPreset("moonshot", "Moonshot Kimi", "OPENAI_COMPATIBLE",
                        "https://api.moonshot.cn/v1", "", "MOONSHOT_API_KEY", "JSON_OBJECT",
                        List.of("kimi-k2-0711-preview", "moonshot-v1-8k", "moonshot-v1-32k"),
                        "长上下文宏观盘前分析能力强"),
                new VendorPreset("openrouter", "OpenRouter 聚合网关", "OPENAI_COMPATIBLE",
                        "https://openrouter.ai/api/v1", "", "OPENROUTER_API_KEY", "AUTO",
                        List.of("openai/gpt-4o-mini", "anthropic/claude-3.5-sonnet", "google/gemini-2.5-flash", "deepseek/deepseek-chat-v3-0324"),
                        "统一网关接入全球主流模型，支持拉取完整模型目录"),
                new VendorPreset("ollama", "本地 Ollama 私有部署", "OLLAMA",
                        "http://127.0.0.1:11434", "OLLAMA_BASE_URL", "", "AUTO",
                        List.of("qwen2.5:14b", "qwen2.5:7b", "deepseek-r1:14b", "llama3.1:8b"),
                        "免 API Key 本地私有推理，支持自动拉取本机已下载模型 (/api/tags)"),
                new VendorPreset("custom", "自定义 OpenAI 兼容端点", "OPENAI_COMPATIBLE",
                        "https://api.siliconflow.cn/v1", "", "OPENAI_API_KEY", "AUTO",
                        List.of(),
                        "兼容 OneAPI / NewAPI / SiliconFlow / vLLM / LiteLLM 等任意 OpenAI 协议服务")
        );
    }

    /**
     * Validates all settings and migrates legacy single-slot fields when {@code models} is absent.
     */
    public void ensureNormalized() {
        mode = (mode == null || mode.isBlank()) ? "mock" : mode.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_MODES.contains(mode)) {
            throw new IllegalArgumentException("不支持的 AI 运行模式: " + mode + "（支持: " + SUPPORTED_MODES + "）");
        }
        if (promptVersion == null || promptVersion.isBlank()) {
            promptVersion = "v1.8-masked";
        } else {
            promptVersion = promptVersion.trim();
        }
        if (timeoutMs < 100L || timeoutMs > 120_000L) {
            throw new IllegalArgumentException("timeoutMs 必须在 100 ~ 120000 ms 之间");
        }
        if (grayZoneConfidenceMin < 0.0 || grayZoneConfidenceMin > 1.0
                || grayZoneConfidenceMax < 0.0 || grayZoneConfidenceMax > 1.0
                || grayZoneConfidenceMin > grayZoneConfidenceMax) {
            throw new IllegalArgumentException("灰区置信度区间无效，必须满足 0 <= min <= max <= 1");
        }
        if (triggerOnHighTimeframeClose == null) {
            triggerOnHighTimeframeClose = new ArrayList<>();
        }
        if (dashscope == null) dashscope = new DashScopeProperties();
        if (openai == null) openai = new OpenAiProperties();
        if (ollama == null) ollama = new OllamaProperties();
        if (taskRoutes == null) taskRoutes = new TaskRoutes();
        if (runtimeSecrets == null) runtimeSecrets = new LinkedHashMap<>();

        // Legacy migration: populate models list from dashscope/openai/ollama when missing
        if (models == null || models.isEmpty()) {
            models = migrateLegacyModels();
            if (activeModelId == null || activeModelId.isBlank() || findModel(activeModelId).isEmpty()) {
                String legProv = provider == null ? "dashscope" : provider.trim().toLowerCase(Locale.ROOT);
                activeModelId = switch (legProv) {
                    case "openai" -> "openai-default";
                    case "ollama" -> "ollama-local";
                    default -> "dashscope-qwen-plus";
                };
            }
        }

        Set<String> seenIds = new HashSet<>();
        List<ModelProfile> normalized = new ArrayList<>();
        for (ModelProfile m : models) {
            if (m == null) continue;
            m.validateAndNormalize();
            if (!seenIds.add(m.getId())) {
                throw new IllegalArgumentException("重复的 AI 模型配置 ID: " + m.getId());
            }
            normalized.add(m);
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("至少需要保留一个 AI 模型配置档案");
        }
        this.models = normalized;

        // Normalize activeModelId
        if (activeModelId == null || activeModelId.isBlank() || findModel(activeModelId).isEmpty()) {
            activeModelId = normalized.stream()
                    .filter(ModelProfile::isEnabled)
                    .map(ModelProfile::getId)
                    .findFirst()
                    .orElse(normalized.get(0).getId());
        } else {
            activeModelId = activeModelId.trim().toLowerCase(Locale.ROOT);
        }

        // Normalize fallbackModelId
        if (fallbackModelId == null || fallbackModelId.isBlank()) {
            fallbackModelId = "";
        } else {
            fallbackModelId = fallbackModelId.trim().toLowerCase(Locale.ROOT);
            if (findModel(fallbackModelId).isEmpty() || fallbackModelId.equals(activeModelId)) {
                fallbackModelId = "";
            }
        }

        // Normalize task routes (clear dangling IDs silently so deletions never break config)
        taskRoutes.setAlpharsixReviewModelId(normalizeOptionalRouteId(taskRoutes.getAlpharsixReviewModelId()));
        taskRoutes.setNewsImpactModelId(normalizeOptionalRouteId(taskRoutes.getNewsImpactModelId()));
        taskRoutes.setSessionBriefingModelId(normalizeOptionalRouteId(taskRoutes.getSessionBriefingModelId()));
        taskRoutes.setMt5BacktestReviewModelId(normalizeOptionalRouteId(taskRoutes.getMt5BacktestReviewModelId()));

        // Keep legacy provider field synced with active profile for backward-compatible readers
        findModel(activeModelId).ifPresent(active -> {
            if (!"mock".equalsIgnoreCase(this.provider)) {
                this.provider = active.getVendor();
            }
        });
    }

    private List<ModelProfile> migrateLegacyModels() {
        List<ModelProfile> migrated = new ArrayList<>();
        migrated.add(ModelProfile.of(
                "dashscope-qwen-plus",
                "通义千问 (" + dashscope.getModel() + ")",
                "DASHSCOPE",
                "dashscope",
                true,
                dashscope.getModel(),
                dashscope.getBaseUrl(),
                "",
                dashscope.getApiKeyEnv(),
                dashscope.getTemperature(),
                null,
                1024,
                0L,
                0,
                "AUTO",
                "从旧版 dashscope 配置自动迁移"
        ));
        String openaiVendor = openai.getBaseUrl() != null && openai.getBaseUrl().toLowerCase(Locale.ROOT).contains("deepseek")
                ? "deepseek" : "openai";
        migrated.add(ModelProfile.of(
                "openai-default",
                "OpenAI / DeepSeek (" + openai.getModel() + ")",
                "OPENAI_COMPATIBLE",
                openaiVendor,
                true,
                openai.getModel(),
                openai.getBaseUrl(),
                "",
                openai.getApiKeyEnv(),
                openai.getTemperature(),
                null,
                1536,
                0L,
                0,
                "AUTO",
                "从旧版 openai 配置自动迁移"
        ));
        migrated.add(ModelProfile.of(
                "ollama-local",
                "本地 Ollama (" + ollama.getModel() + ")",
                "OLLAMA",
                "ollama",
                true,
                ollama.getModel(),
                ollama.getDefaultBaseUrl(),
                ollama.getBaseUrlEnv(),
                "",
                ollama.getTemperature(),
                null,
                1024,
                0L,
                0,
                "AUTO",
                "从旧版 ollama 配置自动迁移"
        ));
        return migrated;
    }

    private String normalizeOptionalRouteId(String id) {
        if (id == null || id.isBlank()) {
            return "";
        }
        String key = id.trim().toLowerCase(Locale.ROOT);
        return findModel(key).isPresent() ? key : "";
    }

    public Optional<ModelProfile> findModel(String id) {
        if (id == null || id.isBlank() || models == null) {
            return Optional.empty();
        }
        String key = id.trim().toLowerCase(Locale.ROOT);
        for (ModelProfile m : models) {
            if (m != null && m.getId() != null && m.getId().equalsIgnoreCase(key)) {
                return Optional.of(m);
            }
        }
        return Optional.empty();
    }

    public Optional<ModelProfile> resolveActiveModel() {
        if (models == null || models.isEmpty()) {
            ensureNormalized();
        }
        Optional<ModelProfile> active = findModel(activeModelId).filter(ModelProfile::isEnabled);
        if (active.isPresent()) {
            return active;
        }
        return models.stream().filter(ModelProfile::isEnabled).findFirst()
                .or(() -> models.isEmpty() ? Optional.empty() : Optional.of(models.get(0)));
    }

    public Optional<ModelProfile> resolveModelForTask(AiTaskType taskType) {
        if (models == null || models.isEmpty()) {
            ensureNormalized();
        }
        String routedId = "";
        if (taskRoutes != null && taskType != null) {
            routedId = switch (taskType) {
                case ALPHARSIX_REVIEW -> taskRoutes.getAlpharsixReviewModelId();
                case NEWS_IMPACT -> taskRoutes.getNewsImpactModelId();
                case SESSION_BRIEFING -> taskRoutes.getSessionBriefingModelId();
                case MT5_BACKTEST_REVIEW -> taskRoutes.getMt5BacktestReviewModelId();
            };
        }
        if (routedId != null && !routedId.isBlank()) {
            Optional<ModelProfile> routed = findModel(routedId).filter(ModelProfile::isEnabled);
            if (routed.isPresent()) {
                return routed;
            }
        }
        return resolveActiveModel();
    }

    public Optional<ModelProfile> resolveFallbackModel(String primaryModelId) {
        if (fallbackModelId == null || fallbackModelId.isBlank()) {
            return Optional.empty();
        }
        if (primaryModelId != null && fallbackModelId.equalsIgnoreCase(primaryModelId)) {
            return Optional.empty();
        }
        return findModel(fallbackModelId).filter(ModelProfile::isEnabled);
    }

    public String resolveApiKeyFor(ModelProfile profile) {
        if (profile == null) {
            return "";
        }
        return profile.resolveApiKey(runtimeSecrets);
    }

    public String resolveApiKeySourceFor(ModelProfile profile) {
        if (profile == null) {
            return "NONE";
        }
        return profile.resolveApiKeySource(runtimeSecrets);
    }

    public boolean isModelCredentialReady(ModelProfile profile) {
        if (profile == null) {
            return false;
        }
        if ("OLLAMA".equalsIgnoreCase(profile.getProtocol())) {
            return !profile.resolveBaseUrl().isBlank();
        }
        return !resolveApiKeyFor(profile).isBlank();
    }

    public String effectiveModelName() {
        return effectiveModelName(AiTaskType.ALPHARSIX_REVIEW);
    }

    public String effectiveModelName(AiTaskType taskType) {
        if ("mock".equalsIgnoreCase(mode) || "mock".equalsIgnoreCase(provider)) {
            return "mock-deterministic-v1.8";
        }
        if ("off".equalsIgnoreCase(mode)) {
            return "quant-only";
        }
        return resolveModelForTask(taskType)
                .map(ModelProfile::getModelName)
                .orElse("mock-deterministic-v1.8");
    }

    public String effectiveProviderName(AiTaskType taskType) {
        if ("mock".equalsIgnoreCase(mode) || "mock".equalsIgnoreCase(provider)) {
            return "mock";
        }
        if ("off".equalsIgnoreCase(mode)) {
            return "off";
        }
        return resolveModelForTask(taskType)
                .map(ModelProfile::getVendor)
                .orElse(provider != null ? provider : "mock");
    }

    public AiAdvisorConfig withRuntimeSecret(String modelId, String apiKey) {
        if (runtimeSecrets == null) {
            runtimeSecrets = new LinkedHashMap<>();
        }
        if (modelId != null && !modelId.isBlank()) {
            if (apiKey == null || apiKey.isBlank()) {
                runtimeSecrets.remove(modelId.trim().toLowerCase(Locale.ROOT));
            } else {
                runtimeSecrets.put(modelId.trim().toLowerCase(Locale.ROOT), apiKey.trim());
            }
        }
        return this;
    }

    @JsonIgnore
    public Path getSourceConfigPath() {
        return sourceConfigPath;
    }

    @JsonIgnore
    public void setSourceConfigPath(Path sourceConfigPath) {
        this.sourceConfigPath = sourceConfigPath;
    }

    @JsonIgnore
    public Map<String, String> getRuntimeSecrets() {
        return runtimeSecrets;
    }

    @JsonIgnore
    public void setRuntimeSecrets(Map<String, String> runtimeSecrets) {
        this.runtimeSecrets = runtimeSecrets == null ? new LinkedHashMap<>() : new LinkedHashMap<>(runtimeSecrets);
    }

    public record VendorPreset(
            String vendor,
            String label,
            String protocol,
            String defaultBaseUrl,
            String defaultBaseUrlEnv,
            String defaultApiKeyEnv,
            String defaultResponseFormat,
            List<String> suggestedModels,
            String description
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TaskRoutes {
        private String alpharsixReviewModelId = "";
        private String newsImpactModelId = "";
        private String sessionBriefingModelId = "";
        private String mt5BacktestReviewModelId = "";

        public String getAlpharsixReviewModelId() { return alpharsixReviewModelId; }
        public void setAlpharsixReviewModelId(String alpharsixReviewModelId) {
            this.alpharsixReviewModelId = alpharsixReviewModelId == null ? "" : alpharsixReviewModelId.trim();
        }
        public String getNewsImpactModelId() { return newsImpactModelId; }
        public void setNewsImpactModelId(String newsImpactModelId) {
            this.newsImpactModelId = newsImpactModelId == null ? "" : newsImpactModelId.trim();
        }
        public String getSessionBriefingModelId() { return sessionBriefingModelId; }
        public void setSessionBriefingModelId(String sessionBriefingModelId) {
            this.sessionBriefingModelId = sessionBriefingModelId == null ? "" : sessionBriefingModelId.trim();
        }
        public String getMt5BacktestReviewModelId() { return mt5BacktestReviewModelId; }
        public void setMt5BacktestReviewModelId(String mt5BacktestReviewModelId) {
            this.mt5BacktestReviewModelId = mt5BacktestReviewModelId == null ? "" : mt5BacktestReviewModelId.trim();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ModelProfile {
        private String id;
        private String name;
        private String protocol = "OPENAI_COMPATIBLE"; // OPENAI_COMPATIBLE | DASHSCOPE | OLLAMA
        private String vendor = "custom";
        private boolean enabled = true;
        private String modelName = "";
        private String baseUrl = "";
        private String baseUrlEnv = "";
        private String apiKeyEnv = "";
        private double temperature = 0.1;
        private Double topP;
        private Integer maxTokens = 1024;
        private long timeoutMs = 0L; // <= 0 inherits global timeoutMs
        private int maxRetries = 0;
        private String responseFormat = "AUTO"; // AUTO | JSON_SCHEMA | JSON_OBJECT | TEXT
        private String notes = "";

        public static ModelProfile of(
                String id,
                String name,
                String protocol,
                String vendor,
                boolean enabled,
                String modelName,
                String baseUrl,
                String baseUrlEnv,
                String apiKeyEnv,
                double temperature,
                Double topP,
                Integer maxTokens,
                long timeoutMs,
                int maxRetries,
                String responseFormat,
                String notes
        ) {
            ModelProfile p = new ModelProfile();
            p.setId(id);
            p.setName(name);
            p.setProtocol(protocol);
            p.setVendor(vendor);
            p.setEnabled(enabled);
            p.setModelName(modelName);
            p.setBaseUrl(baseUrl);
            p.setBaseUrlEnv(baseUrlEnv);
            p.setApiKeyEnv(apiKeyEnv);
            p.setTemperature(temperature);
            p.setTopP(topP);
            p.setMaxTokens(maxTokens);
            p.setTimeoutMs(timeoutMs);
            p.setMaxRetries(maxRetries);
            p.setResponseFormat(responseFormat);
            p.setNotes(notes);
            return p;
        }

        public void validateAndNormalize() {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("模型配置 ID 不能为空");
            }
            id = id.trim().toLowerCase(Locale.ROOT);
            if (!id.matches("[a-z0-9][a-z0-9_-]{1,47}")) {
                throw new IllegalArgumentException("模型配置 ID 仅支持 2~48 位小写字母、数字、连字符或下划线: " + id);
            }
            name = (name == null || name.isBlank()) ? id : name.trim();
            protocol = (protocol == null || protocol.isBlank()) ? "OPENAI_COMPATIBLE" : protocol.trim().toUpperCase(Locale.ROOT);
            if (!SUPPORTED_PROTOCOLS.contains(protocol)) {
                throw new IllegalArgumentException("不支持的模型协议: " + protocol + "（支持: " + SUPPORTED_PROTOCOLS + "）");
            }
            vendor = (vendor == null || vendor.isBlank())
                    ? ("OLLAMA".equals(protocol) ? "ollama" : ("DASHSCOPE".equals(protocol) ? "dashscope" : "custom"))
                    : vendor.trim().toLowerCase(Locale.ROOT);
            if (modelName == null || modelName.isBlank()) {
                throw new IllegalArgumentException("模型名称 (modelName) 不能为空: " + id);
            }
            modelName = modelName.trim();
            baseUrl = baseUrl == null ? "" : baseUrl.trim();
            while (baseUrl.endsWith("/") && baseUrl.length() > 8) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            }
            baseUrlEnv = baseUrlEnv == null ? "" : baseUrlEnv.trim();
            if (baseUrl.isBlank() && baseUrlEnv.isBlank()) {
                throw new IllegalArgumentException("模型端点 baseUrl 不能为空: " + id);
            }
            if (!baseUrl.isBlank() && !baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                throw new IllegalArgumentException("baseUrl 必须以 http:// 或 https:// 开头: " + id);
            }
            apiKeyEnv = apiKeyEnv == null ? "" : apiKeyEnv.trim();
            if (Double.isNaN(temperature) || temperature < 0.0 || temperature > 2.0) {
                throw new IllegalArgumentException("temperature 必须在 0.0 ~ 2.0 之间: " + id);
            }
            if (topP != null && (Double.isNaN(topP) || topP <= 0.0 || topP > 1.0)) {
                throw new IllegalArgumentException("topP 必须在 (0.0, 1.0] 之间: " + id);
            }
            if (maxTokens != null && (maxTokens < 128 || maxTokens > 32768)) {
                throw new IllegalArgumentException("maxTokens 必须在 128 ~ 32768 之间: " + id);
            }
            if (timeoutMs < 0L || timeoutMs > 120_000L) {
                throw new IllegalArgumentException("timeoutMs 必须在 0 ~ 120000 ms 之间（0 表示继承全局）: " + id);
            }
            if (maxRetries < 0 || maxRetries > 2) {
                throw new IllegalArgumentException("maxRetries 必须在 0 ~ 2 之间: " + id);
            }
            responseFormat = (responseFormat == null || responseFormat.isBlank())
                    ? "AUTO" : responseFormat.trim().toUpperCase(Locale.ROOT);
            if (!SUPPORTED_RESPONSE_FORMATS.contains(responseFormat)) {
                throw new IllegalArgumentException("不支持的 responseFormat: " + responseFormat);
            }
            notes = notes == null ? "" : notes.trim();
        }

        @JsonIgnore
        public String resolveBaseUrl() {
            if (baseUrlEnv != null && !baseUrlEnv.isBlank()) {
                String env = System.getenv(baseUrlEnv.trim());
                if (env != null && !env.isBlank()) {
                    String trimmed = env.trim();
                    while (trimmed.endsWith("/") && trimmed.length() > 8) {
                        trimmed = trimmed.substring(0, trimmed.length() - 1);
                    }
                    return trimmed;
                }
            }
            return baseUrl == null ? "" : baseUrl.trim();
        }

        @JsonIgnore
        public String resolveApiKey(Map<String, String> localSecrets) {
            if (localSecrets != null && id != null) {
                String local = localSecrets.get(id.trim().toLowerCase(Locale.ROOT));
                if (local != null && !local.isBlank()) {
                    return local.trim();
                }
            }
            if (apiKeyEnv != null && !apiKeyEnv.isBlank()) {
                String env = System.getenv(apiKeyEnv.trim());
                if (env != null && !env.isBlank()) {
                    return env.trim();
                }
            }
            return "";
        }

        @JsonIgnore
        public String resolveApiKeySource(Map<String, String> localSecrets) {
            if (localSecrets != null && id != null) {
                String local = localSecrets.get(id.trim().toLowerCase(Locale.ROOT));
                if (local != null && !local.isBlank()) {
                    return "LOCAL_SECRET";
                }
            }
            if (apiKeyEnv != null && !apiKeyEnv.isBlank()) {
                String env = System.getenv(apiKeyEnv.trim());
                if (env != null && !env.isBlank()) {
                    return "ENV";
                }
            }
            return "OLLAMA".equalsIgnoreCase(protocol) ? "OPTIONAL" : "NONE";
        }

        @JsonIgnore
        public long effectiveTimeoutMs(long globalTimeoutMs) {
            return timeoutMs > 0L ? timeoutMs : Math.max(100L, globalTimeoutMs);
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getProtocol() { return protocol; }
        public void setProtocol(String protocol) { this.protocol = protocol; }
        public String getVendor() { return vendor; }
        public void setVendor(String vendor) { this.vendor = vendor; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getModelName() { return modelName; }
        public void setModelName(String modelName) { this.modelName = modelName; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getBaseUrlEnv() { return baseUrlEnv; }
        public void setBaseUrlEnv(String baseUrlEnv) { this.baseUrlEnv = baseUrlEnv; }
        public String getApiKeyEnv() { return apiKeyEnv; }
        public void setApiKeyEnv(String apiKeyEnv) { this.apiKeyEnv = apiKeyEnv; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
        public Double getTopP() { return topP; }
        public void setTopP(Double topP) { this.topP = topP; }
        public Integer getMaxTokens() { return maxTokens; }
        public void setMaxTokens(Integer maxTokens) { this.maxTokens = maxTokens; }
        public long getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(long timeoutMs) { this.timeoutMs = timeoutMs; }
        public int getMaxRetries() { return maxRetries; }
        public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
        public String getResponseFormat() { return responseFormat; }
        public void setResponseFormat(String responseFormat) { this.responseFormat = responseFormat; }
        public String getNotes() { return notes; }
        public void setNotes(String notes) { this.notes = notes; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OpenAiProperties {
        private String model = "deepseek-chat";
        private String apiKeyEnv = "OPENAI_API_KEY";
        private String baseUrl = "https://api.openai.com/v1";
        private double temperature = 0.1;

        public String resolveApiKey() {
            String val = apiKeyEnv != null ? System.getenv(apiKeyEnv) : null;
            return val == null ? "" : val.trim();
        }

        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getApiKeyEnv() { return apiKeyEnv; }
        public void setApiKeyEnv(String apiKeyEnv) { this.apiKeyEnv = apiKeyEnv; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OllamaProperties {
        private String model = "qwen2.5:14b";
        private String baseUrlEnv = "OLLAMA_BASE_URL";
        private String defaultBaseUrl = "http://localhost:11434";
        private double temperature = 0.1;

        public String resolveBaseUrl() {
            String env = baseUrlEnv != null ? System.getenv(baseUrlEnv) : null;
            return (env != null && !env.isBlank()) ? env.trim() : defaultBaseUrl;
        }

        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getBaseUrlEnv() { return baseUrlEnv; }
        public void setBaseUrlEnv(String baseUrlEnv) { this.baseUrlEnv = baseUrlEnv; }
        public String getDefaultBaseUrl() { return defaultBaseUrl; }
        public void setDefaultBaseUrl(String defaultBaseUrl) { this.defaultBaseUrl = defaultBaseUrl; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
    }

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }
    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getActiveModelId() { return activeModelId; }
    public void setActiveModelId(String activeModelId) { this.activeModelId = activeModelId; }
    public String getFallbackModelId() { return fallbackModelId; }
    public void setFallbackModelId(String fallbackModelId) { this.fallbackModelId = fallbackModelId; }
    public String getPromptVersion() { return promptVersion; }
    public void setPromptVersion(String promptVersion) { this.promptVersion = promptVersion; }
    public long getTimeoutMs() { return timeoutMs; }
    public void setTimeoutMs(long timeoutMs) { this.timeoutMs = timeoutMs; }
    public String getCacheFilePath() { return cacheFilePath; }
    public void setCacheFilePath(String cacheFilePath) { this.cacheFilePath = cacheFilePath; }
    public double getGrayZoneConfidenceMin() { return grayZoneConfidenceMin; }
    public void setGrayZoneConfidenceMin(double grayZoneConfidenceMin) { this.grayZoneConfidenceMin = grayZoneConfidenceMin; }
    public double getGrayZoneConfidenceMax() { return grayZoneConfidenceMax; }
    public void setGrayZoneConfidenceMax(double grayZoneConfidenceMax) { this.grayZoneConfidenceMax = grayZoneConfidenceMax; }
    public List<Timeframe> getTriggerOnHighTimeframeClose() { return triggerOnHighTimeframeClose; }
    public void setTriggerOnHighTimeframeClose(List<Timeframe> triggerOnHighTimeframeClose) {
        this.triggerOnHighTimeframeClose = triggerOnHighTimeframeClose == null ? new ArrayList<>() : new ArrayList<>(triggerOnHighTimeframeClose);
    }
    public boolean isTriggerOnMacroConflict() { return triggerOnMacroConflict; }
    public void setTriggerOnMacroConflict(boolean triggerOnMacroConflict) { this.triggerOnMacroConflict = triggerOnMacroConflict; }
    public boolean isAllowGrayZoneVeto() { return allowGrayZoneVeto; }
    public void setAllowGrayZoneVeto(boolean allowGrayZoneVeto) { this.allowGrayZoneVeto = allowGrayZoneVeto; }
    public TaskRoutes getTaskRoutes() { return taskRoutes; }
    public void setTaskRoutes(TaskRoutes taskRoutes) { this.taskRoutes = taskRoutes == null ? new TaskRoutes() : taskRoutes; }
    public List<ModelProfile> getModels() { return models; }
    public void setModels(List<ModelProfile> models) { this.models = models == null ? new ArrayList<>() : new ArrayList<>(models); }
    public DashScopeProperties getDashscope() { return dashscope; }
    public void setDashscope(DashScopeProperties dashscope) { this.dashscope = dashscope; }
    public OpenAiProperties getOpenai() { return openai; }
    public void setOpenai(OpenAiProperties openai) { this.openai = openai; }
    public OllamaProperties getOllama() { return ollama; }
    public void setOllama(OllamaProperties ollama) { this.ollama = ollama; }
}
