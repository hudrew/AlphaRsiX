package com.quant.alpharsix.backtest.datasource;

import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.LangChain4jModelFactory;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.backtest.loader.WebhookAlertNotifier;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Unified External API & Data Source Hub.
 * Manages:
 *  - Global outbound proxy & shared OutboundHttpClientFactory (hot-reloadable)
 *  - Macro factor multi-source registry, real-time switching, probing & auto-failover
 *  - Economic calendar multi-source registry, real-time switching, probing & auto-failover
 *  - Multi-channel Webhooks (DingTalk / Feishu / WeCom / Generic) + failover alerts
 *  - Unified overview & parallel full-stack health check across all 6 external domains
 */
public final class ExternalDataSourceHub {
    private static final Logger log = LoggerFactory.getLogger(ExternalDataSourceHub.class);
    private static final int MAX_EVENTS = 50;

    private final Path configPath;
    private final OutboundHttpClientFactory httpFactory;
    private final Object configLock = new Object();

    private final Map<String, Map<String, Object>> macroHealth = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> calendarHealth = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> webhookHealth = new ConcurrentHashMap<>();
    private final Deque<Map<String, Object>> failoverLog = new ArrayDeque<>(MAX_EVENTS);

    private volatile ExternalSourcesConfig currentConfig;
    private volatile String lastLoadWarning = "";
    private volatile Map<String, Object> lastProxyTest;
    private volatile Map<String, Object> lastFullCheckReport;

    public ExternalDataSourceHub(Path configPath) {
        this.configPath = configPath;
        this.currentConfig = loadConfigSafe(configPath);
        this.httpFactory = new OutboundHttpClientFactory(this.currentConfig.getProxy());
    }

    private ExternalSourcesConfig loadConfigSafe(Path path) {
        try {
            ExternalSourcesConfig loaded = ExternalSourcesConfig.loadYamlOrDefault(path);
            this.lastLoadWarning = "";
            return loaded;
        } catch (Exception ex) {
            Path backup = com.quant.alpharsix.common.util.AtomicFileUtils.backupCorruptFileQuietly(path);
            String backupHint = backup != null ? (" (backup: " + backup.getFileName() + ")") : "";
            this.lastLoadWarning = "外部数据源配置文件加载失败，已暂用默认值" + backupHint + ": " + ex.getMessage();
            log.error("Failed to load external sources config from {}{}: {}", path, backupHint, ex.getMessage());
            return ExternalSourcesConfig.builtInDefaults();
        }
    }

    public String getLastLoadWarning() {
        return lastLoadWarning;
    }

    public ExternalSourcesConfig reloadFromDisk() {
        synchronized (configLock) {
            ExternalSourcesConfig reloaded = loadConfigSafe(configPath);
            this.currentConfig = reloaded;
            this.httpFactory.updateConfig(reloaded.getProxy());
            return reloaded.copy();
        }
    }

    public Map<String, String> getWebhookSecretsSnapshot() {
        synchronized (configLock) {
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : currentConfig.getLocalSecrets().entrySet()) {
                if (e.getKey() != null && e.getKey().startsWith("webhook_secret:")
                        && e.getValue() != null && !e.getValue().isBlank()) {
                    out.put(e.getKey().substring("webhook_secret:".length()), e.getValue().trim());
                }
            }
            return out;
        }
    }

    public void applyWebhooksSnapshot(
            ExternalSourcesConfig.WebhookChannelsConfig webhooks,
            Map<String, String> secretsByChannelId,
            boolean persistToDisk
    ) throws IOException {
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            next.setWebhooks(webhooks != null ? webhooks.copy() : ExternalSourcesConfig.WebhookChannelsConfig.defaults());
            next.getLocalSecrets().keySet().removeIf(k -> k != null && k.startsWith("webhook_secret:"));
            if (secretsByChannelId != null) {
                for (Map.Entry<String, String> e : secretsByChannelId.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isBlank()) {
                        next.getLocalSecrets().put("webhook_secret:" + e.getKey().trim().toLowerCase(Locale.ROOT), e.getValue().trim());
                    }
                }
            }
            next.validateAndNormalize();
            if (persistToDisk && configPath != null) {
                ExternalSourcesConfig.saveYamlAtomic(configPath, next);
            }
            this.currentConfig = next;
            this.lastLoadWarning = "";
        }
    }

    public OutboundHttpClientFactory httpFactory() {
        return httpFactory;
    }

    public ExternalSourcesConfig getConfigSnapshot() {
        synchronized (configLock) {
            return currentConfig.copy();
        }
    }

    // =========================================================================
    // 1. Global Outbound Proxy Policy
    // =========================================================================

    public Map<String, Object> getProxyState() {
        ExternalSourcesConfig.ProxyConfig p = getConfigSnapshot().getProxy();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", p.getMode());
        m.put("proxyUrl", p.getProxyUrl());
        m.put("proxyPool", p.getProxyPool());
        m.put("autoFailoverProxy", p.isAutoFailoverProxy());
        m.put("fallbackDirectOnProxyFailure", p.isFallbackDirectOnProxyFailure());
        m.put("effectiveProxyUrl", httpFactory.getEffectiveProxyUrl());
        m.put("poolStatus", httpFactory.getPoolStatus());
        m.put("envHttpProxy", firstNonBlank(System.getenv("HTTPS_PROXY"), System.getenv("HTTP_PROXY")));
        m.put("noProxyHosts", p.getNoProxyHosts());
        m.put("connectTimeoutSec", p.getConnectTimeoutSec());
        m.put("testUrl", p.getTestUrl());
        m.put("lastTest", lastProxyTest);
        return m;
    }

    public Map<String, Object> updateProxy(ExternalSourcesConfig.ProxyConfig updated) throws IOException {
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            next.setProxy(updated);
            persistLocked(next);
            httpFactory.updateConfig(next.getProxy());
            log.info("Global outbound proxy policy updated (mode={}, effectiveProxy='{}', timeoutSec={})",
                    next.getProxy().getMode(), httpFactory.getEffectiveProxyUrl(), next.getProxy().getConnectTimeoutSec());
        }
        return getProxyState();
    }

    public Map<String, Object> testProxy(String customTestUrl) {
        Map<String, Object> res = httpFactory.testConnectivity(customTestUrl);
        res.put("checkedAtUtcMs", System.currentTimeMillis());
        res.put("checkedAtUtcIso", Instant.now().toString());
        this.lastProxyTest = res;
        return res;
    }

    // =========================================================================
    // 2. Macro Factor Data Sources
    // =========================================================================

    public Map<String, Object> getMacroState() {
        ExternalSourcesConfig snap = getConfigSnapshot();
        ExternalSourcesConfig.MacroSourcesConfig mcfg = snap.getMacro();
        List<Map<String, Object>> views = new ArrayList<>();
        for (ExternalSourcesConfig.MacroSourceEntry s : mcfg.getSources()) {
            String key = snap.resolveSecret("macro:" + s.getId(), s.getApiKeyEnv());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", s.getId());
            item.put("name", s.getName());
            item.put("type", s.getType());
            item.put("enabled", s.isEnabled());
            item.put("active", s.getId().equalsIgnoreCase(mcfg.getActiveSourceId()));
            item.put("priority", s.getPriority());
            item.put("baseUrl", s.getBaseUrl());
            item.put("apiKeyEnv", s.getApiKeyEnv());
            item.put("apiKeyConfigured", !key.isBlank());
            item.put("maskedApiKey", ExternalSourcesConfig.maskSecret(key));
            item.put("timeoutSec", s.getTimeoutSec());
            item.put("proxyPolicy", s.getProxyPolicy());
            item.put("description", s.getDescription());
            item.put("factorSymbolOverrides", s.getFactorSymbolOverrides());
            item.put("health", macroHealth.getOrDefault(s.getId(), defaultHealthMap(s.isEnabled())));
            views.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeSourceId", mcfg.getActiveSourceId());
        out.put("autoSwitchEnabled", mcfg.isAutoSwitchEnabled());
        out.put("cacheTtlSec", mcfg.getCacheTtlSec());
        out.put("sources", views);
        return out;
    }

    public Map<String, Object> updateMacroSettings(Boolean autoSwitchEnabled, Integer cacheTtlSec) throws IOException {
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            if (autoSwitchEnabled != null) next.getMacro().setAutoSwitchEnabled(autoSwitchEnabled);
            if (cacheTtlSec != null) next.getMacro().setCacheTtlSec(cacheTtlSec);
            persistLocked(next);
        }
        return getMacroState();
    }

    public Map<String, Object> upsertMacroSource(
            ExternalSourcesConfig.MacroSourceEntry entry,
            String apiKey,
            boolean clearApiKey
    ) throws IOException {
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            entry.validateAndNormalize();
            next.getMacro().getSources().removeIf(s -> s.getId().equalsIgnoreCase(entry.getId()));
            next.getMacro().getSources().add(entry.copy());
            updateSecretLocked(next, "macro:" + entry.getId(), apiKey, clearApiKey);
            persistLocked(next);
        }
        return getMacroState();
    }

    public Map<String, Object> deleteMacroSource(String id) throws IOException {
        return deleteDomainSource(
                id, "宏观数据源", "macro:", macroHealth,
                next -> next.getMacro().getSources(),
                (next, key) -> next.getMacro().findSource(key) != null,
                next -> next.getMacro().getActiveSourceId(),
                ExternalSourcesConfig.MacroSourceEntry::getId,
                this::getMacroState
        );
    }

    public Map<String, Object> switchMacroSource(String targetId, String mode, String reason) throws IOException {
        return switchDomainSource(
                targetId, mode, reason, "MACRO", "宏观数据源", "macro",
                (next, key) -> next.getMacro().findSource(key),
                ExternalSourcesConfig.MacroSourceEntry::isEnabled,
                ExternalSourcesConfig.MacroSourceEntry::getName,
                next -> next.getMacro().getActiveSourceId(),
                (next, key) -> next.getMacro().setActiveSourceId(key),
                this::getMacroState
        );
    }

    public Map<String, Object> testMacroSource(String sourceId, MacroFactorService macroService) {
        ExternalSourcesConfig snap = getConfigSnapshot();
        ExternalSourcesConfig.MacroSourceEntry entry = snap.getMacro().findSource(sourceId);
        if (entry == null) throw new IllegalArgumentException("宏观数据源不存在: " + sourceId);
        String key = snap.resolveSecret("macro:" + entry.getId(), entry.getApiKeyEnv());
        Map<String, Object> res = macroService.probeSource(entry, key);
        recordSimpleHealth(macroHealth, entry.getId(), Boolean.TRUE.equals(res.get("ok")),
                ((Number) res.getOrDefault("latencyMs", 0L)).longValue(),
                String.valueOf(res.getOrDefault("message", "")), entry.isEnabled());
        return res;
    }

    // =========================================================================
    // 3. Economic Calendar Data Sources
    // =========================================================================

    public Map<String, Object> getCalendarState() {
        ExternalSourcesConfig snap = getConfigSnapshot();
        ExternalSourcesConfig.CalendarSourcesConfig ccfg = snap.getCalendar();
        List<Map<String, Object>> views = new ArrayList<>();
        for (ExternalSourcesConfig.CalendarSourceEntry s : ccfg.getSources()) {
            String key = snap.resolveSecret("calendar:" + s.getId(), s.getApiKeyEnv());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", s.getId());
            item.put("name", s.getName());
            item.put("type", s.getType());
            item.put("enabled", s.isEnabled());
            item.put("active", s.getId().equalsIgnoreCase(ccfg.getActiveSourceId()));
            item.put("priority", s.getPriority());
            item.put("urls", s.getUrls());
            item.put("apiKeyEnv", s.getApiKeyEnv());
            item.put("apiKeyConfigured", !key.isBlank());
            item.put("maskedApiKey", ExternalSourcesConfig.maskSecret(key));
            item.put("timeoutSec", s.getTimeoutSec());
            item.put("proxyPolicy", s.getProxyPolicy());
            item.put("description", s.getDescription());
            item.put("health", calendarHealth.getOrDefault(s.getId(), defaultHealthMap(s.isEnabled())));
            views.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeSourceId", ccfg.getActiveSourceId());
        out.put("autoSwitchEnabled", ccfg.isAutoSwitchEnabled());
        out.put("fallbackToSeedOnFailure", ccfg.isFallbackToSeedOnFailure());
        out.put("sources", views);
        return out;
    }

    public Map<String, Object> updateCalendarSettings(Boolean autoSwitchEnabled, Boolean fallbackToSeed) throws IOException {
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            if (autoSwitchEnabled != null) next.getCalendar().setAutoSwitchEnabled(autoSwitchEnabled);
            if (fallbackToSeed != null) next.getCalendar().setFallbackToSeedOnFailure(fallbackToSeed);
            persistLocked(next);
        }
        return getCalendarState();
    }

    public Map<String, Object> upsertCalendarSource(
            ExternalSourcesConfig.CalendarSourceEntry entry,
            String apiKey,
            boolean clearApiKey
    ) throws IOException {
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            entry.validateAndNormalize();
            next.getCalendar().getSources().removeIf(s -> s.getId().equalsIgnoreCase(entry.getId()));
            next.getCalendar().getSources().add(entry.copy());
            updateSecretLocked(next, "calendar:" + entry.getId(), apiKey, clearApiKey);
            persistLocked(next);
        }
        return getCalendarState();
    }

    public Map<String, Object> deleteCalendarSource(String id) throws IOException {
        return deleteDomainSource(
                id, "财经日历源", "calendar:", calendarHealth,
                next -> next.getCalendar().getSources(),
                (next, key) -> next.getCalendar().findSource(key) != null,
                next -> next.getCalendar().getActiveSourceId(),
                ExternalSourcesConfig.CalendarSourceEntry::getId,
                this::getCalendarState
        );
    }

    public Map<String, Object> switchCalendarSource(String targetId, String mode, String reason) throws IOException {
        return switchDomainSource(
                targetId, mode, reason, "CALENDAR", "财经日历源", "calendar",
                (next, key) -> next.getCalendar().findSource(key),
                ExternalSourcesConfig.CalendarSourceEntry::isEnabled,
                ExternalSourcesConfig.CalendarSourceEntry::getName,
                next -> next.getCalendar().getActiveSourceId(),
                (next, key) -> next.getCalendar().setActiveSourceId(key),
                this::getCalendarState
        );
    }

    private <T> Map<String, Object> deleteDomainSource(
            String id,
            String labelCn,
            String secretPrefix,
            Map<String, Map<String, Object>> healthMap,
            java.util.function.Function<ExternalSourcesConfig, List<T>> sourcesGetter,
            java.util.function.BiPredicate<ExternalSourcesConfig, String> existsCheck,
            java.util.function.Function<ExternalSourcesConfig, String> activeIdGetter,
            java.util.function.Function<T, String> idGetter,
            java.util.function.Supplier<Map<String, Object>> stateSupplier
    ) throws IOException {
        String key = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            if (!existsCheck.test(next, key)) {
                throw new IllegalArgumentException(labelCn + "不存在: " + key);
            }
            List<T> sources = sourcesGetter.apply(next);
            if (sources.size() <= 1) {
                throw new IllegalArgumentException("至少需要保留一个" + labelCn);
            }
            if (key.equalsIgnoreCase(activeIdGetter.apply(next))) {
                throw new IllegalArgumentException("不能删除当前活跃" + labelCn + "，请先切换后再删除");
            }
            sources.removeIf(s -> idGetter.apply(s).equalsIgnoreCase(key));
            next.getLocalSecrets().remove(secretPrefix + key);
            healthMap.remove(key);
            persistLocked(next);
        }
        return stateSupplier.get();
    }

    private <T> Map<String, Object> switchDomainSource(
            String targetId,
            String mode,
            String reason,
            String domainCode,
            String labelCn,
            String stateKey,
            java.util.function.BiFunction<ExternalSourcesConfig, String, T> finder,
            java.util.function.Predicate<T> enabledCheck,
            java.util.function.Function<T, String> nameGetter,
            java.util.function.Function<ExternalSourcesConfig, String> activeIdGetter,
            java.util.function.BiConsumer<ExternalSourcesConfig, String> activeIdSetter,
            java.util.function.Supplier<Map<String, Object>> stateSupplier
    ) throws IOException {
        String key = targetId == null ? "" : targetId.trim().toLowerCase(Locale.ROOT);
        String fromId;
        String toName;
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            T target = finder.apply(next, key);
            if (target == null) throw new IllegalArgumentException(labelCn + "不存在: " + key);
            if (!enabledCheck.test(target)) throw new IllegalArgumentException("目标" + labelCn + "已禁用，请先启用: " + nameGetter.apply(target));
            fromId = activeIdGetter.apply(next);
            toName = nameGetter.apply(target);
            if (!fromId.equalsIgnoreCase(key)) {
                activeIdSetter.accept(next, key);
                persistLocked(next);
                recordUnifiedSwitch(domainCode, fromId, key, mode, reason);
            }
        }
        return Map.of("switched", !fromId.equalsIgnoreCase(key), "fromSourceId", fromId,
                "activeSourceId", key, "activeSourceName", toName, stateKey, stateSupplier.get());
    }

    public Map<String, Object> testCalendarSource(
            String sourceId,
            EconomicCalendarService calendarService,
            InstrumentRegistry registry
    ) {
        ExternalSourcesConfig snap = getConfigSnapshot();
        ExternalSourcesConfig.CalendarSourceEntry entry = snap.getCalendar().findSource(sourceId);
        if (entry == null) throw new IllegalArgumentException("财经日历源不存在: " + sourceId);
        String key = snap.resolveSecret("calendar:" + entry.getId(), entry.getApiKeyEnv());
        Map<String, Object> res = calendarService.probeSource(entry, key, registry);
        recordSimpleHealth(calendarHealth, entry.getId(), Boolean.TRUE.equals(res.get("ok")),
                ((Number) res.getOrDefault("latencyMs", 0L)).longValue(),
                String.valueOf(res.getOrDefault("message", "")), entry.isEnabled());
        return res;
    }

    // =========================================================================
    // 4. Multi-Channel Webhooks & Failover Notification
    // =========================================================================

    public Map<String, Object> getWebhooksState() {
        ExternalSourcesConfig snap = getConfigSnapshot();
        ExternalSourcesConfig.WebhookChannelsConfig wcfg = snap.getWebhooks();
        List<Map<String, Object>> views = new ArrayList<>();
        for (ExternalSourcesConfig.WebhookChannelEntry ch : wcfg.getChannels()) {
            String resolvedUrl = ch.resolveUrl(snap);
            String secret = snap.resolveSecret("webhook_secret:" + ch.getId(), ch.getSecretEnv());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", ch.getId());
            item.put("name", ch.getName());
            item.put("provider", ch.getProvider());
            item.put("enabled", ch.isEnabled());
            item.put("url", ch.getUrl());
            item.put("urlEnv", ch.getUrlEnv());
            item.put("urlConfigured", !resolvedUrl.isBlank());
            item.put("secretEnv", ch.getSecretEnv());
            item.put("secretConfigured", !secret.isBlank());
            item.put("maskedSecret", ExternalSourcesConfig.maskSecret(secret));
            item.put("notifyAlerts", ch.isNotifyAlerts());
            item.put("notifyBriefings", ch.isNotifyBriefings());
            item.put("notifyFailover", ch.isNotifyFailover());
            item.put("description", ch.getDescription());
            item.put("health", webhookHealth.getOrDefault(ch.getId(), defaultHealthMap(ch.isEnabled())));
            views.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notifyOnDataSourceFailover", wcfg.isNotifyOnDataSourceFailover());
        out.put("channels", views);
        return out;
    }

    public Map<String, Object> updateWebhookSettings(Boolean notifyOnDataSourceFailover) throws IOException {
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            if (notifyOnDataSourceFailover != null) {
                next.getWebhooks().setNotifyOnDataSourceFailover(notifyOnDataSourceFailover);
            }
            persistLocked(next);
        }
        return getWebhooksState();
    }

    public Map<String, Object> upsertWebhookChannel(
            ExternalSourcesConfig.WebhookChannelEntry entry,
            String secret,
            boolean clearSecret
    ) throws IOException {
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            entry.validateAndNormalize();
            next.getWebhooks().getChannels().removeIf(c -> c.getId().equalsIgnoreCase(entry.getId()));
            next.getWebhooks().getChannels().add(entry.copy());
            updateSecretLocked(next, "webhook_secret:" + entry.getId(), secret, clearSecret);
            persistLocked(next);
        }
        return getWebhooksState();
    }

    public Map<String, Object> deleteWebhookChannel(String id) throws IOException {
        String key = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        synchronized (configLock) {
            ExternalSourcesConfig next = currentConfig.copy();
            if (next.getWebhooks().findChannel(key) == null) {
                throw new IllegalArgumentException("Webhook 通道不存在: " + key);
            }
            next.getWebhooks().getChannels().removeIf(c -> c.getId().equalsIgnoreCase(key));
            next.getLocalSecrets().remove("webhook_secret:" + key);
            webhookHealth.remove(key);
            persistLocked(next);
        }
        return getWebhooksState();
    }

    public Map<String, Object> testWebhookChannel(String channelId) {
        ExternalSourcesConfig snap = getConfigSnapshot();
        ExternalSourcesConfig.WebhookChannelEntry ch = snap.getWebhooks().findChannel(channelId);
        if (ch == null) throw new IllegalArgumentException("Webhook 通道不存在: " + channelId);
        String url = ch.resolveUrl(snap);
        if (url.isBlank()) {
            throw new IllegalArgumentException("该 Webhook 通道尚未配置有效的 URL");
        }
        String secret = snap.resolveSecret("webhook_secret:" + ch.getId(), ch.getSecretEnv());
        long t0 = System.currentTimeMillis();
        int httpStatus = WebhookAlertNotifier.sendChannelMessage(
                url,
                ch.getProvider(),
                "Market Alpharsix Control · 外部接口通道连通性测试",
                "[INFO] Market Alpharsix Control 外部数据源中心 Webhook 通道「" + ch.getName() + "」连通性测试成功 (" + Instant.now() + ")",
                secret,
                httpFactory
        );
        long latency = System.currentTimeMillis() - t0;
        boolean ok = httpStatus >= 200 && httpStatus < 300;
        String msg = ok ? ("推送成功 (HTTP " + httpStatus + ")") : ("推送失败 (HTTP " + httpStatus + ")");
        recordSimpleHealth(webhookHealth, ch.getId(), ok, latency, msg, ch.isEnabled());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("channelId", ch.getId());
        res.put("name", ch.getName());
        res.put("ok", ok);
        res.put("httpStatus", httpStatus);
        res.put("latencyMs", latency);
        res.put("message", msg);
        return res;
    }

    public void notifyDataSourceFailoverAsync(String domain, String fromId, String toId, String mode, String reason) {
        recordUnifiedSwitch(domain, fromId, toId, mode, reason);
        if ("MANUAL".equalsIgnoreCase(mode)) {
            return; // Only push webhook alerts for automatic failover events
        }
        ExternalSourcesConfig snap = getConfigSnapshot();
        if (!snap.getWebhooks().isNotifyOnDataSourceFailover()) {
            return;
        }
        List<ExternalSourcesConfig.WebhookChannelEntry> targets = snap.getWebhooks().getChannels().stream()
                .filter(c -> c.isEnabled() && c.isNotifyFailover() && !c.resolveUrl(snap).isBlank())
                .toList();
        if (targets.isEmpty()) {
            return;
        }
        String title = "[数据源自动切换告警] " + domain + ": " + fromId + " -> " + toId;
        String text = title + "\n触发方式: " + mode + "\n原因: " + reason + "\n时间(UTC): " + Instant.now();
        Thread.ofVirtual().name("failover-webhook").start(() -> {
            for (ExternalSourcesConfig.WebhookChannelEntry ch : targets) {
                try {
                    String url = ch.resolveUrl(snap);
                    String secret = snap.resolveSecret("webhook_secret:" + ch.getId(), ch.getSecretEnv());
                    int status = WebhookAlertNotifier.sendChannelMessage(url, ch.getProvider(), title, text, secret, httpFactory);
                    recordSimpleHealth(webhookHealth, ch.getId(), status >= 200 && status < 300, 0L,
                            "故障告警推送 HTTP " + status, true);
                } catch (Exception ex) {
                    log.warn("Failed to push failover alert to webhook {}: {}", ch.getId(), ex.getMessage());
                }
            }
        });
    }

    public void dispatchIndicatorAlertToChannels(AlertSignal signal, long freshCutoffMs) {
        dispatchIndicatorAlertToChannels(signal, freshCutoffMs, null);
    }

    public void dispatchIndicatorAlertToChannels(AlertSignal signal, long freshCutoffMs, IndicatorConfig.AlertConfig alertCfg) {
        if (signal == null || signal.utcTimestampMs() < freshCutoffMs) return;
        if (WebhookAlertNotifier.isMutedByQuietHours(System.currentTimeMillis(), alertCfg, signal.severity())) {
            return;
        }
        ExternalSourcesConfig snap = getConfigSnapshot();
        for (ExternalSourcesConfig.WebhookChannelEntry ch : snap.getWebhooks().getChannels()) {
            if (!ch.isEnabled() || !ch.isNotifyAlerts()) continue;
            String url = ch.resolveUrl(snap);
            if (url.isBlank()) continue;
            String secret = snap.resolveSecret("webhook_secret:" + ch.getId(), ch.getSecretEnv());
            WebhookAlertNotifier notifier = new WebhookAlertNotifier(
                    ch.getId(), ch.getProvider(), secret, url, freshCutoffMs, httpFactory
            );
            long started = System.nanoTime();
            notifier.deliverAlert(signal).ifPresent(result -> recordSimpleHealth(
                    webhookHealth, ch.getId(), result.delivered(), (System.nanoTime() - started) / 1_000_000L,
                    "自动行情告警：" + (result.status() == -2 ? "服务端未确认接收"
                            : result.status() == -1 ? "网络请求未确认" : "HTTP " + result.status())
                            + "（尝试 " + result.attempts() + " 次）", true));
        }
    }

    // =========================================================================
    // 5. Unified Overview & Full-Stack Health Check
    // =========================================================================

    public Map<String, Object> buildOverview(
            KlineDataSourceManager klineManager,
            Map<String, Object> klineHealthScheduler,
            AiAdvisorConfig aiConfig
    ) {
        Map<String, Object> klineState = new LinkedHashMap<>(klineManager.getFullState());
        if (klineHealthScheduler != null) {
            klineState.put("healthCheckScheduler", klineHealthScheduler);
        }

        Map<String, Object> aiSummary = buildAiDomainSummary(aiConfig);
        Map<String, Object> macroState = getMacroState();
        Map<String, Object> calendarState = getCalendarState();
        Map<String, Object> webhooksState = getWebhooksState();
        Map<String, Object> proxyState = getProxyState();

        List<Map<String, Object>> historyCopy;
        synchronized (failoverLog) {
            historyCopy = new ArrayList<>(failoverLog);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configPath", configPath != null ? configPath.toString() : "");
        out.put("secretsPath", ExternalSourcesConfig.secretsPathFor(configPath) != null
                ? ExternalSourcesConfig.secretsPathFor(configPath).toString() : "");
        out.put("kline", klineState);
        out.put("macro", macroState);
        out.put("calendar", calendarState);
        out.put("ai", aiSummary);
        out.put("webhooks", webhooksState);
        out.put("proxy", proxyState);
        out.put("failoverLog", historyCopy);
        out.put("lastFullCheck", lastFullCheckReport);
        return out;
    }

    public Map<String, Object> runFullHealthCheck(
            KlineDataSourceManager klineManager,
            MacroFactorService macroService,
            EconomicCalendarService calendarService,
            InstrumentRegistry registry,
            AiAdvisorConfig aiConfig,
            boolean allowAutoSwitch
    ) {
        long t0 = System.currentTimeMillis();
        ExternalSourcesConfig snap = getConfigSnapshot();

        Map<String, Object> klineReport;
        Map<String, Object> macroReport;
        Map<String, Object> calendarReport;
        Map<String, Object> proxyReport;
        Map<String, Object> aiReport;

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Map<String, Object>> klineFut = CompletableFuture.supplyAsync(
                    () -> klineManager.checkAllSourcesHealth(allowAutoSwitch), pool);
            CompletableFuture<Map<String, Object>> macroFut = CompletableFuture.supplyAsync(
                    () -> checkAllMacroSources(snap, macroService, allowAutoSwitch), pool);
            CompletableFuture<Map<String, Object>> calFut = CompletableFuture.supplyAsync(
                    () -> checkAllCalendarSources(snap, calendarService, registry, allowAutoSwitch), pool);
            CompletableFuture<Map<String, Object>> proxyFut = CompletableFuture.supplyAsync(
                    () -> testProxy(null), pool);
            CompletableFuture<Map<String, Object>> aiFut = CompletableFuture.supplyAsync(
                    () -> checkActiveAiModel(aiConfig), pool);

            klineReport = klineFut.join();
            macroReport = macroFut.join();
            calendarReport = calFut.join();
            proxyReport = proxyFut.join();
            aiReport = aiFut.join();
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("checkedAtUtcMs", System.currentTimeMillis());
        report.put("checkedAtUtcIso", Instant.now().toString());
        report.put("elapsedMs", System.currentTimeMillis() - t0);
        report.put("kline", klineReport);
        report.put("macro", macroReport);
        report.put("calendar", calendarReport);
        report.put("proxy", proxyReport);
        report.put("ai", aiReport);
        this.lastFullCheckReport = report;
        return report;
    }

    private Map<String, Object> checkAllMacroSources(
            ExternalSourcesConfig snap,
            MacroFactorService macroService,
            boolean allowAutoSwitch
    ) {
        List<ExternalSourcesConfig.MacroSourceEntry> enabled = snap.getMacro().getSources().stream()
                .filter(ExternalSourcesConfig.MacroSourceEntry::isEnabled)
                .toList();
        Map<String, Map<String, Object>> probes = new LinkedHashMap<>();
        int okCount = 0;
        for (ExternalSourcesConfig.MacroSourceEntry s : enabled) {
            Map<String, Object> r = testMacroSource(s.getId(), macroService);
            probes.put(s.getId(), r);
            if (Boolean.TRUE.equals(r.get("ok"))) okCount++;
        }
        boolean autoSwitched = false;
        String activeId = snap.getMacro().getActiveSourceId();
        Map<String, Object> activeProbe = probes.get(activeId);
        if (allowAutoSwitch && snap.getMacro().isAutoSwitchEnabled()
                && (activeProbe == null || !Boolean.TRUE.equals(activeProbe.get("ok")))) {
            ExternalSourcesConfig.MacroSourceEntry backup = enabled.stream()
                    .filter(s -> !s.getId().equalsIgnoreCase(activeId))
                    .filter(s -> Boolean.TRUE.equals(probes.getOrDefault(s.getId(), Map.of()).get("ok")))
                    .min(Comparator.comparingInt(ExternalSourcesConfig.MacroSourceEntry::getPriority))
                    .orElse(null);
            if (backup != null) {
                try {
                    String reason = "全链路巡检发现宏观主源 " + activeId + " 异常，自动切换至 " + backup.getName();
                    switchMacroSource(backup.getId(), "AUTO_HEALTH_CHECK", reason);
                    notifyDataSourceFailoverAsync("MACRO", activeId, backup.getId(), "AUTO_HEALTH_CHECK", reason);
                    autoSwitched = true;
                } catch (Exception ex) {
                    log.warn("Auto failover of macro source {} -> {} failed: {}", activeId, backup.getId(), ex.getMessage());
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checkedCount", enabled.size());
        out.put("healthyCount", okCount);
        out.put("activeSourceId", currentConfig.getMacro().getActiveSourceId());
        out.put("autoSwitched", autoSwitched);
        out.put("probes", probes);
        return out;
    }

    private Map<String, Object> checkAllCalendarSources(
            ExternalSourcesConfig snap,
            EconomicCalendarService calendarService,
            InstrumentRegistry registry,
            boolean allowAutoSwitch
    ) {
        List<ExternalSourcesConfig.CalendarSourceEntry> enabled = snap.getCalendar().getSources().stream()
                .filter(ExternalSourcesConfig.CalendarSourceEntry::isEnabled)
                .toList();
        Map<String, Map<String, Object>> probes = new LinkedHashMap<>();
        int okCount = 0;
        for (ExternalSourcesConfig.CalendarSourceEntry s : enabled) {
            Map<String, Object> r = testCalendarSource(s.getId(), calendarService, registry);
            probes.put(s.getId(), r);
            if (Boolean.TRUE.equals(r.get("ok"))) okCount++;
        }
        boolean autoSwitched = false;
        String activeId = snap.getCalendar().getActiveSourceId();
        Map<String, Object> activeProbe = probes.get(activeId);
        if (allowAutoSwitch && snap.getCalendar().isAutoSwitchEnabled()
                && (activeProbe == null || !Boolean.TRUE.equals(activeProbe.get("ok")))) {
            ExternalSourcesConfig.CalendarSourceEntry backup = enabled.stream()
                    .filter(s -> !s.getId().equalsIgnoreCase(activeId))
                    .filter(s -> Boolean.TRUE.equals(probes.getOrDefault(s.getId(), Map.of()).get("ok")))
                    .min(Comparator.comparingInt(ExternalSourcesConfig.CalendarSourceEntry::getPriority))
                    .orElse(null);
            if (backup != null) {
                try {
                    String reason = "全链路巡检发现财经日历主源 " + activeId + " 异常，自动切换至 " + backup.getName();
                    switchCalendarSource(backup.getId(), "AUTO_HEALTH_CHECK", reason);
                    notifyDataSourceFailoverAsync("CALENDAR", activeId, backup.getId(), "AUTO_HEALTH_CHECK", reason);
                    autoSwitched = true;
                } catch (Exception ex) {
                    log.warn("Auto failover of calendar source {} -> {} failed: {}", activeId, backup.getId(), ex.getMessage());
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checkedCount", enabled.size());
        out.put("healthyCount", okCount);
        out.put("activeSourceId", currentConfig.getCalendar().getActiveSourceId());
        out.put("autoSwitched", autoSwitched);
        out.put("probes", probes);
        return out;
    }

    private Map<String, Object> checkActiveAiModel(AiAdvisorConfig aiConfig) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (aiConfig == null) {
            out.put("ok", true);
            out.put("mode", "mock");
            out.put("message", "未加载 AI 配置，默认 mock 模式");
            return out;
        }
        aiConfig.ensureNormalized();
        String mode = aiConfig.getMode();
        out.put("mode", mode);
        out.put("activeModelId", aiConfig.getActiveModelId());
        if (!"live".equalsIgnoreCase(mode)) {
            out.put("ok", true);
            out.put("latencyMs", 0L);
            out.put("message", "当前为 " + mode + " 模式（零外网消耗，确定性就绪）");
            return out;
        }
        var opt = aiConfig.findModel(aiConfig.getActiveModelId());
        if (opt.isEmpty()) {
            out.put("ok", false);
            out.put("message", "未找到活跃模型档案: " + aiConfig.getActiveModelId());
            return out;
        }
        AiAdvisorConfig.ModelProfile prof = opt.get();
        String key = aiConfig.resolveApiKeyFor(prof);
        LangChain4jModelFactory.ModelConnectionTestResult test = LangChain4jModelFactory.testModelConnection(prof, key);
        out.put("ok", test.ok());
        out.put("latencyMs", test.latencyMs());
        out.put("endpoint", test.endpoint());
        out.put("message", test.ok() ? "连通正常" : (test.errorMessage() != null ? test.errorMessage() : "连接失败"));
        return out;
    }

    private Map<String, Object> buildAiDomainSummary(AiAdvisorConfig aiConfig) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (aiConfig == null) {
            m.put("mode", "mock");
            m.put("models", List.of());
            return m;
        }
        aiConfig.ensureNormalized();
        m.put("mode", aiConfig.getMode());
        m.put("activeModelId", aiConfig.getActiveModelId());
        m.put("fallbackModelId", aiConfig.getFallbackModelId());
        m.put("timeoutMs", aiConfig.getTimeoutMs());
        List<Map<String, Object>> modelViews = new ArrayList<>();
        for (AiAdvisorConfig.ModelProfile p : aiConfig.getModels()) {
            String resolvedKey = aiConfig.resolveApiKeyFor(p);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", p.getId());
            item.put("name", p.getName());
            item.put("protocol", p.getProtocol());
            item.put("vendor", p.getVendor());
            item.put("modelName", p.getModelName());
            item.put("baseUrl", p.resolveBaseUrl());
            item.put("enabled", p.isEnabled());
            item.put("active", p.getId().equalsIgnoreCase(aiConfig.getActiveModelId()));
            item.put("fallback", p.getId().equalsIgnoreCase(aiConfig.getFallbackModelId()));
            item.put("apiKeyEnv", p.getApiKeyEnv());
            item.put("apiKeyConfigured", !resolvedKey.isBlank() || "OLLAMA".equalsIgnoreCase(p.getProtocol()));
            item.put("maskedApiKey", ExternalSourcesConfig.maskSecret(resolvedKey));
            item.put("notes", p.getNotes());
            modelViews.add(item);
        }
        m.put("models", modelViews);
        return m;
    }

    // =========================================================================
    // Internal Helpers
    // =========================================================================

    private void persistLocked(ExternalSourcesConfig next) throws IOException {
        next.validateAndNormalize();
        if (configPath != null) {
            ExternalSourcesConfig.saveYamlAtomic(configPath, next);
        }
        this.currentConfig = next;
        this.lastLoadWarning = "";
    }

    private static void updateSecretLocked(ExternalSourcesConfig cfg, String secretKey, String incoming, boolean clear) {
        if (clear) {
            cfg.getLocalSecrets().remove(secretKey);
        } else if (incoming != null && !incoming.isBlank() && !incoming.trim().startsWith("***")) {
            cfg.getLocalSecrets().put(secretKey, incoming.trim());
        }
    }

    private void recordSimpleHealth(
            Map<String, Map<String, Object>> store,
            String id,
            boolean ok,
            long latencyMs,
            String message,
            boolean enabled
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", !enabled ? "DISABLED" : (ok ? "HEALTHY" : "UNHEALTHY"));
        m.put("ok", ok);
        m.put("latencyMs", latencyMs);
        m.put("message", message);
        m.put("lastCheckedUtcMs", System.currentTimeMillis());
        m.put("lastCheckedUtcIso", Instant.now().toString());
        store.put(id, m);
    }

    private static Map<String, Object> defaultHealthMap(boolean enabled) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", enabled ? "UNKNOWN" : "DISABLED");
        m.put("ok", null);
        m.put("latencyMs", null);
        m.put("message", enabled ? "尚未探测" : "已禁用");
        m.put("lastCheckedUtcMs", 0L);
        return m;
    }

    private void recordUnifiedSwitch(String domain, String fromId, String toId, String mode, String reason) {
        long now = System.currentTimeMillis();
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("domain", domain);
        ev.put("timestampUtcMs", now);
        ev.put("timestampUtcIso", Instant.ofEpochMilli(now).toString());
        ev.put("fromSourceId", fromId);
        ev.put("toSourceId", toId);
        ev.put("mode", mode == null ? "MANUAL" : mode);
        ev.put("reason", reason == null ? "" : reason);
        synchronized (failoverLog) {
            failoverLog.addFirst(ev);
            while (failoverLog.size() > MAX_EVENTS) {
                failoverLog.removeLast();
            }
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }
}
