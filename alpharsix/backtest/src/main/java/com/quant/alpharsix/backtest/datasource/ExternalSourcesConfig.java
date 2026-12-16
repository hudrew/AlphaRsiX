package com.quant.alpharsix.backtest.datasource;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Unified External API Configuration persisted to config/external-sources.yaml,
 * with direct-entered sensitive keys/secrets isolated in gitignored config/external-secrets.local.yaml.
 * Covers:
 *  - Global outbound proxy policy (ENV / CUSTOM / DIRECT + NO_PROXY + connectTimeout)
 *  - Cross-asset macro factor sources (multi-source + real-time switch + auto-failover + TTL)
 *  - Economic calendar external feeds (multi-source + real-time switch + auto-failover + fallback-to-seed)
 *  - Multi-channel outbound webhooks (DingTalk / Feishu / WeCom / Generic + failover alerts)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class ExternalSourcesConfig {
    private static final ObjectMapper YAML_MAPPER = com.quant.alpharsix.ai.util.JsonYamlMappers.yaml();

    public static final Set<String> PROXY_MODES = Set.of("ENV", "CUSTOM", "DIRECT");
    public static final Set<String> PROXY_POLICIES = Set.of("AUTO", "DIRECT", "PROXY");
    public static final Set<String> MACRO_TYPES = Set.of("YAHOO_FINANCE", "EASTMONEY", "CUSTOM_HTTP");
    public static final Set<String> CALENDAR_TYPES = Set.of("FOREX_FACTORY_JSON", "MT5_LOCAL", "EASTMONEY_CALENDAR", "CUSTOM_JSON");
    public static final Set<String> WEBHOOK_PROVIDERS = Set.of("GENERIC", "DINGTALK", "FEISHU", "WECOM", "TELEGRAM", "SMTP");

    private ProxyConfig proxy = ProxyConfig.defaults();
    private MacroSourcesConfig macro = MacroSourcesConfig.defaults();
    private CalendarSourcesConfig calendar = CalendarSourcesConfig.defaults();
    private WebhookChannelsConfig webhooks = WebhookChannelsConfig.defaults();

    @JsonIgnore
    private Map<String, String> localSecrets = new LinkedHashMap<>();

    public ProxyConfig getProxy() {
        if (proxy == null) proxy = ProxyConfig.defaults();
        return proxy;
    }
    public void setProxy(ProxyConfig proxy) { this.proxy = proxy == null ? ProxyConfig.defaults() : proxy; }

    public MacroSourcesConfig getMacro() {
        if (macro == null) macro = MacroSourcesConfig.defaults();
        return macro;
    }
    public void setMacro(MacroSourcesConfig macro) { this.macro = macro == null ? MacroSourcesConfig.defaults() : macro; }

    public CalendarSourcesConfig getCalendar() {
        if (calendar == null) calendar = CalendarSourcesConfig.defaults();
        return calendar;
    }
    public void setCalendar(CalendarSourcesConfig calendar) { this.calendar = calendar == null ? CalendarSourcesConfig.defaults() : calendar; }

    public WebhookChannelsConfig getWebhooks() {
        if (webhooks == null) webhooks = WebhookChannelsConfig.defaults();
        return webhooks;
    }
    public void setWebhooks(WebhookChannelsConfig webhooks) { this.webhooks = webhooks == null ? WebhookChannelsConfig.defaults() : webhooks; }

    @JsonIgnore
    public Map<String, String> getLocalSecrets() {
        if (localSecrets == null) localSecrets = new LinkedHashMap<>();
        return localSecrets;
    }

    @JsonIgnore
    public void setLocalSecrets(Map<String, String> secrets) {
        this.localSecrets = secrets == null ? new LinkedHashMap<>() : new LinkedHashMap<>(secrets);
    }

    public static Path secretsPathFor(Path mainConfigPath) {
        if (mainConfigPath == null) return null;
        return mainConfigPath.getParent() != null
                ? mainConfigPath.getParent().resolve("external-secrets.local.yaml")
                : Path.of("config/external-secrets.local.yaml");
    }

    public static ExternalSourcesConfig builtInDefaults() {
        ExternalSourcesConfig cfg = new ExternalSourcesConfig();
        cfg.validateAndNormalize();
        return cfg;
    }

    public static ExternalSourcesConfig loadYamlOrDefault(Path path) throws IOException {
        ExternalSourcesConfig cfg;
        if (path == null || !Files.exists(path)) {
            cfg = builtInDefaults();
        } else {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            cfg = raw.isBlank() ? builtInDefaults() : YAML_MAPPER.readValue(raw, ExternalSourcesConfig.class);
            if (cfg == null) cfg = builtInDefaults();
        }
        cfg.setLocalSecrets(loadSecretsQuietly(secretsPathFor(path)));
        cfg.validateAndNormalize();
        return cfg;
    }

    public static void saveYamlAtomic(Path path, ExternalSourcesConfig config) throws IOException {
        config.validateAndNormalize();
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        String yaml = "# Unified External API & Data Source Configuration\n"
                + "# Sensitive secrets are stored separately in config/external-secrets.local.yaml (gitignored).\n"
                + YAML_MAPPER.writeValueAsString(config);
        writeAtomic(path, yaml);

        Path secPath = secretsPathFor(path);
        if (secPath != null && config.getLocalSecrets() != null && !config.getLocalSecrets().isEmpty()) {
            Map<String, Object> wrapper = Map.of("secrets", config.getLocalSecrets());
            String secYaml = "# Local External API Secrets (gitignored — NEVER commit)\n"
                    + YAML_MAPPER.writeValueAsString(wrapper);
            writeAtomic(secPath, secYaml);
        } else if (secPath != null && Files.exists(secPath)) {
            Files.deleteIfExists(secPath);
        }
    }

    private static Map<String, String> loadSecretsQuietly(Path secPath) {
        if (secPath == null || !Files.exists(secPath)) {
            return new LinkedHashMap<>();
        }
        try {
            String raw = Files.readString(secPath, StandardCharsets.UTF_8);
            if (raw.isBlank()) return new LinkedHashMap<>();
            Map<String, Object> root = YAML_MAPPER.readValue(raw, new TypeReference<>() {});
            Map<String, String> out = new LinkedHashMap<>();
            if (root != null && root.get("secrets") instanceof Map<?, ?> secMap) {
                for (Map.Entry<?, ?> e : secMap.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        String val = String.valueOf(e.getValue()).trim();
                        if (!val.isEmpty()) {
                            out.put(String.valueOf(e.getKey()).trim(), val);
                        }
                    }
                }
            }
            return out;
        } catch (Exception ignored) {
            return new LinkedHashMap<>();
        }
    }

    private static void writeAtomic(Path path, String content) throws IOException {
        com.quant.alpharsix.common.util.AtomicFileUtils.writeStringAtomic(path, content);
    }

    public void validateAndNormalize() {
        getProxy().validateAndNormalize();
        getMacro().validateAndNormalize();
        getCalendar().validateAndNormalize();
        getWebhooks().validateAndNormalize();
    }

    public ExternalSourcesConfig copy() {
        ExternalSourcesConfig c = new ExternalSourcesConfig();
        c.setProxy(getProxy().copy());
        c.setMacro(getMacro().copy());
        c.setCalendar(getCalendar().copy());
        c.setWebhooks(getWebhooks().copy());
        c.setLocalSecrets(getLocalSecrets());
        return c;
    }

    public String resolveSecret(String secretKey, String envName) {
        if (secretKey != null && localSecrets != null) {
            String v = localSecrets.get(secretKey);
            if (v != null && !v.isBlank()) return v.trim();
        }
        if (envName != null && !envName.isBlank()) {
            String env = System.getenv(envName.trim());
            if (env != null && !env.isBlank()) return env.trim();
        }
        return "";
    }

    public static String maskSecret(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        if (t.length() <= 4) return "****";
        return "***" + t.substring(t.length() - 4);
    }

    private static String normalizeId(String id, String label) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException(label + " ID 不能为空");
        }
        String norm = id.trim().toLowerCase(Locale.ROOT);
        if (!norm.matches("[a-z0-9][a-z0-9_-]{1,47}")) {
            throw new IllegalArgumentException(label + " ID 仅支持 2~48 位小写字母、数字、连字符或下划线: " + id);
        }
        return norm;
    }

    // =========================================================================
    // 1. Global Outbound Proxy Policy
    // =========================================================================
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ProxyConfig {
        private String mode = "ENV";
        private String proxyUrl = "";
        private List<String> proxyPool = new ArrayList<>();
        private boolean autoFailoverProxy = true;
        private boolean fallbackDirectOnProxyFailure = false;
        private List<String> noProxyHosts = new ArrayList<>(List.of("localhost", "127.0.0.1", "::1"));
        private int connectTimeoutSec = 8;
        private String testUrl = "https://query1.finance.yahoo.com/v8/finance/chart/GC=F?range=1d&interval=1m";

        public static ProxyConfig defaults() { return new ProxyConfig(); }

        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public String getProxyUrl() { return proxyUrl; }
        public void setProxyUrl(String proxyUrl) { this.proxyUrl = proxyUrl == null ? "" : proxyUrl.trim(); }
        public List<String> getProxyPool() {
            if (proxyPool == null) proxyPool = new ArrayList<>();
            return proxyPool;
        }
        public void setProxyPool(List<String> proxyPool) {
            this.proxyPool = proxyPool == null ? new ArrayList<>() : new ArrayList<>(proxyPool);
        }
        public boolean isAutoFailoverProxy() { return autoFailoverProxy; }
        public void setAutoFailoverProxy(boolean autoFailoverProxy) { this.autoFailoverProxy = autoFailoverProxy; }
        public boolean isFallbackDirectOnProxyFailure() { return fallbackDirectOnProxyFailure; }
        public void setFallbackDirectOnProxyFailure(boolean fallbackDirectOnProxyFailure) {
            this.fallbackDirectOnProxyFailure = fallbackDirectOnProxyFailure;
        }
        public List<String> getNoProxyHosts() {
            if (noProxyHosts == null) noProxyHosts = new ArrayList<>();
            return noProxyHosts;
        }
        public void setNoProxyHosts(List<String> noProxyHosts) {
            this.noProxyHosts = noProxyHosts == null ? new ArrayList<>() : new ArrayList<>(noProxyHosts);
        }
        public int getConnectTimeoutSec() { return connectTimeoutSec; }
        public void setConnectTimeoutSec(int connectTimeoutSec) { this.connectTimeoutSec = connectTimeoutSec; }
        public String getTestUrl() { return testUrl; }
        public void setTestUrl(String testUrl) { this.testUrl = testUrl == null ? "" : testUrl.trim(); }

        public void validateAndNormalize() {
            mode = (mode == null || mode.isBlank()) ? "ENV" : mode.trim().toUpperCase(Locale.ROOT);
            if (!PROXY_MODES.contains(mode)) {
                throw new IllegalArgumentException("无效的代理模式: " + mode + "（支持: ENV / CUSTOM / DIRECT）");
            }
            List<String> cleanPool = new ArrayList<>();
            for (String p : getProxyPool()) {
                if (p != null && !p.isBlank()) {
                    String trimmed = p.trim();
                    if (!cleanPool.contains(trimmed)) cleanPool.add(trimmed);
                }
            }
            this.proxyPool = cleanPool;
            if ("CUSTOM".equals(mode) && (proxyUrl == null || proxyUrl.isBlank()) && cleanPool.isEmpty()) {
                throw new IllegalArgumentException("CUSTOM 代理模式必须填写 proxyUrl 或至少 1 个 proxyPool 节点（如 http://127.0.0.1:7897）");
            }
            if ("CUSTOM".equals(mode) && (proxyUrl == null || proxyUrl.isBlank()) && !cleanPool.isEmpty()) {
                this.proxyUrl = cleanPool.get(0);
            }
            if (connectTimeoutSec < 2 || connectTimeoutSec > 60) {
                throw new IllegalArgumentException("connectTimeoutSec 必须在 2 ~ 60 秒之间");
            }
            if (testUrl == null || testUrl.isBlank()) {
                testUrl = "https://query1.finance.yahoo.com/v8/finance/chart/GC=F?range=1d&interval=1m";
            }
            List<String> cleanNoProxy = new ArrayList<>();
            for (String h : getNoProxyHosts()) {
                if (h != null && !h.isBlank()) {
                    String trimmed = h.trim();
                    if (!cleanNoProxy.contains(trimmed)) cleanNoProxy.add(trimmed);
                }
            }
            if (cleanNoProxy.isEmpty()) {
                cleanNoProxy.addAll(List.of("localhost", "127.0.0.1", "::1"));
            }
            this.noProxyHosts = cleanNoProxy;
        }

        public ProxyConfig copy() {
            ProxyConfig p = new ProxyConfig();
            p.setMode(mode);
            p.setProxyUrl(proxyUrl);
            p.setProxyPool(proxyPool);
            p.setAutoFailoverProxy(autoFailoverProxy);
            p.setFallbackDirectOnProxyFailure(fallbackDirectOnProxyFailure);
            p.setNoProxyHosts(noProxyHosts);
            p.setConnectTimeoutSec(connectTimeoutSec);
            p.setTestUrl(testUrl);
            return p;
        }
    }

    // =========================================================================
    // 2. Cross-Asset Macro Factor Sources
    // =========================================================================
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class MacroSourcesConfig {
        private String activeSourceId = "yahoo-macro-q1";
        private boolean autoSwitchEnabled = true;
        private int cacheTtlSec = 180;
        private List<MacroSourceEntry> sources = new ArrayList<>();

        public static MacroSourcesConfig defaults() {
            MacroSourcesConfig m = new MacroSourcesConfig();
            MacroSourceEntry em = MacroSourceEntry.of("eastmoney-macro", "东方财富国内直连宏观源 (免代理)", "EASTMONEY", true, 1,
                    "https://push2his.eastmoney.com", "", 8,
                    "国内免代理直连，拉取 DXY(100.UDI) / US10Y(171.US10Y) / WTI(102.CL00Y) / COMEX金(101.GC00Y)", Map.of());
            em.setProxyPolicy("DIRECT");
            MacroSourceEntry q1 = MacroSourceEntry.of("yahoo-macro-q1", "Yahoo 跨资产节点 (Query1)", "YAHOO_FINANCE", true, 2,
                    "https://query1.finance.yahoo.com", "", 8,
                    "免费零 Key Yahoo Query1，拉取 DXY / US10Y / VIX / WTI / GC=F", Map.of());
            q1.setProxyPolicy("PROXY");
            MacroSourceEntry q2 = MacroSourceEntry.of("yahoo-macro-q2", "Yahoo 跨资产备用节点 (Query2)", "YAHOO_FINANCE", true, 3,
                    "https://query2.finance.yahoo.com", "", 8,
                    "免费零 Key Yahoo Query2 集群，主节点限流/超时时自动故障切换", Map.of());
            q2.setProxyPolicy("PROXY");
            m.setActiveSourceId("eastmoney-macro");
            m.setSources(List.of(em, q1, q2));
            return m;
        }

        public String getActiveSourceId() { return activeSourceId; }
        public void setActiveSourceId(String activeSourceId) { this.activeSourceId = activeSourceId; }
        public boolean isAutoSwitchEnabled() { return autoSwitchEnabled; }
        public void setAutoSwitchEnabled(boolean autoSwitchEnabled) { this.autoSwitchEnabled = autoSwitchEnabled; }
        public int getCacheTtlSec() { return cacheTtlSec; }
        public void setCacheTtlSec(int cacheTtlSec) { this.cacheTtlSec = cacheTtlSec; }
        public List<MacroSourceEntry> getSources() {
            if (sources == null) sources = new ArrayList<>();
            return sources;
        }
        public void setSources(List<MacroSourceEntry> sources) {
            this.sources = sources == null ? new ArrayList<>() : new ArrayList<>(sources);
        }

        public MacroSourceEntry findSource(String id) {
            if (id == null || id.isBlank()) return null;
            for (MacroSourceEntry s : getSources()) {
                if (s.getId().equalsIgnoreCase(id.trim())) return s;
            }
            return null;
        }

        public void validateAndNormalize() {
            if (cacheTtlSec < 15 || cacheTtlSec > 3600) {
                throw new IllegalArgumentException("宏观因子缓存 TTL 必须在 15 ~ 3600 秒之间");
            }
            if (sources == null || sources.isEmpty()) {
                sources = defaults().getSources();
            }
            Set<String> seen = new HashSet<>();
            List<MacroSourceEntry> clean = new ArrayList<>();
            for (MacroSourceEntry e : sources) {
                if (e == null) continue;
                e.validateAndNormalize();
                if (!seen.add(e.getId())) {
                    throw new IllegalArgumentException("重复的宏观数据源 ID: " + e.getId());
                }
                clean.add(e);
            }
            clean.sort(Comparator.comparingInt(MacroSourceEntry::getPriority).thenComparing(MacroSourceEntry::getId));
            this.sources = clean;
            if (activeSourceId == null || activeSourceId.isBlank() || findSource(activeSourceId) == null) {
                this.activeSourceId = clean.stream().filter(MacroSourceEntry::isEnabled)
                        .map(MacroSourceEntry::getId).findFirst().orElse(clean.get(0).getId());
            } else {
                this.activeSourceId = activeSourceId.trim().toLowerCase(Locale.ROOT);
            }
        }

        public MacroSourcesConfig copy() {
            MacroSourcesConfig c = new MacroSourcesConfig();
            c.setActiveSourceId(activeSourceId);
            c.setAutoSwitchEnabled(autoSwitchEnabled);
            c.setCacheTtlSec(cacheTtlSec);
            List<MacroSourceEntry> list = new ArrayList<>();
            for (MacroSourceEntry e : getSources()) list.add(e.copy());
            c.setSources(list);
            return c;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class MacroSourceEntry {
        private String id;
        private String name;
        private String type = "YAHOO_FINANCE";
        private boolean enabled = true;
        private int priority = 1;
        private String baseUrl = "https://query1.finance.yahoo.com";
        private String apiKeyEnv = "";
        private int timeoutSec = 8;
        private String proxyPolicy = "AUTO"; // AUTO | DIRECT | PROXY
        private String description = "";
        private Map<String, String> factorSymbolOverrides = new LinkedHashMap<>();

        public static MacroSourceEntry of(String id, String name, String type, boolean enabled, int priority,
                                          String baseUrl, String apiKeyEnv, int timeoutSec, String description,
                                          Map<String, String> factorSymbolOverrides) {
            MacroSourceEntry e = new MacroSourceEntry();
            e.setId(id);
            e.setName(name);
            e.setType(type);
            e.setEnabled(enabled);
            e.setPriority(priority);
            e.setBaseUrl(baseUrl);
            e.setApiKeyEnv(apiKeyEnv);
            e.setTimeoutSec(timeoutSec);
            e.setDescription(description);
            e.setFactorSymbolOverrides(factorSymbolOverrides);
            return e;
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getPriority() { return priority; }
        public void setPriority(int priority) { this.priority = priority; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl == null ? "" : baseUrl.trim(); }
        public String getApiKeyEnv() { return apiKeyEnv; }
        public void setApiKeyEnv(String apiKeyEnv) { this.apiKeyEnv = apiKeyEnv == null ? "" : apiKeyEnv.trim(); }
        public int getTimeoutSec() { return timeoutSec; }
        public void setTimeoutSec(int timeoutSec) { this.timeoutSec = timeoutSec; }
        public String getProxyPolicy() { return proxyPolicy; }
        public void setProxyPolicy(String proxyPolicy) { this.proxyPolicy = proxyPolicy == null ? "AUTO" : proxyPolicy.trim().toUpperCase(Locale.ROOT); }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description == null ? "" : description.trim(); }
        public Map<String, String> getFactorSymbolOverrides() {
            if (factorSymbolOverrides == null) factorSymbolOverrides = new LinkedHashMap<>();
            return factorSymbolOverrides;
        }
        public void setFactorSymbolOverrides(Map<String, String> map) {
            this.factorSymbolOverrides = map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
        }

        public void validateAndNormalize() {
            id = normalizeId(id, "宏观数据源");
            name = (name == null || name.isBlank()) ? id : name.trim();
            type = (type == null || type.isBlank()) ? "YAHOO_FINANCE" : type.trim().toUpperCase(Locale.ROOT);
            if (!MACRO_TYPES.contains(type)) {
                throw new IllegalArgumentException("不支持的宏观数据源类型: " + type);
            }
            if (priority < 1 || priority > 999) throw new IllegalArgumentException("priority 必须在 1 ~ 999");
            if (timeoutSec < 2 || timeoutSec > 60) throw new IllegalArgumentException("timeoutSec 必须在 2 ~ 60");
            proxyPolicy = (proxyPolicy == null || proxyPolicy.isBlank()) ? ("EASTMONEY".equals(type) ? "DIRECT" : "AUTO") : proxyPolicy.trim().toUpperCase(Locale.ROOT);
            if (!PROXY_POLICIES.contains(proxyPolicy)) proxyPolicy = "AUTO";
            if (baseUrl == null || baseUrl.isBlank()) {
                if ("EASTMONEY".equals(type)) {
                    baseUrl = "https://push2his.eastmoney.com";
                } else {
                    throw new IllegalArgumentException("宏观源必须配置 baseUrl: " + id);
                }
            }
            if (baseUrl.endsWith("/") && baseUrl.length() > 1) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            Map<String, String> clean = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : getFactorSymbolOverrides().entrySet()) {
                if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isBlank()) {
                    clean.put(e.getKey().trim().toUpperCase(Locale.ROOT), e.getValue().trim());
                }
            }
            this.factorSymbolOverrides = clean;
        }

        public MacroSourceEntry copy() {
            MacroSourceEntry c = MacroSourceEntry.of(id, name, type, enabled, priority, baseUrl, apiKeyEnv, timeoutSec, description, factorSymbolOverrides);
            c.setProxyPolicy(proxyPolicy);
            return c;
        }
    }

    // =========================================================================
    // 3. Economic Calendar External Sources
    // =========================================================================
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class CalendarSourcesConfig {
        private String activeSourceId = "mt5-local-calendar";
        private boolean autoSwitchEnabled = true;
        private boolean fallbackToSeedOnFailure = true;
        private List<CalendarSourceEntry> sources = new ArrayList<>();

        public static CalendarSourcesConfig defaults() {
            CalendarSourcesConfig c = new CalendarSourcesConfig();
            CalendarSourceEntry ff = CalendarSourceEntry.of("forexfactory-public", "ForexFactory 公共财经日历 JSON", "FOREX_FACTORY_JSON", true, 2,
                    List.of(
                            "https://nfs.faireconomy.media/ff_calendar_thisweek.json",
                            "https://nfs.faireconomy.media/ff_calendar_nextweek.json"
                    ), "", 10, "免费零 Key 未来两周全球重磅宏观财经日历（CPI / NFP / FOMC 等）");
            ff.setProxyPolicy("PROXY");
            CalendarSourceEntry mt5Cal = CalendarSourceEntry.of("mt5-local-calendar", "本机 MT5 原生财经日历兜底 (免代理)", "MT5_LOCAL", true, 1,
                    List.of(), "", 5, "由本机 AlpharsixBridgeEA.mq5 推送的 MT5 原生 CalendarValueHistory 财经日历，免代理零限流");
            mt5Cal.setProxyPolicy("DIRECT");
            String eastmoneyUrl = System.getenv().getOrDefault("ALPHARSIX_EASTMONEY_CALENDAR_URL", "").trim();
            CalendarSourceEntry eastmoney = CalendarSourceEntry.of("eastmoney-calendar", "东方财富财经日历",
                    "EASTMONEY_CALENDAR", !eastmoneyUrl.isBlank(), 3,
                    eastmoneyUrl.isBlank() ? List.of() : List.of(eastmoneyUrl), "", 10,
                    "需配置机器可读 JSON 地址；不是公开 HTML 日历页。");
            eastmoney.setProxyPolicy("DIRECT");
            c.setSources(List.of(mt5Cal, ff, eastmoney));
            return c;
        }

        public String getActiveSourceId() { return activeSourceId; }
        public void setActiveSourceId(String activeSourceId) { this.activeSourceId = activeSourceId; }
        public boolean isAutoSwitchEnabled() { return autoSwitchEnabled; }
        public void setAutoSwitchEnabled(boolean autoSwitchEnabled) { this.autoSwitchEnabled = autoSwitchEnabled; }
        public boolean isFallbackToSeedOnFailure() { return fallbackToSeedOnFailure; }
        public void setFallbackToSeedOnFailure(boolean fallbackToSeedOnFailure) { this.fallbackToSeedOnFailure = fallbackToSeedOnFailure; }
        public List<CalendarSourceEntry> getSources() {
            if (sources == null) sources = new ArrayList<>();
            return sources;
        }
        public void setSources(List<CalendarSourceEntry> sources) {
            this.sources = sources == null ? new ArrayList<>() : new ArrayList<>(sources);
        }

        public CalendarSourceEntry findSource(String id) {
            if (id == null || id.isBlank()) return null;
            for (CalendarSourceEntry s : getSources()) {
                if (s.getId().equalsIgnoreCase(id.trim())) return s;
            }
            return null;
        }

        public void validateAndNormalize() {
            if (sources == null || sources.isEmpty()) {
                sources = defaults().getSources();
            }
            Set<String> seen = new HashSet<>();
            List<CalendarSourceEntry> clean = new ArrayList<>();
            for (CalendarSourceEntry e : sources) {
                if (e == null) continue;
                e.validateAndNormalize();
                if (!seen.add(e.getId())) {
                    throw new IllegalArgumentException("重复的财经日历数据源 ID: " + e.getId());
                }
                clean.add(e);
            }
            clean.sort(Comparator.comparingInt(CalendarSourceEntry::getPriority).thenComparing(CalendarSourceEntry::getId));
            this.sources = clean;
            if (activeSourceId == null || activeSourceId.isBlank() || findSource(activeSourceId) == null) {
                this.activeSourceId = clean.stream().filter(CalendarSourceEntry::isEnabled)
                        .map(CalendarSourceEntry::getId).findFirst().orElse(clean.get(0).getId());
            } else {
                this.activeSourceId = activeSourceId.trim().toLowerCase(Locale.ROOT);
            }
        }

        public CalendarSourcesConfig copy() {
            CalendarSourcesConfig c = new CalendarSourcesConfig();
            c.setActiveSourceId(activeSourceId);
            c.setAutoSwitchEnabled(autoSwitchEnabled);
            c.setFallbackToSeedOnFailure(fallbackToSeedOnFailure);
            List<CalendarSourceEntry> list = new ArrayList<>();
            for (CalendarSourceEntry e : getSources()) list.add(e.copy());
            c.setSources(list);
            return c;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class CalendarSourceEntry {
        private String id;
        private String name;
        private String type = "FOREX_FACTORY_JSON";
        private boolean enabled = true;
        private int priority = 1;
        private List<String> urls = new ArrayList<>();
        private String apiKeyEnv = "";
        private int timeoutSec = 10;
        private String proxyPolicy = "AUTO"; // AUTO | DIRECT | PROXY
        private String description = "";

        public static CalendarSourceEntry of(String id, String name, String type, boolean enabled, int priority,
                                             List<String> urls, String apiKeyEnv, int timeoutSec, String description) {
            CalendarSourceEntry e = new CalendarSourceEntry();
            e.setId(id);
            e.setName(name);
            e.setType(type);
            e.setEnabled(enabled);
            e.setPriority(priority);
            e.setUrls(urls);
            e.setApiKeyEnv(apiKeyEnv);
            e.setTimeoutSec(timeoutSec);
            e.setDescription(description);
            return e;
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getPriority() { return priority; }
        public void setPriority(int priority) { this.priority = priority; }
        public List<String> getUrls() {
            if (urls == null) urls = new ArrayList<>();
            return urls;
        }
        public void setUrls(List<String> urls) {
            this.urls = urls == null ? new ArrayList<>() : new ArrayList<>(urls);
        }
        public String getApiKeyEnv() { return apiKeyEnv; }
        public void setApiKeyEnv(String apiKeyEnv) { this.apiKeyEnv = apiKeyEnv == null ? "" : apiKeyEnv.trim(); }
        public int getTimeoutSec() { return timeoutSec; }
        public void setTimeoutSec(int timeoutSec) { this.timeoutSec = timeoutSec; }
        public String getProxyPolicy() { return proxyPolicy; }
        public void setProxyPolicy(String proxyPolicy) { this.proxyPolicy = proxyPolicy == null ? "AUTO" : proxyPolicy.trim().toUpperCase(Locale.ROOT); }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description == null ? "" : description.trim(); }

        public void validateAndNormalize() {
            id = normalizeId(id, "财经日历源");
            name = (name == null || name.isBlank()) ? id : name.trim();
            type = (type == null || type.isBlank()) ? "FOREX_FACTORY_JSON" : type.trim().toUpperCase(Locale.ROOT);
            if (!CALENDAR_TYPES.contains(type)) {
                throw new IllegalArgumentException("不支持的财经日历源类型: " + type);
            }
            if (priority < 1 || priority > 999) throw new IllegalArgumentException("priority 必须在 1 ~ 999");
            if (timeoutSec < 2 || timeoutSec > 60) throw new IllegalArgumentException("timeoutSec 必须在 2 ~ 60");
            proxyPolicy = (proxyPolicy == null || proxyPolicy.isBlank())
                    ? (("MT5_LOCAL".equals(type) || "EASTMONEY_CALENDAR".equals(type)) ? "DIRECT" : "AUTO")
                    : proxyPolicy.trim().toUpperCase(Locale.ROOT);
            if (!PROXY_POLICIES.contains(proxyPolicy)) proxyPolicy = "AUTO";
            List<String> cleanUrls = new ArrayList<>();
            for (String u : getUrls()) {
                if (u != null && !u.isBlank()) cleanUrls.add(u.trim());
            }
            if (cleanUrls.isEmpty() && !"MT5_LOCAL".equals(type)
                    && !("EASTMONEY_CALENDAR".equals(type) && !enabled)) {
                throw new IllegalArgumentException("财经日历源至少需要配置 1 个 URL: " + id);
            }
            this.urls = cleanUrls;
        }

        public CalendarSourceEntry copy() {
            CalendarSourceEntry c = CalendarSourceEntry.of(id, name, type, enabled, priority, urls, apiKeyEnv, timeoutSec, description);
            c.setProxyPolicy(proxyPolicy);
            return c;
        }
    }

    // =========================================================================
    // 4. Multi-Channel Outbound Webhooks
    // =========================================================================
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class WebhookChannelsConfig {
        private boolean notifyOnDataSourceFailover = true;
        private List<WebhookChannelEntry> channels = new ArrayList<>();

        public static WebhookChannelsConfig defaults() {
            WebhookChannelsConfig w = new WebhookChannelsConfig();
            w.setChannels(List.of(
                    WebhookChannelEntry.of("default-webhook", "默认告警推送通道 (钉钉/飞书/通用)", "GENERIC",
                            false, "", "ALERT_WEBHOOK_URL", "", true, true, true,
                            "兼容钉钉/飞书/企微及自定义 JSON Webhook；启用后同步用于指标提醒、三盘前瞻与数据源故障切换通知")
            ));
            return w;
        }

        public boolean isNotifyOnDataSourceFailover() { return notifyOnDataSourceFailover; }
        public void setNotifyOnDataSourceFailover(boolean notifyOnDataSourceFailover) {
            this.notifyOnDataSourceFailover = notifyOnDataSourceFailover;
        }
        public List<WebhookChannelEntry> getChannels() {
            if (channels == null) channels = new ArrayList<>();
            return channels;
        }
        public void setChannels(List<WebhookChannelEntry> channels) {
            this.channels = channels == null ? new ArrayList<>() : new ArrayList<>(channels);
        }

        public WebhookChannelEntry findChannel(String id) {
            if (id == null || id.isBlank()) return null;
            for (WebhookChannelEntry ch : getChannels()) {
                if (ch.getId().equalsIgnoreCase(id.trim())) return ch;
            }
            return null;
        }

        public void validateAndNormalize() {
            Set<String> seen = new HashSet<>();
            List<WebhookChannelEntry> clean = new ArrayList<>();
            for (WebhookChannelEntry ch : getChannels()) {
                if (ch == null) continue;
                ch.validateAndNormalize();
                if (!seen.add(ch.getId())) {
                    throw new IllegalArgumentException("重复的 Webhook 通道 ID: " + ch.getId());
                }
                clean.add(ch);
            }
            this.channels = clean;
        }

        public WebhookChannelsConfig copy() {
            WebhookChannelsConfig c = new WebhookChannelsConfig();
            c.setNotifyOnDataSourceFailover(notifyOnDataSourceFailover);
            List<WebhookChannelEntry> list = new ArrayList<>();
            for (WebhookChannelEntry ch : getChannels()) list.add(ch.copy());
            c.setChannels(list);
            return c;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class WebhookChannelEntry {
        private String id;
        private String name;
        private String provider = "GENERIC";
        private boolean enabled = false;
        private String url = "";
        private String urlEnv = "";
        private String secretEnv = "";
        private boolean notifyAlerts = true;
        private boolean notifyBriefings = true;
        private boolean notifyFailover = true;
        private String description = "";

        public static WebhookChannelEntry of(String id, String name, String provider, boolean enabled,
                                             String url, String urlEnv, String secretEnv,
                                             boolean notifyAlerts, boolean notifyBriefings, boolean notifyFailover,
                                             String description) {
            WebhookChannelEntry e = new WebhookChannelEntry();
            e.setId(id);
            e.setName(name);
            e.setProvider(provider);
            e.setEnabled(enabled);
            e.setUrl(url);
            e.setUrlEnv(urlEnv);
            e.setSecretEnv(secretEnv);
            e.setNotifyAlerts(notifyAlerts);
            e.setNotifyBriefings(notifyBriefings);
            e.setNotifyFailover(notifyFailover);
            e.setDescription(description);
            return e;
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url == null ? "" : url.trim(); }
        public String getUrlEnv() { return urlEnv; }
        public void setUrlEnv(String urlEnv) { this.urlEnv = urlEnv == null ? "" : urlEnv.trim(); }
        public String getSecretEnv() { return secretEnv; }
        public void setSecretEnv(String secretEnv) { this.secretEnv = secretEnv == null ? "" : secretEnv.trim(); }
        public boolean isNotifyAlerts() { return notifyAlerts; }
        public void setNotifyAlerts(boolean notifyAlerts) { this.notifyAlerts = notifyAlerts; }
        public boolean isNotifyBriefings() { return notifyBriefings; }
        public void setNotifyBriefings(boolean notifyBriefings) { this.notifyBriefings = notifyBriefings; }
        public boolean isNotifyFailover() { return notifyFailover; }
        public void setNotifyFailover(boolean notifyFailover) { this.notifyFailover = notifyFailover; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description == null ? "" : description.trim(); }

        @JsonIgnore
        public String resolveUrl(ExternalSourcesConfig root) {
            if (url != null && !url.isBlank()) return url.trim();
            String secUrl = root != null ? root.resolveSecret("webhook_url:" + id, urlEnv) : "";
            return secUrl;
        }

        public void validateAndNormalize() {
            id = normalizeId(id, "Webhook 通道");
            name = (name == null || name.isBlank()) ? id : name.trim();
            provider = (provider == null || provider.isBlank()) ? "GENERIC" : provider.trim().toUpperCase(Locale.ROOT);
            if (!WEBHOOK_PROVIDERS.contains(provider)) {
                throw new IllegalArgumentException("不支持的 Webhook 类型: " + provider);
            }
        }

        public WebhookChannelEntry copy() {
            return WebhookChannelEntry.of(id, name, provider, enabled, url, urlEnv, secretEnv,
                    notifyAlerts, notifyBriefings, notifyFailover, description);
        }
    }
}
