package com.quant.alpharsix.backtest.datasource;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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
 * Externalized YAML configuration for K-line data source management,
 * health monitoring, real-time switching, and automatic failover (config/kline-datasources.yaml).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class KlineDataSourceConfig {
    public static final Set<String> SUPPORTED_TYPES = Set.of(
            "MT5_LOCAL",
            "EASTMONEY",
            "SINA_FX",
            "YAHOO_FINANCE",
            "TWELVE_DATA",
            "OANDA",
            "ALPHA_VANTAGE",
            "BINANCE",
            "CUSTOM_HTTP",
            "LOCAL_CSV"
    );

    public static final Set<String> PROXY_POLICIES = Set.of("AUTO", "DIRECT", "PROXY");

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    private String activeSourceId = "eastmoney-direct";
    private boolean autoSwitchEnabled = true;
    private boolean autoFailbackEnabled = true;
    private boolean autoHealthCheckEnabled = true;
    private int healthCheckIntervalSec = 60;
    private int failureThreshold = 2;
    private int recoveryThreshold = 3;
    private int maxStaleSec = 300;
    private boolean perSymbolFallbackEnabled = true;
    private String healthCheckSymbol = "XAUUSD";
    private List<SourceEntry> sources = new ArrayList<>();

    public String getActiveSourceId() { return activeSourceId; }
    public void setActiveSourceId(String activeSourceId) { this.activeSourceId = activeSourceId; }

    public boolean isAutoSwitchEnabled() { return autoSwitchEnabled; }
    public void setAutoSwitchEnabled(boolean autoSwitchEnabled) { this.autoSwitchEnabled = autoSwitchEnabled; }

    public boolean isAutoFailbackEnabled() { return autoFailbackEnabled; }
    public void setAutoFailbackEnabled(boolean autoFailbackEnabled) { this.autoFailbackEnabled = autoFailbackEnabled; }

    public boolean isAutoHealthCheckEnabled() { return autoHealthCheckEnabled; }
    public void setAutoHealthCheckEnabled(boolean autoHealthCheckEnabled) { this.autoHealthCheckEnabled = autoHealthCheckEnabled; }

    public int getHealthCheckIntervalSec() { return healthCheckIntervalSec; }
    public void setHealthCheckIntervalSec(int healthCheckIntervalSec) { this.healthCheckIntervalSec = healthCheckIntervalSec; }

    public int getFailureThreshold() { return failureThreshold; }
    public void setFailureThreshold(int failureThreshold) { this.failureThreshold = failureThreshold; }

    public int getRecoveryThreshold() { return recoveryThreshold; }
    public void setRecoveryThreshold(int recoveryThreshold) { this.recoveryThreshold = recoveryThreshold; }

    public int getMaxStaleSec() { return maxStaleSec; }
    public void setMaxStaleSec(int maxStaleSec) { this.maxStaleSec = maxStaleSec; }

    public boolean isPerSymbolFallbackEnabled() { return perSymbolFallbackEnabled; }
    public void setPerSymbolFallbackEnabled(boolean perSymbolFallbackEnabled) { this.perSymbolFallbackEnabled = perSymbolFallbackEnabled; }

    public String getHealthCheckSymbol() { return healthCheckSymbol; }
    public void setHealthCheckSymbol(String healthCheckSymbol) { this.healthCheckSymbol = healthCheckSymbol; }

    public List<SourceEntry> getSources() {
        if (sources == null) {
            sources = new ArrayList<>();
        }
        return sources;
    }

    public void setSources(List<SourceEntry> sources) {
        this.sources = sources == null ? new ArrayList<>() : new ArrayList<>(sources);
    }

    public static KlineDataSourceConfig builtInDefaults(boolean enableAutoHealthCheck) {
        KlineDataSourceConfig cfg = new KlineDataSourceConfig();
        cfg.setActiveSourceId("eastmoney-direct");
        cfg.setAutoSwitchEnabled(true);
        cfg.setAutoFailbackEnabled(true);
        cfg.setAutoHealthCheckEnabled(enableAutoHealthCheck);
        cfg.setHealthCheckIntervalSec(60);
        cfg.setFailureThreshold(2);
        cfg.setRecoveryThreshold(3);
        cfg.setMaxStaleSec(300);
        cfg.setPerSymbolFallbackEnabled(true);
        cfg.setHealthCheckSymbol("XAUUSD");

        List<SourceEntry> list = new ArrayList<>();
        list.add(SourceEntry.of("mt5-local", "本机 MT5 终端直连行情 (免代理)", "MT5_LOCAL", true, 1,
                "", "", "", 5, "DIRECT",
                "本机 AlpharsixBridgeEA.mq5 只读推送的经纪商原生 1m/1h/1d K 线与真实点差，零代理零限流、价格与实盘 100% 一致", Map.of()));
        list.add(SourceEntry.of("eastmoney-direct", "东方财富国内直连源 (免代理)", "EASTMONEY", true, 2,
                "https://push2his.eastmoney.com", "", "", 10, "DIRECT",
                "国内免代理直连，毫秒级覆盖全 12 个外汇与现货金银品种 1m/1h/1d K 线，海外代理故障时无缝兜底", Map.of()));
        list.add(SourceEntry.of("sina-fx-direct", "新浪财经国内直连外汇源 (免代理)", "SINA_FX", true, 3,
                "https://vip.stock.finance.sina.com.cn", "", "", 10, "DIRECT",
                "国内免代理直连第二备源，覆盖主流直盘/交叉盘 1m/1h/1d 外汇 K 线（支持单品种精准兜底）", Map.of()));
        list.add(SourceEntry.of("yahoo-query1", "Yahoo Finance 主节点 (Query1)", "YAHOO_FINANCE", true, 4,
                "https://query1.finance.yahoo.com", "", "", 12, "PROXY",
                "免费零 Key Yahoo Finance Query1 节点，覆盖全 12 品种 1m/1h/1d 及 COMEX 期货真实成交量", Map.of()));
        list.add(SourceEntry.of("yahoo-query2", "Yahoo Finance 备用节点 (Query2)", "YAHOO_FINANCE", true, 5,
                "https://query2.finance.yahoo.com", "", "", 12, "PROXY",
                "免费零 Key Yahoo Finance Query2 备用集群，主节点限流/超时时可实时无缝切换", Map.of()));
        list.add(SourceEntry.of("twelve-data", "Twelve Data REST API", "TWELVE_DATA", false, 6,
                "https://api.twelvedata.com", "", "TWELVEDATA_API_KEY", 12, "PROXY",
                "专业外汇与贵金属 Spot K 线接口（配置 apiKey 或环境变量 TWELVEDATA_API_KEY 后启用）", Map.of()));
        list.add(SourceEntry.of("oanda-practice", "OANDA v20 行情接口", "OANDA", false, 7,
                "https://api-fxpractice.oanda.com", "", "OANDA_API_KEY", 12, "PROXY",
                "OANDA v20 经纪商级 FX/XAU_USD 蜡烛图接口（配置 Bearer Token 后启用）", Map.of()));
        list.add(SourceEntry.of("alpha-vantage", "Alpha Vantage FX", "ALPHA_VANTAGE", false, 8,
                "https://www.alphavantage.co", "", "ALPHAVANTAGE_API_KEY", 15, "PROXY",
                "Alpha Vantage 外汇 REST K 线接口（配置 apiKey 或 ALPHAVANTAGE_API_KEY 后启用）", Map.of()));
        list.add(SourceEntry.of("binance-public", "Binance 公共行情 (PAXG/EUR)", "BINANCE", false, 9,
                "https://api.binance.com", "", "", 10, "PROXY",
                "零 Key 币安公共 K 线（XAUUSD 映射 PAXGUSDT、EURUSD 映射 EURUSDT）",
                Map.of("XAUUSD", "PAXGUSDT", "EURUSD", "EURUSDT")));
        list.add(SourceEntry.of("local-csv", "本地 MT5 Tick CSV 兜底源", "LOCAL_CSV", true, 99,
                "", "", "", 5, "DIRECT",
                "离线/断网只读降级源：复用 /data/ticks 与 /data/warmup 本地文件（高优先级在线源恢复后将自动回切）", Map.of()));
        cfg.setSources(list);
        cfg.validateAndNormalize();
        return cfg;
    }

    public static KlineDataSourceConfig loadYamlOrDefault(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            // Default to autoHealthCheckEnabled=false when YAML file is absent (e.g., offline unit tests)
            return builtInDefaults(false);
        }
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return builtInDefaults(false);
        }
        KlineDataSourceConfig cfg = YAML_MAPPER.readValue(raw, KlineDataSourceConfig.class);
        if (cfg == null) {
            return builtInDefaults(false);
        }
        cfg.validateAndNormalize();
        return cfg;
    }

    public static void saveYamlAtomic(Path path, KlineDataSourceConfig config) throws IOException {
        config.validateAndNormalize();
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        String yaml = "# K-Line Market Data Source Registry & Health Check / Auto-Switch Configuration\n"
                + YAML_MAPPER.writeValueAsString(config);
        Path tmp = path.getParent().resolve("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, yaml, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public void validateAndNormalize() {
        if (healthCheckIntervalSec < 10 || healthCheckIntervalSec > 3600) {
            throw new IllegalArgumentException("healthCheckIntervalSec 必须在 10 ~ 3600 秒之间");
        }
        if (failureThreshold < 1 || failureThreshold > 10) {
            throw new IllegalArgumentException("failureThreshold 必须在 1 ~ 10 次之间");
        }
        if (recoveryThreshold < 1 || recoveryThreshold > 20) {
            throw new IllegalArgumentException("recoveryThreshold 必须在 1 ~ 20 次之间");
        }
        if (maxStaleSec != 0 && (maxStaleSec < 60 || maxStaleSec > 86400)) {
            throw new IllegalArgumentException("maxStaleSec 必须为 0（关闭）或 60 ~ 86400 秒之间");
        }
        healthCheckSymbol = (healthCheckSymbol == null || healthCheckSymbol.isBlank())
                ? "XAUUSD"
                : healthCheckSymbol.trim().toUpperCase(Locale.ROOT);

        if (sources == null || sources.isEmpty()) {
            sources = builtInDefaults(autoHealthCheckEnabled).getSources();
        }

        Set<String> seenIds = new HashSet<>();
        List<SourceEntry> normalized = new ArrayList<>();
        for (SourceEntry entry : sources) {
            if (entry == null) {
                continue;
            }
            entry.validateAndNormalize();
            if (!seenIds.add(entry.getId())) {
                throw new IllegalArgumentException("重复的数据源 ID: " + entry.getId());
            }
            normalized.add(entry);
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("至少需要保留一个 K 线数据源");
        }
        normalized.sort(Comparator.comparingInt(SourceEntry::getPriority).thenComparing(SourceEntry::getId));
        this.sources = normalized;

        if (activeSourceId == null || activeSourceId.isBlank() || findSource(activeSourceId) == null) {
            this.activeSourceId = normalized.stream()
                    .filter(SourceEntry::isEnabled)
                    .map(SourceEntry::getId)
                    .findFirst()
                    .orElse(normalized.get(0).getId());
        } else {
            this.activeSourceId = activeSourceId.trim().toLowerCase(Locale.ROOT);
        }
    }

    public SourceEntry findSource(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        String key = id.trim().toLowerCase(Locale.ROOT);
        for (SourceEntry e : getSources()) {
            if (e.getId().equalsIgnoreCase(key)) {
                return e;
            }
        }
        return null;
    }

    public KlineDataSourceConfig copy() {
        KlineDataSourceConfig c = new KlineDataSourceConfig();
        c.setActiveSourceId(this.activeSourceId);
        c.setAutoSwitchEnabled(this.autoSwitchEnabled);
        c.setAutoFailbackEnabled(this.autoFailbackEnabled);
        c.setAutoHealthCheckEnabled(this.autoHealthCheckEnabled);
        c.setHealthCheckIntervalSec(this.healthCheckIntervalSec);
        c.setFailureThreshold(this.failureThreshold);
        c.setRecoveryThreshold(this.recoveryThreshold);
        c.setMaxStaleSec(this.maxStaleSec);
        c.setPerSymbolFallbackEnabled(this.perSymbolFallbackEnabled);
        c.setHealthCheckSymbol(this.healthCheckSymbol);
        List<SourceEntry> cloned = new ArrayList<>();
        for (SourceEntry e : getSources()) {
            cloned.add(e.copy());
        }
        c.setSources(cloned);
        return c;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class SourceEntry {
        private String id;
        private String name;
        private String type = "YAHOO_FINANCE";
        private boolean enabled = true;
        private int priority = 10;
        private String baseUrl = "";
        private String apiKey = "";
        private String apiKeyEnv = "";
        private int timeoutSec = 12;
        private String proxyPolicy = "AUTO"; // AUTO | DIRECT | PROXY
        private String description = "";
        private Map<String, String> symbolOverrides = new LinkedHashMap<>();

        public static SourceEntry of(
                String id,
                String name,
                String type,
                boolean enabled,
                int priority,
                String baseUrl,
                String apiKey,
                String apiKeyEnv,
                int timeoutSec,
                String description,
                Map<String, String> symbolOverrides
        ) {
            return of(id, name, type, enabled, priority, baseUrl, apiKey, apiKeyEnv, timeoutSec, "AUTO", description, symbolOverrides);
        }

        public static SourceEntry of(
                String id,
                String name,
                String type,
                boolean enabled,
                int priority,
                String baseUrl,
                String apiKey,
                String apiKeyEnv,
                int timeoutSec,
                String proxyPolicy,
                String description,
                Map<String, String> symbolOverrides
        ) {
            SourceEntry e = new SourceEntry();
            e.setId(id);
            e.setName(name);
            e.setType(type);
            e.setEnabled(enabled);
            e.setPriority(priority);
            e.setBaseUrl(baseUrl);
            e.setApiKey(apiKey);
            e.setApiKeyEnv(apiKeyEnv);
            e.setTimeoutSec(timeoutSec);
            e.setProxyPolicy(proxyPolicy);
            e.setDescription(description);
            e.setSymbolOverrides(symbolOverrides);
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

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey.trim(); }

        public String getApiKeyEnv() { return apiKeyEnv; }
        public void setApiKeyEnv(String apiKeyEnv) { this.apiKeyEnv = apiKeyEnv == null ? "" : apiKeyEnv.trim(); }

        public int getTimeoutSec() { return timeoutSec; }
        public void setTimeoutSec(int timeoutSec) { this.timeoutSec = timeoutSec; }

        public String getProxyPolicy() { return proxyPolicy; }
        public void setProxyPolicy(String proxyPolicy) {
            this.proxyPolicy = proxyPolicy == null ? "AUTO" : proxyPolicy.trim().toUpperCase(Locale.ROOT);
        }

        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description == null ? "" : description.trim(); }

        public Map<String, String> getSymbolOverrides() {
            if (symbolOverrides == null) {
                symbolOverrides = new LinkedHashMap<>();
            }
            return symbolOverrides;
        }

        public void setSymbolOverrides(Map<String, String> symbolOverrides) {
            this.symbolOverrides = symbolOverrides == null ? new LinkedHashMap<>() : new LinkedHashMap<>(symbolOverrides);
        }

        @JsonIgnore
        public String resolveApiKey() {
            if (apiKey != null && !apiKey.isBlank()) {
                return apiKey.trim();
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
        public boolean isApiKeyConfigured() {
            return !resolveApiKey().isBlank();
        }

        @JsonIgnore
        public String maskedApiKey() {
            String key = resolveApiKey();
            if (key.isBlank()) {
                return "";
            }
            if (key.length() <= 4) {
                return "****";
            }
            return "***" + key.substring(key.length() - 4);
        }

        public void validateAndNormalize() {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("数据源 ID 不能为空");
            }
            id = id.trim().toLowerCase(Locale.ROOT);
            if (!id.matches("[a-z0-9][a-z0-9_-]{1,47}")) {
                throw new IllegalArgumentException("数据源 ID 仅支持 2~48 位小写字母、数字、连字符或下划线: " + id);
            }
            if (name == null || name.isBlank()) {
                name = id;
            } else {
                name = name.trim();
            }
            type = (type == null || type.isBlank()) ? "YAHOO_FINANCE" : type.trim().toUpperCase(Locale.ROOT);
            if (!SUPPORTED_TYPES.contains(type)) {
                throw new IllegalArgumentException("不支持的数据源类型: " + type + "（支持: " + SUPPORTED_TYPES + "）");
            }
            if (priority < 1 || priority > 999) {
                throw new IllegalArgumentException("priority 必须在 1 ~ 999 之间");
            }
            if (timeoutSec < 2 || timeoutSec > 60) {
                throw new IllegalArgumentException("timeoutSec 必须在 2 ~ 60 秒之间");
            }
            if (proxyPolicy == null || proxyPolicy.isBlank() || !PROXY_POLICIES.contains(proxyPolicy.trim().toUpperCase(Locale.ROOT))) {
                proxyPolicy = ("EASTMONEY".equals(type) || "SINA_FX".equals(type) || "MT5_LOCAL".equals(type) || "LOCAL_CSV".equals(type))
                        ? "DIRECT" : "AUTO";
            } else {
                proxyPolicy = proxyPolicy.trim().toUpperCase(Locale.ROOT);
            }
            if (!"LOCAL_CSV".equals(type) && !"MT5_LOCAL".equals(type) && (baseUrl == null || baseUrl.isBlank())) {
                if ("EASTMONEY".equals(type)) {
                    baseUrl = "https://push2his.eastmoney.com";
                } else if ("SINA_FX".equals(type)) {
                    baseUrl = "https://vip.stock.finance.sina.com.cn";
                } else {
                    throw new IllegalArgumentException("远程数据源必须配置 baseUrl: " + id);
                }
            }
            if (baseUrl != null && baseUrl.endsWith("/") && baseUrl.length() > 1) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            }
            Map<String, String> cleanOverrides = new LinkedHashMap<>();
            if (symbolOverrides != null) {
                for (Map.Entry<String, String> e : symbolOverrides.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isBlank()) {
                        cleanOverrides.put(e.getKey().trim().toUpperCase(Locale.ROOT), e.getValue().trim());
                    }
                }
            }
            symbolOverrides = cleanOverrides;
        }

        public SourceEntry copy() {
            return SourceEntry.of(id, name, type, enabled, priority, baseUrl, apiKey, apiKeyEnv,
                    timeoutSec, proxyPolicy, description, symbolOverrides);
        }
    }
}
