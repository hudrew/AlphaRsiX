package com.quant.alpharsix.backtest.datasource;

import com.quant.alpharsix.common.util.CryptoHashUtils;

import com.quant.alpharsix.common.model.TickProvenance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Central manager for K-line data sources:
 * - CRUD + priority & YAML atomic persistence (config/kline-datasources.yaml)
 * - Real-time manual switching without server restart
 * - Parallel health probing with consecutive failure tracking & latency metrics
 * - Auto-switch toggle (autoSwitchEnabled) for both periodic health checks and runtime sync failover
 * - Atomic MT5 tick CSV + strictly causal H1/H4/D1 warmup CSV generation
 */
public final class KlineDataSourceManager {
    private static final Logger log = LoggerFactory.getLogger(KlineDataSourceManager.class);
    private static final DateTimeFormatter DATE_FMT = com.quant.alpharsix.common.util.UtcFormatters.UTC_MT5_DATE;
    private static final DateTimeFormatter TIME_FMT = com.quant.alpharsix.common.util.UtcFormatters.UTC_MT5_TIME;
    private static final int MAX_SWITCH_HISTORY = 50;

    private record SymbolFormatMeta(double spreadPrice, int decimals) {}

    private volatile com.quant.alpharsix.backtest.loader.InstrumentRegistry instrumentRegistry =
            com.quant.alpharsix.backtest.loader.InstrumentRegistry.builtInDefaults();

    public void setInstrumentRegistry(com.quant.alpharsix.backtest.loader.InstrumentRegistry registry) {
        if (registry != null) {
            this.instrumentRegistry = registry;
        }
    }

    private SymbolFormatMeta resolveFormatMeta(String sym) {
        var reg = this.instrumentRegistry;
        com.quant.alpharsix.common.model.InstrumentSpec spec = reg != null ? reg.find(sym) : null;
        if (spec != null) {
            double pip = spec.pipSize();
            int decimals = pip >= 0.05 ? 2 : (pip >= 0.005 ? 3 : 5);
            double spreadPrice = Math.max(pip * Math.max(0.8, spec.defaultSlippageNormalPips() * 0.5), pip * 0.5);
            return new SymbolFormatMeta(spreadPrice, decimals);
        }
        return inferFormatMeta(sym);
    }

    public static final class SourceHealthState {
        public volatile String status = "UNKNOWN"; // HEALTHY | DEGRADED | STALE | UNHEALTHY | DISABLED | UNKNOWN
        public volatile long lastCheckedUtcMs = 0L;
        public volatile long lastSuccessUtcMs = 0L;
        public volatile long latencyMs = -1L;
        public volatile int consecutiveFailures = 0;
        public volatile int consecutiveSuccesses = 0;
        public volatile long totalChecks = 0L;
        public volatile long successChecks = 0L;
        public volatile long failedChecks = 0L;
        public volatile String lastError = null;
        public volatile String lastMessage = null;
        public volatile String lastBarUtcIso = null;
        public volatile long lastBarUtcMs = 0L;
        public volatile long barAgeSec = -1L;
        public volatile boolean stale = false;
        public volatile Double lastClose = null;
        public volatile int barsReturned = 0;

        public synchronized void recordProbe(
                KlineDataSourceAdapter.HealthProbeResult probe,
                int failureThreshold,
                boolean enabled,
                boolean isOfflineFallback,
                int maxStaleSec,
                boolean marketOpenNow
        ) {
            long now = System.currentTimeMillis();
            this.lastCheckedUtcMs = now;
            this.totalChecks++;
            this.latencyMs = probe.latencyMs();
            this.barsReturned = probe.barsReturned();
            this.lastMessage = probe.message();

            long parsedBarMs = parseIsoUtcMs(probe.lastBarUtcIso());
            if (parsedBarMs > 0L) {
                this.lastBarUtcMs = parsedBarMs;
                this.barAgeSec = Math.max(0L, (now - parsedBarMs) / 1000L);
            } else {
                this.barAgeSec = -1L;
            }

            boolean isStaleNow = false;
            if (probe.ok() && !isOfflineFallback && marketOpenNow && maxStaleSec > 0 && parsedBarMs > 0L) {
                if (this.barAgeSec > maxStaleSec) {
                    isStaleNow = true;
                }
            }
            this.stale = isStaleNow;

            if (probe.ok() && !isStaleNow) {
                this.successChecks++;
                this.consecutiveFailures = 0;
                this.consecutiveSuccesses++;
                this.lastSuccessUtcMs = now;
                this.lastError = null;
                this.lastBarUtcIso = probe.lastBarUtcIso();
                this.lastClose = Double.isFinite(probe.lastClose()) ? probe.lastClose() : null;
                this.status = enabled ? "HEALTHY" : "DISABLED";
            } else {
                this.failedChecks++;
                this.consecutiveFailures++;
                this.consecutiveSuccesses = 0;
                if (isStaleNow) {
                    this.lastBarUtcIso = probe.lastBarUtcIso();
                    this.lastClose = Double.isFinite(probe.lastClose()) ? probe.lastClose() : null;
                    this.lastError = "行情陈旧滞后 " + this.barAgeSec + "s (> " + maxStaleSec + "s)";
                    this.lastMessage = this.lastError;
                } else {
                    this.lastError = probe.message();
                }
                if (!enabled) {
                    this.status = "DISABLED";
                } else if (this.consecutiveFailures >= failureThreshold) {
                    this.status = isStaleNow ? "STALE" : "UNHEALTHY";
                } else {
                    this.status = isStaleNow ? "STALE" : "DEGRADED";
                }
            }
        }

        public synchronized void recordSyncOutcome(boolean ok, long elapsedMs, String message, int failureThreshold, boolean enabled) {
            recordSyncOutcome(ok, elapsedMs, message, failureThreshold, enabled, 0L);
        }

        public synchronized void recordSyncOutcome(
                boolean ok, long elapsedMs, String message, int failureThreshold, boolean enabled, long latestBarUtcMs
        ) {
            long now = System.currentTimeMillis();
            this.lastCheckedUtcMs = now;
            this.totalChecks++;
            this.latencyMs = elapsedMs;
            this.lastMessage = message;
            if (latestBarUtcMs > 0L) {
                this.lastBarUtcMs = latestBarUtcMs;
                this.lastBarUtcIso = Instant.ofEpochMilli(latestBarUtcMs).toString();
                this.barAgeSec = Math.max(0L, (now - latestBarUtcMs) / 1000L);
            }
            if (ok) {
                this.successChecks++;
                this.consecutiveFailures = 0;
                this.consecutiveSuccesses++;
                this.lastSuccessUtcMs = now;
                this.lastError = null;
                this.stale = false;
                this.status = enabled ? "HEALTHY" : "DISABLED";
            } else {
                this.failedChecks++;
                this.consecutiveFailures++;
                this.consecutiveSuccesses = 0;
                this.lastError = message;
                if (!enabled) {
                    this.status = "DISABLED";
                } else {
                    this.status = this.consecutiveFailures >= failureThreshold ? "UNHEALTHY" : "DEGRADED";
                }
            }
        }

        public synchronized Map<String, Object> toMap(boolean enabled) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", enabled ? status : "DISABLED");
            m.put("lastCheckedUtcMs", lastCheckedUtcMs);
            m.put("lastCheckedUtcIso", lastCheckedUtcMs > 0 ? Instant.ofEpochMilli(lastCheckedUtcMs).toString() : null);
            m.put("lastSuccessUtcMs", lastSuccessUtcMs);
            m.put("lastSuccessUtcIso", lastSuccessUtcMs > 0 ? Instant.ofEpochMilli(lastSuccessUtcMs).toString() : null);
            m.put("latencyMs", latencyMs >= 0 ? latencyMs : null);
            m.put("consecutiveFailures", consecutiveFailures);
            m.put("consecutiveSuccesses", consecutiveSuccesses);
            m.put("totalChecks", totalChecks);
            m.put("successChecks", successChecks);
            m.put("failedChecks", failedChecks);
            m.put("lastError", lastError);
            m.put("lastMessage", lastMessage);
            m.put("lastBarUtcIso", lastBarUtcIso);
            m.put("lastBarUtcMs", lastBarUtcMs > 0 ? lastBarUtcMs : null);
            m.put("barAgeSec", barAgeSec >= 0 ? barAgeSec : null);
            m.put("stale", stale);
            m.put("lastClose", lastClose);
            m.put("barsReturned", barsReturned);
            return m;
        }
    }

    @FunctionalInterface
    public interface SwitchListener {
        void onSwitch(String fromId, String toId, String mode, String reason);
    }

    private final Path configPath;
    private final Path tickDir;
    private final KlineDataSourceAdapters adapters;
    private final Object configLock = new Object();
    private final Map<String, SourceHealthState> healthStates = new ConcurrentHashMap<>();
    private final Deque<Map<String, Object>> switchHistory = new ArrayDeque<>(MAX_SWITCH_HISTORY);

    private volatile KlineDataSourceConfig currentConfig;
    private volatile long lastFullHealthCheckUtcMs = 0L;
    private volatile SwitchListener switchListener;
    private volatile Consumer<Map<String, Object>> freshnessListener;
    private volatile Boolean forceMarketOpenForTest = null;

    public KlineDataSourceManager(Path configPath, Path tickDir) {
        this(configPath, tickDir, new KlineDataSourceAdapters());
    }

    public KlineDataSourceManager(Path configPath, Path tickDir, OutboundHttpClientFactory httpFactory) {
        this(configPath, tickDir, new KlineDataSourceAdapters(httpFactory));
    }

    public KlineDataSourceManager(
            Path configPath,
            Path tickDir,
            OutboundHttpClientFactory httpFactory,
            Mt5LocalQuoteStore mt5LocalQuoteStore
    ) {
        this(configPath, tickDir, new KlineDataSourceAdapters(httpFactory, mt5LocalQuoteStore));
    }

    public KlineDataSourceManager(Path configPath, Path tickDir, KlineDataSourceAdapters adapters) {
        this.configPath = configPath;
        this.tickDir = tickDir;
        this.adapters = adapters;
        this.currentConfig = loadConfigSafe(configPath);
        for (KlineDataSourceConfig.SourceEntry s : currentConfig.getSources()) {
            healthStates.put(s.getId(), new SourceHealthState());
        }
    }

    public void setSwitchListener(SwitchListener listener) {
        this.switchListener = listener;
    }

    public void setFreshnessListener(Consumer<Map<String, Object>> listener) {
        this.freshnessListener = listener;
    }

    public void setForceMarketOpenForTest(Boolean forceOpen) {
        this.forceMarketOpenForTest = forceOpen;
    }

    private static KlineDataSourceConfig loadConfigSafe(Path path) {
        try {
            return KlineDataSourceConfig.loadYamlOrDefault(path);
        } catch (Exception ex) {
            log.warn("Failed to load K-line datasource config from {}, using defaults: {}", path, ex.getMessage());
            return KlineDataSourceConfig.builtInDefaults(false);
        }
    }

    public KlineDataSourceConfig getConfigSnapshot() {
        synchronized (configLock) {
            return currentConfig.copy();
        }
    }

    public String getActiveSourceId() {
        return currentConfig.getActiveSourceId();
    }

    public boolean isAutoSwitchEnabled() {
        return currentConfig.isAutoSwitchEnabled();
    }

    // =========================================================================
    // CRUD & Settings Management
    // =========================================================================

    public Map<String, Object> setAutoSwitchEnabled(boolean enabled) throws IOException {
        synchronized (configLock) {
            KlineDataSourceConfig next = currentConfig.copy();
            next.setAutoSwitchEnabled(enabled);
            persistLocked(next);
            log.info("K-line data source auto-switch toggled to {}", enabled);
        }
        return getFullState();
    }

    public Map<String, Object> updateSettings(
            Boolean autoSwitchEnabled,
            Boolean autoHealthCheckEnabled,
            Integer healthCheckIntervalSec,
            Integer failureThreshold,
            String healthCheckSymbol
    ) throws IOException {
        return updateSettings(autoSwitchEnabled, null, autoHealthCheckEnabled, healthCheckIntervalSec,
                failureThreshold, null, null, null, healthCheckSymbol);
    }

    public Map<String, Object> updateSettings(
            Boolean autoSwitchEnabled,
            Boolean autoFailbackEnabled,
            Boolean autoHealthCheckEnabled,
            Integer healthCheckIntervalSec,
            Integer failureThreshold,
            Integer recoveryThreshold,
            Integer maxStaleSec,
            Boolean perSymbolFallbackEnabled,
            String healthCheckSymbol
    ) throws IOException {
        synchronized (configLock) {
            KlineDataSourceConfig next = currentConfig.copy();
            if (autoSwitchEnabled != null) next.setAutoSwitchEnabled(autoSwitchEnabled);
            if (autoFailbackEnabled != null) next.setAutoFailbackEnabled(autoFailbackEnabled);
            if (autoHealthCheckEnabled != null) next.setAutoHealthCheckEnabled(autoHealthCheckEnabled);
            if (healthCheckIntervalSec != null) next.setHealthCheckIntervalSec(healthCheckIntervalSec);
            if (failureThreshold != null) next.setFailureThreshold(failureThreshold);
            if (recoveryThreshold != null) next.setRecoveryThreshold(recoveryThreshold);
            if (maxStaleSec != null) next.setMaxStaleSec(maxStaleSec);
            if (perSymbolFallbackEnabled != null) next.setPerSymbolFallbackEnabled(perSymbolFallbackEnabled);
            if (healthCheckSymbol != null && !healthCheckSymbol.isBlank()) next.setHealthCheckSymbol(healthCheckSymbol);
            persistLocked(next);
            log.info("K-line datasource settings updated (autoSwitch={}, autoFailback={}, autoCheck={}, intervalSec={}, failThreshold={}, recoveryThreshold={}, maxStaleSec={}, perSymFallback={}, sym={})",
                    next.isAutoSwitchEnabled(), next.isAutoFailbackEnabled(), next.isAutoHealthCheckEnabled(),
                    next.getHealthCheckIntervalSec(), next.getFailureThreshold(), next.getRecoveryThreshold(),
                    next.getMaxStaleSec(), next.isPerSymbolFallbackEnabled(), next.getHealthCheckSymbol());
        }
        return getFullState();
    }

    public Map<String, Object> upsertSource(KlineDataSourceConfig.SourceEntry incoming, boolean clearApiKey) throws IOException {
        if (incoming == null) {
            throw new IllegalArgumentException("数据源配置不能为空");
        }
        synchronized (configLock) {
            KlineDataSourceConfig next = currentConfig.copy();
            String id = incoming.getId() == null ? "" : incoming.getId().trim().toLowerCase(Locale.ROOT);
            KlineDataSourceConfig.SourceEntry existing = next.findSource(id);

            KlineDataSourceConfig.SourceEntry merged = incoming.copy();
            if (existing != null) {
                // Preserve stored apiKey when UI sends masked placeholder or empty string unless explicitly cleared
                String incKey = merged.getApiKey();
                if (!clearApiKey && (incKey == null || incKey.isBlank() || incKey.startsWith("***"))) {
                    merged.setApiKey(existing.getApiKey());
                } else if (clearApiKey) {
                    merged.setApiKey("");
                }
                next.getSources().removeIf(s -> s.getId().equalsIgnoreCase(id));
            }
            merged.validateAndNormalize();
            next.getSources().add(merged);

            // If currently active source was disabled and autoSwitch is on, switch to another enabled source
            String prevActive = next.getActiveSourceId();
            if (prevActive.equalsIgnoreCase(merged.getId()) && !merged.isEnabled()) {
                KlineDataSourceConfig.SourceEntry replacement = next.getSources().stream()
                        .filter(KlineDataSourceConfig.SourceEntry::isEnabled)
                        .min(Comparator.comparingInt(KlineDataSourceConfig.SourceEntry::getPriority))
                        .orElse(null);
                if (replacement != null) {
                    next.setActiveSourceId(replacement.getId());
                    recordSwitch(prevActive, replacement.getId(), "MANUAL", "原活跃数据源被禁用，自动切至 " + replacement.getName());
                }
            }

            persistLocked(next);
            healthStates.computeIfAbsent(merged.getId(), k -> new SourceHealthState());
            log.info("Upserted K-line data source: id={}, type={}, enabled={}, priority={}",
                    merged.getId(), merged.getType(), merged.isEnabled(), merged.getPriority());
        }
        return getFullState();
    }

    public Map<String, Object> deleteSource(String id) throws IOException {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("数据源 ID 不能为空");
        }
        String key = id.trim().toLowerCase(Locale.ROOT);
        synchronized (configLock) {
            KlineDataSourceConfig next = currentConfig.copy();
            KlineDataSourceConfig.SourceEntry target = next.findSource(key);
            if (target == null) {
                throw new IllegalArgumentException("数据源不存在: " + key);
            }
            if (next.getSources().size() <= 1) {
                throw new IllegalArgumentException("至少需要保留一个 K 线数据源，不能删除最后一个");
            }
            if (key.equalsIgnoreCase(next.getActiveSourceId())) {
                throw new IllegalArgumentException("不能直接删除当前活跃数据源，请先切换到其他数据源后再删除");
            }
            next.getSources().removeIf(s -> s.getId().equalsIgnoreCase(key));
            persistLocked(next);
            healthStates.remove(key);
            log.info("Deleted K-line data source: {}", key);
        }
        return getFullState();
    }

    // =========================================================================
    // Real-Time Switching
    // =========================================================================

    public Map<String, Object> switchActiveSource(String targetSourceId, String mode, String reason) throws IOException {
        if (targetSourceId == null || targetSourceId.isBlank()) {
            throw new IllegalArgumentException("目标数据源 ID 不能为空");
        }
        String targetKey = targetSourceId.trim().toLowerCase(Locale.ROOT);
        String fromId;
        String targetName;
        synchronized (configLock) {
            KlineDataSourceConfig next = currentConfig.copy();
            KlineDataSourceConfig.SourceEntry target = next.findSource(targetKey);
            if (target == null) {
                throw new IllegalArgumentException("目标数据源不存在: " + targetKey);
            }
            if (!target.isEnabled()) {
                throw new IllegalArgumentException("目标数据源处于禁用状态，请先启用后再切换: " + target.getName());
            }
            fromId = next.getActiveSourceId();
            targetName = target.getName();
            if (!fromId.equalsIgnoreCase(targetKey)) {
                next.setActiveSourceId(targetKey);
                persistLocked(next);
                recordSwitch(fromId, targetKey, mode, reason);
                log.info("Switched active K-line data source: {} -> {} (mode={}, reason={})",
                        fromId, targetKey, mode, reason);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("switched", !fromId.equalsIgnoreCase(targetKey));
        out.put("fromSourceId", fromId);
        out.put("activeSourceId", targetKey);
        out.put("activeSourceName", targetName);
        out.put("mode", mode);
        out.put("reason", reason);
        return out;
    }

    // =========================================================================
    // Health Probing & Auto-Switch Evaluation
    // =========================================================================

    public Map<String, Object> testSource(String sourceId) {
        KlineDataSourceConfig snap = getConfigSnapshot();
        KlineDataSourceConfig.SourceEntry entry = snap.findSource(sourceId);
        if (entry == null) {
            throw new IllegalArgumentException("数据源不存在: " + sourceId);
        }
        KlineDataSourceAdapter adapter = adapters.require(entry.getType());
        String actualProbeSymbol = adapter.healthProbeSymbol(entry, snap.getHealthCheckSymbol());
        KlineDataSourceAdapter.HealthProbeResult probe = adapter.probe(entry, actualProbeSymbol, tickDir);
        SourceHealthState state = healthStates.computeIfAbsent(entry.getId(), k -> new SourceHealthState());
        boolean marketOpen = isMarketOpenNow();
        state.recordProbe(probe, snap.getFailureThreshold(), entry.isEnabled(),
                "LOCAL_CSV".equals(entry.getType()), snap.getMaxStaleSec(), marketOpen);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceId", entry.getId());
        out.put("name", entry.getName());
        out.put("type", entry.getType());
        out.put("ok", probe.ok() && !state.stale);
        out.put("stale", state.stale);
        out.put("barAgeSec", state.barAgeSec >= 0 ? state.barAgeSec : null);
        out.put("latencyMs", probe.latencyMs());
        out.put("barsReturned", probe.barsReturned());
        out.put("lastBarUtcIso", probe.lastBarUtcIso());
        out.put("lastClose", Double.isFinite(probe.lastClose()) ? probe.lastClose() : null);
        out.put("message", state.stale ? state.lastError : probe.message());
        out.put("probeSymbol", actualProbeSymbol);
        out.put("supportsConfiguredProbeSymbol", adapter.supportsSymbol(entry, snap.getHealthCheckSymbol()));
        out.put("health", state.toMap(entry.isEnabled()));
        return out;
    }

    public Map<String, Object> checkAllSourcesHealth(boolean allowAutoSwitch) {
        long t0 = System.currentTimeMillis();
        KlineDataSourceConfig snap = getConfigSnapshot();
        String probeSym = snap.getHealthCheckSymbol();
        int threshold = snap.getFailureThreshold();
        int maxStaleSec = snap.getMaxStaleSec();
        boolean marketOpen = isMarketOpenNow();

        Map<String, KlineDataSourceAdapter.HealthProbeResult> results = new LinkedHashMap<>();
        List<KlineDataSourceConfig.SourceEntry> enabledSources = snap.getSources().stream()
                .filter(KlineDataSourceConfig.SourceEntry::isEnabled)
                .toList();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Map.Entry<String, KlineDataSourceAdapter.HealthProbeResult>>> futures = new ArrayList<>();
            for (KlineDataSourceConfig.SourceEntry entry : enabledSources) {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    KlineDataSourceAdapter adapter = adapters.require(entry.getType());
                    KlineDataSourceAdapter.HealthProbeResult probe = adapter.probe(entry, adapter.healthProbeSymbol(entry, probeSym), tickDir);
                    SourceHealthState state = healthStates.computeIfAbsent(entry.getId(), k -> new SourceHealthState());
                    state.recordProbe(probe, threshold, true,
                            "LOCAL_CSV".equals(entry.getType()), maxStaleSec, marketOpen);
                    return Map.entry(entry.getId(), probe);
                }, pool));
            }
            for (CompletableFuture<Map.Entry<String, KlineDataSourceAdapter.HealthProbeResult>> f : futures) {
                Map.Entry<String, KlineDataSourceAdapter.HealthProbeResult> e = f.join();
                results.put(e.getKey(), e.getValue());
            }
        }

        // Mark disabled sources cleanly
        for (KlineDataSourceConfig.SourceEntry entry : snap.getSources()) {
            if (!entry.isEnabled()) {
                SourceHealthState st = healthStates.computeIfAbsent(entry.getId(), k -> new SourceHealthState());
                st.status = "DISABLED";
            }
        }

        this.lastFullHealthCheckUtcMs = System.currentTimeMillis();

        // Evaluate automatic failover OR auto-failback when a higher-priority live source recovers
        Map<String, Object> switchOutcome = null;
        if (allowAutoSwitch && (snap.isAutoSwitchEnabled() || snap.isAutoFailbackEnabled())) {
            switchOutcome = evaluateAutoSwitchAfterHealthCheck(snap, results);
        }

        long healthyCount = results.entrySet().stream().filter(e -> {
            SourceHealthState st = healthStates.get(e.getKey());
            return e.getValue().ok() && (st == null || !st.stale);
        }).count();
        long unhealthyCount = results.size() - healthyCount;

        Map<String, Object> probeSummary = new LinkedHashMap<>();
        for (Map.Entry<String, KlineDataSourceAdapter.HealthProbeResult> e : results.entrySet()) {
            KlineDataSourceAdapter.HealthProbeResult p = e.getValue();
            SourceHealthState st = healthStates.get(e.getKey());
            boolean effectiveOk = p.ok() && (st == null || !st.stale);
            Map<String, Object> item = new LinkedHashMap<>();
            var entry = snap.findSource(e.getKey());
            var adapter = adapters.require(entry.getType());
            item.put("probeSymbol", adapter.healthProbeSymbol(entry, probeSym));
            item.put("supportsConfiguredProbeSymbol", adapter.supportsSymbol(entry, probeSym));
            item.put("ok", effectiveOk);
            item.put("stale", st != null && st.stale);
            item.put("barAgeSec", st != null && st.barAgeSec >= 0 ? st.barAgeSec : null);
            item.put("latencyMs", p.latencyMs());
            item.put("barsReturned", p.barsReturned());
            item.put("lastBarUtcIso", p.lastBarUtcIso());
            item.put("lastClose", Double.isFinite(p.lastClose()) ? p.lastClose() : null);
            item.put("message", (st != null && st.stale) ? st.lastError : p.message());
            probeSummary.put(e.getKey(), item);
        }

        notifyFreshnessListeners();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checkedAtUtcMs", this.lastFullHealthCheckUtcMs);
        out.put("checkedAtUtcIso", Instant.ofEpochMilli(this.lastFullHealthCheckUtcMs).toString());
        out.put("elapsedMs", System.currentTimeMillis() - t0);
        out.put("probeSymbol", probeSym);
        out.put("checkedCount", results.size());
        out.put("healthyCount", healthyCount);
        out.put("unhealthyCount", unhealthyCount);
        out.put("activeSourceId", currentConfig.getActiveSourceId());
        out.put("autoSwitchEnabled", currentConfig.isAutoSwitchEnabled());
        out.put("autoFailbackEnabled", currentConfig.isAutoFailbackEnabled());
        out.put("autoSwitched", switchOutcome != null && Boolean.TRUE.equals(switchOutcome.get("switched")));
        if (switchOutcome != null) {
            out.put("switchOutcome", switchOutcome);
        }
        out.put("freshness", getMarketDataFreshness());
        out.put("probes", probeSummary);
        return out;
    }

    private Map<String, Object> evaluateAutoSwitchAfterHealthCheck(
            KlineDataSourceConfig snap,
            Map<String, KlineDataSourceAdapter.HealthProbeResult> probeResults
    ) {
        String activeId = currentConfig.getActiveSourceId();
        KlineDataSourceConfig.SourceEntry activeEntry = snap.findSource(activeId);
        SourceHealthState activeState = healthStates.get(activeId);
        boolean activeBroken = activeEntry == null
                || !activeEntry.isEnabled()
                || (activeState != null && activeState.consecutiveFailures >= snap.getFailureThreshold());

        // 1. Failover when active source is broken
        if (activeBroken && snap.isAutoSwitchEnabled()) {
            // Prefer live sources over LOCAL_CSV; only fall back to LOCAL_CSV if no live source is healthy
            KlineDataSourceConfig.SourceEntry candidate = snap.getSources().stream()
                    .filter(KlineDataSourceConfig.SourceEntry::isEnabled)
                    .filter(s -> !s.getId().equalsIgnoreCase(activeId))
                    .filter(s -> adapters.require(s.getType()).supportsSymbol(s, snap.getHealthCheckSymbol()))
                    .filter(s -> isProbeHealthyAndFresh(s.getId(), probeResults))
                    .min(Comparator.comparingInt((KlineDataSourceConfig.SourceEntry s) -> "LOCAL_CSV".equals(s.getType()) ? 1 : 0)
                            .thenComparingInt(KlineDataSourceConfig.SourceEntry::getPriority)
                            .thenComparing(KlineDataSourceConfig.SourceEntry::getId))
                    .orElse(null);

            if (candidate == null) {
                log.warn("Active K-line data source '{}' is unhealthy (failures={}), but no healthy backup source is available",
                        activeId, activeState != null ? activeState.consecutiveFailures : 0);
                return null;
            }

            String errReason = activeState != null && activeState.lastError != null ? activeState.lastError : "健康检查未通过";
            String reason = "主数据源 " + activeId + " 连续失败 "
                    + (activeState != null ? activeState.consecutiveFailures : snap.getFailureThreshold())
                    + " 次 (" + errReason + ")，自动切换至高优先级健康源 " + candidate.getName();
            try {
                return switchActiveSource(candidate.getId(), "AUTO_HEALTH_CHECK", reason);
            } catch (Exception ex) {
                log.error("Auto-switch from {} to {} failed: {}", activeId, candidate.getId(), ex.getMessage());
                return null;
            }
        }

        // 2. Auto-Failback: recover from LOCAL_CSV or lower-priority backup back to a higher-priority live source
        if (!activeBroken && activeEntry != null && snap.isAutoFailbackEnabled()) {
            boolean currentlyOfflineFallback = "LOCAL_CSV".equals(activeEntry.getType());
            int recThreshold = Math.max(1, snap.getRecoveryThreshold());
            KlineDataSourceConfig.SourceEntry better = snap.getSources().stream()
                    .filter(KlineDataSourceConfig.SourceEntry::isEnabled)
                    .filter(s -> !"LOCAL_CSV".equals(s.getType()))
                    .filter(s -> !s.getId().equalsIgnoreCase(activeId))
                    .filter(s -> currentlyOfflineFallback || s.getPriority() < activeEntry.getPriority())
                    .filter(s -> adapters.require(s.getType()).supportsSymbol(s, snap.getHealthCheckSymbol()))
                    .filter(s -> isProbeHealthyAndFresh(s.getId(), probeResults))
                    .filter(s -> {
                        SourceHealthState hs = healthStates.get(s.getId());
                        return hs != null && hs.consecutiveSuccesses >= recThreshold;
                    })
                    .min(Comparator.comparingInt(KlineDataSourceConfig.SourceEntry::getPriority)
                            .thenComparing(KlineDataSourceConfig.SourceEntry::getId))
                    .orElse(null);

            if (better != null) {
                SourceHealthState bhs = healthStates.get(better.getId());
                String reason = "高优先级实时源 " + better.getName() + " 已连续健康恢复 "
                        + (bhs != null ? bhs.consecutiveSuccesses : recThreshold)
                        + " 次，自动从 " + activeEntry.getName() + " 回切至主链路";
                try {
                    return switchActiveSource(better.getId(), "AUTO_FAILBACK", reason);
                } catch (Exception ex) {
                    log.error("Auto-failback from {} to {} failed: {}", activeId, better.getId(), ex.getMessage());
                }
            }
        }

        return null;
    }

    private boolean isProbeHealthyAndFresh(
            String sourceId,
            Map<String, KlineDataSourceAdapter.HealthProbeResult> probeResults
    ) {
        KlineDataSourceAdapter.HealthProbeResult pr = probeResults.get(sourceId);
        if (pr == null || !pr.ok()) return false;
        SourceHealthState st = healthStates.get(sourceId);
        return st == null || !st.stale;
    }

    // =========================================================================
    // Multi-Symbol Live Sync with Runtime Auto-Failover
    // =========================================================================

    @SuppressWarnings("unchecked")
    public Map<String, Object> syncSymbols(
            List<String> symbols,
            Path targetTickDir,
            Path targetWarmupDir,
            int totalMinutes,
            int warmupCacheSec,
            String overrideSourceId
    ) {
        KlineDataSourceConfig snap = getConfigSnapshot();
        String primaryId = (overrideSourceId != null && !overrideSourceId.isBlank())
                ? overrideSourceId.trim().toLowerCase(Locale.ROOT)
                : snap.getActiveSourceId();
        KlineDataSourceConfig.SourceEntry primary = snap.findSource(primaryId);
        if (primary == null) {
            throw new IllegalArgumentException("数据源不存在: " + primaryId);
        }

        Map<String, Object> primaryReport = syncWithSingleSource(
                primary, symbols, targetTickDir, targetWarmupDir, totalMinutes, warmupCacheSec, snap.getFailureThreshold(), snap.getMaxStaleSec());
        int okCount = ((Number) primaryReport.getOrDefault("okCount", 0)).intValue();
        int totalCount = ((Number) primaryReport.getOrDefault("totalCount", 0)).intValue();

        Set<String> attempted = new java.util.HashSet<>();
        attempted.add(primaryId);
        boolean switched = false;

        // 1. Full runtime auto-failover if active source failed completely and autoSwitchEnabled is ON
        if (okCount == 0 && (overrideSourceId == null || overrideSourceId.isBlank()) && snap.isAutoSwitchEnabled()) {
            List<KlineDataSourceConfig.SourceEntry> backups = snap.getSources().stream()
                    .filter(KlineDataSourceConfig.SourceEntry::isEnabled)
                    .filter(s -> !attempted.contains(s.getId()))
                    .sorted(Comparator.comparingInt((KlineDataSourceConfig.SourceEntry s) -> "LOCAL_CSV".equals(s.getType()) ? 1 : 0)
                            .thenComparingInt(KlineDataSourceConfig.SourceEntry::getPriority)
                            .thenComparing(KlineDataSourceConfig.SourceEntry::getId))
                    .toList();

            for (KlineDataSourceConfig.SourceEntry backup : backups) {
                attempted.add(backup.getId());
                log.warn("Primary K-line source '{}' returned 0 successful symbols; attempting auto-failover to '{}'",
                        primary.getId(), backup.getId());
                // Force warmup refresh on failover so H1/H4/D1 match the backup source's price basis
                Map<String, Object> backupReport = syncWithSingleSource(
                        backup, symbols, targetTickDir, targetWarmupDir, totalMinutes, 0, snap.getFailureThreshold(), snap.getMaxStaleSec());
                int backupOk = ((Number) backupReport.getOrDefault("okCount", 0)).intValue();
                if (backupOk > 0) {
                    String reason = "实时同步期间主源 " + primary.getName() + " 全部拉取失败，运行时自动故障切换至 " + backup.getName();
                    try {
                        switchActiveSource(backup.getId(), "AUTO_SYNC_FAILOVER", reason);
                    } catch (IOException ioEx) {
                        log.warn("Failed to persist auto-failover active source {}: {}", backup.getId(), ioEx.getMessage());
                    }
                    backupReport.put("failoverOccurred", true);
                    backupReport.put("switchedFrom", primary.getId());
                    backupReport.put("switchedTo", backup.getId());
                    backupReport.put("failoverReason", reason);
                    primary = backup;
                    primaryReport = backupReport;
                    okCount = backupOk;
                    totalCount = ((Number) backupReport.getOrDefault("totalCount", totalCount)).intValue();
                    switched = true;
                    break;
                }
            }
        }

        // 2. Per-symbol partial fallback when primary succeeded on some symbols but failed on others
        if (okCount > 0 && okCount < totalCount && !"LOCAL_CSV".equals(primary.getType())
                && (overrideSourceId == null || overrideSourceId.isBlank())
                && snap.isPerSymbolFallbackEnabled()
                && primaryReport.get("symbols") instanceof Map<?, ?> rawSymMap) {
            Map<String, Object> mergedDetails = new LinkedHashMap<>((Map<String, Object>) rawSymMap);
            List<String> missing = new ArrayList<>();
            for (Map.Entry<String, Object> e : mergedDetails.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> info && !Boolean.TRUE.equals(info.get("ok"))) {
                    missing.add(e.getKey());
                }
            }
            if (!missing.isEmpty()) {
                List<KlineDataSourceConfig.SourceEntry> liveBackups = snap.getSources().stream()
                        .filter(KlineDataSourceConfig.SourceEntry::isEnabled)
                        .filter(s -> !"LOCAL_CSV".equals(s.getType()))
                        .filter(s -> !attempted.contains(s.getId()))
                        .sorted(Comparator.comparingInt(KlineDataSourceConfig.SourceEntry::getPriority)
                                .thenComparing(KlineDataSourceConfig.SourceEntry::getId))
                        .toList();
                Map<String, String> filledBy = new LinkedHashMap<>();
                for (KlineDataSourceConfig.SourceEntry backup : liveBackups) {
                    if (missing.isEmpty()) break;
                    Map<String, Object> partial = syncWithSingleSource(
                            backup, missing, targetTickDir, targetWarmupDir, totalMinutes, 0, snap.getFailureThreshold(), snap.getMaxStaleSec());
                    if (partial.get("symbols") instanceof Map<?, ?> pMap) {
                        List<String> stillMissing = new ArrayList<>();
                        for (String sym : missing) {
                            Object infoObj = pMap.get(sym);
                            if (infoObj instanceof Map<?, ?> info && Boolean.TRUE.equals(info.get("ok"))) {
                                Map<String, Object> enriched = new LinkedHashMap<>((Map<String, Object>) info);
                                enriched.put("fallbackSourceId", backup.getId());
                                enriched.put("fallbackSourceName", backup.getName());
                                mergedDetails.put(sym, enriched);
                                filledBy.put(sym, backup.getId());
                                okCount++;
                            } else {
                                stillMissing.add(sym);
                            }
                        }
                        missing = stillMissing;
                    }
                }
                if (!filledBy.isEmpty()) {
                    primaryReport.put("symbols", mergedDetails);
                    primaryReport.put("okCount", okCount);
                    primaryReport.put("partialFallbackUsed", true);
                    primaryReport.put("partialFallbackSymbols", filledBy);
                    log.info("Per-symbol fallback filled {} symbol(s) missing from '{}': {}",
                            filledBy.size(), primary.getId(), filledBy);
                }
            }
        }

        primaryReport.put("failoverOccurred", switched);
        notifyFreshnessListeners();
        return primaryReport;
    }

    private Map<String, Object> syncWithSingleSource(
            KlineDataSourceConfig.SourceEntry source,
            List<String> symbols,
            Path targetTickDir,
            Path targetWarmupDir,
            int totalMinutes,
            int warmupCacheSec,
            int failureThreshold,
            int maxStaleSec
    ) {
        long t0 = System.currentTimeMillis();
        boolean marketOpen = isMarketOpenNow();
        List<String> normalized = symbols.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .distinct()
                .toList();

        KlineDataSourceAdapter adapter = adapters.require(source.getType());
        Map<String, Map<String, Object>> details = new LinkedHashMap<>();
        int okCount = 0;

        if ("LOCAL_CSV".equals(source.getType())) {
            for (String sym : normalized) {
                Map<String, Object> info = new LinkedHashMap<>();
                Path csv = tickDir != null ? tickDir.resolve(sym + ".csv") : null;
                if (csv != null && Files.exists(csv)) {
                    try {
                        long size = Files.size(csv);
                        info.put("ok", size > 0);
                        info.put("localReuse", true);
                        info.put("fileSizeBytes", size);
                        info.put("lastUtcIso", Files.getLastModifiedTime(csv).toInstant().toString());
                        if (size > 0) okCount++;
                    } catch (IOException ex) {
                        info.put("ok", false);
                        info.put("error", ex.getMessage());
                    }
                } else {
                    info.put("ok", false);
                    info.put("error", "本地 CSV 不存在: " + sym + ".csv");
                }
                if (Boolean.TRUE.equals(info.get("ok"))) {
                    info.put("tickProvenance", TickProvenance.UNKNOWN.name());
                }
                details.put(sym, info);
            }
        } else {
            try (ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, Math.max(1, normalized.size())))) {
                List<CompletableFuture<Map.Entry<String, Map<String, Object>>>> futures = new ArrayList<>();
                for (String sym : normalized) {
                    futures.add(CompletableFuture.supplyAsync(() -> {
                        Map<String, Object> info = new LinkedHashMap<>();
                        try {
                            SymbolFormatMeta fmt = resolveFormatMeta(sym);
                            List<KlineBar> m1All = adapter.fetchOhlc(source, sym, "1m", Math.max(totalMinutes + 60, 780));
                            if (m1All == null || m1All.isEmpty()) {
                                info.put("ok", false);
                                info.put("error", "未返回 1m K 线数据");
                                return Map.entry(sym, info);
                            }
                            long latestSec = m1All.get(m1All.size() - 1).openSec();
                            Instant lastBar = Instant.ofEpochSecond(latestSec);
                            Instant receivedAt = Instant.now();
                            info.put("lastUtcIso", lastBar.toString());
                            if (latestSec <= 0 || lastBar.isAfter(receivedAt)) {
                                info.put("ok", false);
                                info.put("status", "INVALID_TIMESTAMP");
                                return Map.entry(sym, info);
                            }
                            if (marketOpen && maxStaleSec > 0 && lastBar.isBefore(receivedAt.minusSeconds(maxStaleSec))) {
                                info.put("ok", false);
                                info.put("status", "STALE");
                                info.put("error", "最新 M1 超出行情时效阈值");
                                return Map.entry(sym, info);
                            }
                            long cutoff = latestSec - totalMinutes * 60L;
                            List<KlineBar> window = m1All.stream().filter(b -> b.openSec() >= cutoff).toList();
                            if (window.isEmpty()) {
                                window = m1All;
                            }
                            long firstTickUtc = window.get(0).openSec() + 2L;

                            SpreadSelection spread = liveSpread(source, sym, fmt.spreadPrice(), maxStaleSec);
                            int ticks = writeMt5Ticks(targetTickDir.resolve(sym + ".csv"), window, spread.price(), fmt.decimals());
                            if (targetWarmupDir != null) {
                                String key = warmupSourceKey(source, sym);
                                Path scoped = targetWarmupDir.resolve(key);
                                List<String> frames = syncWarmup(adapter, source, sym, scoped, warmupCacheSec,
                                        firstTickUtc, fmt.decimals(), info);
                                info.put("warmupSourceKey", key);
                                info.put("warmupFrames", frames);
                                info.put("firstTickUtcMs", firstTickUtc * 1000L);
                            }

                            info.put("ok", true);
                            info.put("tickProvenance", TickProvenance.SYNTHETIC_FROM_M1.name());
                            info.put("m1Bars", window.size());
                            info.put("ticks", ticks);
                            info.put("lastClose", window.get(window.size() - 1).close());
                            info.put("spreadSource", spread.source());
                            info.put("spreadPrice", spread.price());
                        } catch (Exception ex) {
                            info.put("ok", false);
                            info.put("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
                        }
                        return Map.entry(sym, info);
                    }, pool));
                }
                for (CompletableFuture<Map.Entry<String, Map<String, Object>>> f : futures) {
                    Map.Entry<String, Map<String, Object>> entry = f.join();
                    if (Boolean.TRUE.equals(entry.getValue().get("ok"))) {
                        okCount++;
                    }
                    details.put(entry.getKey(), entry.getValue());
                }
            }
        }

        details.values().forEach(row -> {
            row.put("sourceId", source.getId());
            row.put("sourceName", source.getName());
            row.putIfAbsent("status", !Boolean.TRUE.equals(row.get("ok")) ? "UNAVAILABLE"
                    : Boolean.TRUE.equals(row.get("localReuse")) ? "OFFLINE"
                    : marketOpen ? "LIVE" : "MARKET_CLOSED");
        });
        long oldestBarUtcMs = details.values().stream()
                .filter(row -> Boolean.TRUE.equals(row.get("ok")) && !Boolean.TRUE.equals(row.get("localReuse")))
                .map(row -> row.get("lastUtcIso"))
                .filter(java.util.Objects::nonNull)
                .mapToLong(value -> parseIsoUtcMs(value.toString()))
                .filter(value -> value > 0).min().orElse(0L);
        long elapsed = System.currentTimeMillis() - t0;
        SourceHealthState hs = healthStates.computeIfAbsent(source.getId(), k -> new SourceHealthState());
        boolean syncOk = okCount > 0;
        String syncMsg = syncOk
                ? "同步成功 (" + okCount + "/" + normalized.size() + " 品种)"
                : "同步失败 (0/" + normalized.size() + " 品种成功)";
        hs.recordSyncOutcome(syncOk, elapsed, syncMsg, failureThreshold, source.isEnabled(), oldestBarUtcMs);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("sourceId", source.getId());
        summary.put("sourceName", source.getName());
        summary.put("sourceType", source.getType());
        summary.put("tickProvenance", ("LOCAL_CSV".equals(source.getType())
                ? TickProvenance.UNKNOWN : TickProvenance.SYNTHETIC_FROM_M1).name());
        summary.put("provider", source.getName());
        summary.put("maxStaleSec", maxStaleSec);
        summary.put("syncedAtUtcMs", System.currentTimeMillis());
        summary.put("elapsedMs", elapsed);
        summary.put("okCount", okCount);
        summary.put("totalCount", normalized.size());
        summary.put("symbols", details);
        return summary;
    }

    // =========================================================================
    // Status & View Models
    // =========================================================================

    public Map<String, Object> getFullState() {
        KlineDataSourceConfig snap = getConfigSnapshot();
        List<Map<String, Object>> sourceViews = new ArrayList<>();
        String activeId = snap.getActiveSourceId();

        for (KlineDataSourceConfig.SourceEntry s : snap.getSources()) {
            SourceHealthState hs = healthStates.computeIfAbsent(s.getId(), k -> new SourceHealthState());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", s.getId());
            item.put("name", s.getName());
            item.put("type", s.getType());
            item.put("enabled", s.isEnabled());
            item.put("active", s.getId().equalsIgnoreCase(activeId));
            item.put("priority", s.getPriority());
            item.put("baseUrl", s.getBaseUrl());
            item.put("apiKeyConfigured", s.isApiKeyConfigured());
            item.put("maskedApiKey", s.maskedApiKey());
            item.put("apiKeyEnv", s.getApiKeyEnv());
            item.put("timeoutSec", s.getTimeoutSec());
            item.put("proxyPolicy", s.getProxyPolicy());
            item.put("description", s.getDescription());
            item.put("symbolOverrides", s.getSymbolOverrides());
            item.put("health", hs.toMap(s.isEnabled()));
            sourceViews.add(item);
        }

        List<Map<String, Object>> historyCopy;
        synchronized (switchHistory) {
            historyCopy = new ArrayList<>(switchHistory);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configPath", configPath != null ? configPath.toString() : "");
        out.put("activeSourceId", activeId);
        out.put("activeSource", getActiveSourceSummary());
        out.put("autoSwitchEnabled", snap.isAutoSwitchEnabled());
        out.put("autoFailbackEnabled", snap.isAutoFailbackEnabled());
        out.put("autoHealthCheckEnabled", snap.isAutoHealthCheckEnabled());
        out.put("healthCheckIntervalSec", snap.getHealthCheckIntervalSec());
        out.put("failureThreshold", snap.getFailureThreshold());
        out.put("recoveryThreshold", snap.getRecoveryThreshold());
        out.put("maxStaleSec", snap.getMaxStaleSec());
        out.put("perSymbolFallbackEnabled", snap.isPerSymbolFallbackEnabled());
        out.put("healthCheckSymbol", snap.getHealthCheckSymbol());
        out.put("lastFullHealthCheckUtcMs", lastFullHealthCheckUtcMs);
        out.put("lastFullHealthCheckUtcIso", lastFullHealthCheckUtcMs > 0 ? Instant.ofEpochMilli(lastFullHealthCheckUtcMs).toString() : null);
        out.put("freshness", getMarketDataFreshness());
        if (adapters.mt5LocalQuoteStore() != null) {
            out.put("mt5LocalStatus", adapters.mt5LocalQuoteStore().getStatus());
        }
        out.put("supportedTypes", adapters.supportedTypeMetadata());
        out.put("sources", sourceViews);
        out.put("switchHistory", historyCopy);
        return out;
    }

    public Map<String, Object> getMarketDataFreshness() {
        KlineDataSourceConfig snap = getConfigSnapshot();
        KlineDataSourceConfig.SourceEntry active = snap.findSource(snap.getActiveSourceId());
        SourceHealthState hs = active != null ? healthStates.get(active.getId()) : null;
        boolean marketOpen = isMarketOpenNow();
        boolean offlineFallback = active != null && "LOCAL_CSV".equals(active.getType());
        long now = System.currentTimeMillis();
        long lastBarMs = hs != null ? hs.lastBarUtcMs : 0L;
        long ageSec = lastBarMs > 0L ? Math.max(0L, (now - lastBarMs) / 1000L) : -1L;
        int maxStale = snap.getMaxStaleSec();

        boolean stale = false;
        String reason = "实时行情正常";
        if (!marketOpen) {
            reason = "外汇周末休市时段";
        } else if (offlineFallback) {
            boolean anyLiveHealthy = snap.getSources().stream()
                    .filter(s -> s.isEnabled() && !"LOCAL_CSV".equals(s.getType()))
                    .anyMatch(s -> {
                        SourceHealthState st = healthStates.get(s.getId());
                        return st != null && "HEALTHY".equals(st.status) && !st.stale;
                    });
            stale = !anyLiveHealthy && (maxStale <= 0 || ageSec < 0 || ageSec > maxStale);
            reason = stale ? "所有在线行情源不可用，当前退回静态本地 CSV（数据已陈旧）" : "当前处于本地 CSV 模式，等待自动回切";
        } else if (hs != null && hs.stale) {
            stale = true;
            reason = hs.lastError != null ? hs.lastError : ("主源行情滞后 " + ageSec + "s");
        } else if (hs != null && "UNHEALTHY".equals(hs.status)) {
            stale = true;
            reason = hs.lastError != null ? hs.lastError : "主行情源连续失败不可用";
        } else if (maxStale > 0 && lastBarMs > 0L && ageSec > maxStale) {
            stale = true;
            reason = "行情最新 K 线滞后 " + ageSec + "s (> " + maxStale + "s)";
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("activeSourceId", active != null ? active.getId() : snap.getActiveSourceId());
        m.put("activeSourceType", active != null ? active.getType() : "UNKNOWN");
        m.put("offlineFallback", offlineFallback);
        m.put("marketOpenUtc", marketOpen);
        m.put("lastBarUtcMs", lastBarMs > 0L ? lastBarMs : null);
        m.put("lastBarUtcIso", lastBarMs > 0L ? Instant.ofEpochMilli(lastBarMs).toString() : null);
        m.put("dataAgeSec", ageSec >= 0L ? ageSec : null);
        m.put("maxStaleSec", maxStale);
        m.put("stale", stale);
        m.put("reason", reason);
        return m;
    }

    private void notifyFreshnessListeners() {
        Consumer<Map<String, Object>> listener = this.freshnessListener;
        if (listener != null) {
            try {
                listener.accept(getMarketDataFreshness());
            } catch (Exception ignored) {
            }
        }
    }

    private boolean isMarketOpenNow() {
        Boolean forced = this.forceMarketOpenForTest;
        if (forced != null) {
            return forced;
        }
        return !isFxWeekendClosedUtc(Instant.now());
    }

    public static boolean isFxWeekendClosedUtc(Instant now) {
        ZonedDateTime utc = now.atZone(ZoneOffset.UTC);
        DayOfWeek dow = utc.getDayOfWeek();
        int minuteOfDay = utc.getHour() * 60 + utc.getMinute();
        if (dow == DayOfWeek.SATURDAY) {
            return true;
        }
        // Friday NY close at 22:00 UTC (allow 5m buffer)
        if (dow == DayOfWeek.FRIDAY && minuteOfDay >= 21 * 60 + 55) {
            return true;
        }
        // Sunday Sydney open around 22:00 UTC (allow 5m buffer)
        return dow == DayOfWeek.SUNDAY && minuteOfDay < 22 * 60 + 5;
    }

    private static long parseIsoUtcMs(String iso) {
        if (iso == null || iso.isBlank()) return 0L;
        try {
            return Instant.parse(iso.trim()).toEpochMilli();
        } catch (Exception ignored) {
            return 0L;
        }
    }

    public Map<String, Object> getActiveSourceSummary() {
        KlineDataSourceConfig snap = getConfigSnapshot();
        KlineDataSourceConfig.SourceEntry active = snap.findSource(snap.getActiveSourceId());
        Map<String, Object> m = new LinkedHashMap<>();
        if (active == null) {
            m.put("id", snap.getActiveSourceId());
            m.put("name", snap.getActiveSourceId());
            m.put("type", "UNKNOWN");
            m.put("status", "UNKNOWN");
            m.put("autoSwitchEnabled", snap.isAutoSwitchEnabled());
            return m;
        }
        SourceHealthState hs = healthStates.computeIfAbsent(active.getId(), k -> new SourceHealthState());
        m.put("id", active.getId());
        m.put("name", active.getName());
        m.put("type", active.getType());
        m.put("priority", active.getPriority());
        m.put("status", active.isEnabled() ? hs.status : "DISABLED");
        m.put("latencyMs", hs.latencyMs >= 0 ? hs.latencyMs : null);
        m.put("consecutiveFailures", hs.consecutiveFailures);
        m.put("lastCheckedUtcIso", hs.lastCheckedUtcMs > 0 ? Instant.ofEpochMilli(hs.lastCheckedUtcMs).toString() : null);
        m.put("lastError", hs.lastError);
        m.put("stale", hs.stale);
        m.put("barAgeSec", hs.barAgeSec >= 0 ? hs.barAgeSec : null);
        m.put("proxyPolicy", active.getProxyPolicy());
        m.put("autoSwitchEnabled", snap.isAutoSwitchEnabled());
        m.put("autoFailbackEnabled", snap.isAutoFailbackEnabled());
        m.put("autoHealthCheckEnabled", snap.isAutoHealthCheckEnabled());
        return m;
    }

    // =========================================================================
    // Internal Helpers
    // =========================================================================

    private void persistLocked(KlineDataSourceConfig next) throws IOException {
        next.validateAndNormalize();
        if (configPath != null) {
            KlineDataSourceConfig.saveYamlAtomic(configPath, next);
        }
        this.currentConfig = next;
    }

    private void recordSwitch(String fromId, String toId, String mode, String reason) {
        long now = System.currentTimeMillis();
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("timestampUtcMs", now);
        ev.put("timestampUtcIso", Instant.ofEpochMilli(now).toString());
        ev.put("fromSourceId", fromId);
        ev.put("toSourceId", toId);
        ev.put("mode", mode == null ? "MANUAL" : mode);
        ev.put("reason", reason == null ? "" : reason);
        synchronized (switchHistory) {
            switchHistory.addFirst(ev);
            while (switchHistory.size() > MAX_SWITCH_HISTORY) {
                switchHistory.removeLast();
            }
        }
        SwitchListener listener = this.switchListener;
        if (listener != null) {
            try {
                listener.onSwitch(fromId, toId, mode == null ? "MANUAL" : mode, reason == null ? "" : reason);
            } catch (Exception ignored) {
                // Never break switching on notification failure
            }
        }
    }

    private static SymbolFormatMeta inferFormatMeta(String sym) {
        if (sym.endsWith("JPY")) return new SymbolFormatMeta(0.012, 3);
        if (sym.startsWith("XAU")) return new SymbolFormatMeta(0.20, 2);
        if (sym.startsWith("XAG")) return new SymbolFormatMeta(0.025, 3);
        return new SymbolFormatMeta(0.00012, 5);
    }

    private static List<KlineBar> aggregateH4(List<KlineBar> h1Bars) {
        TreeMap<Long, double[]> buckets = new TreeMap<>();
        for (KlineBar b : h1Bars) {
            long k = (b.openSec() / 14400L) * 14400L;
            double[] cur = buckets.get(k);
            if (cur == null) {
                buckets.put(k, new double[]{b.open(), b.high(), b.low(), b.close(), b.volume()});
            } else {
                cur[1] = Math.max(cur[1], b.high());
                cur[2] = Math.min(cur[2], b.low());
                cur[3] = b.close();
                cur[4] += b.volume();
            }
        }
        List<KlineBar> out = new ArrayList<>(buckets.size());
        for (Map.Entry<Long, double[]> e : buckets.entrySet()) {
            double[] v = e.getValue();
            out.add(new KlineBar(e.getKey(), v[0], v[1], v[2], v[3], Math.round(v[4])));
        }
        return out;
    }

    private static int writeMt5Ticks(Path path, List<KlineBar> m1Bars, double spreadPrice, int decimals) throws IOException {
        String fmt = "%." + decimals + "f";
        double halfSp = spreadPrice * 0.5;
        int[] offsets = {2, 8, 14, 20, 26, 32, 38, 44, 50, 56};
        StringBuilder sb = new StringBuilder(m1Bars.size() * 480);
        sb.append("<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n");
        int count = 0;
        for (KlineBar b : m1Bars) {
            double o = b.open(), h = b.high(), l = b.low(), c = b.close();
            double[] wp = c >= o
                    ? new double[]{o, (o + l) * 0.5, l, l + (h - l) * 0.25, l + (h - l) * 0.50, l + (h - l) * 0.72, h, h - (h - c) * 0.4, c, c}
                    : new double[]{o, (o + h) * 0.5, h, h - (h - l) * 0.25, h - (h - l) * 0.50, h - (h - l) * 0.72, l, l + (c - l) * 0.4, c, c};
            long perTickVol = b.volume() > 0 ? Math.max(1L, Math.round(b.volume() / (double) offsets.length)) : 0L;
            for (int i = 0; i < offsets.length; i++) {
                Instant brokerInst = toBrokerUsDstEet(b.openSec() + offsets[i]);
                double bid = wp[i] - halfSp;
                double ask = wp[i] + halfSp;
                sb.append(DATE_FMT.format(brokerInst)).append('\t')
                        .append(TIME_FMT.format(brokerInst)).append(".000\t")
                        .append(String.format(Locale.US, fmt, bid)).append('\t')
                        .append(String.format(Locale.US, fmt, ask)).append("\t\t").append(perTickVol).append('\n');
                count++;
            }
        }
        atomicWrite(path, sb.toString());
        return count;
    }

    private static void writeBarCsv(Path path, List<KlineBar> bars, int decimals) throws IOException {
        String fmt = "%." + decimals + "f";
        StringBuilder sb = new StringBuilder(bars.size() * 64);
        sb.append("DATE,TIME,OPEN,HIGH,LOW,CLOSE,TICKVOL\n");
        for (KlineBar b : bars) {
            Instant brokerInst = toBrokerUsDstEet(b.openSec());
            long barVol = b.volume() > 0 ? b.volume() : 200L;
            sb.append(DATE_FMT.format(brokerInst)).append(',')
                    .append(TIME_FMT.format(brokerInst)).append(',')
                    .append(String.format(Locale.US, fmt, b.open())).append(',')
                    .append(String.format(Locale.US, fmt, b.high())).append(',')
                    .append(String.format(Locale.US, fmt, b.low())).append(',')
                    .append(String.format(Locale.US, fmt, b.close())).append(',').append(barVol).append('\n');
        }
        atomicWrite(path, sb.toString());
    }

    private static void atomicWrite(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp = path.getParent().resolve("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private record SpreadSelection(double price, String source) {}

    private SpreadSelection liveSpread(KlineDataSourceConfig.SourceEntry source, String symbol,
                                       double configured, int maxStaleSec) {
        if ("MT5_LOCAL".equals(source.getType()) && adapters.mt5LocalQuoteStore() != null) {
            String mapped = KlineDataSourceAdapters.mt5Symbol(source, symbol);
            var quote = adapters.mt5LocalQuoteStore().getQuote(mapped);
            long now = System.currentTimeMillis();
            int ageLimit = maxStaleSec > 0 ? maxStaleSec : 300;
            if (quote != null && quote.updatedAtUtcMs() > 0 && quote.updatedAtUtcMs() <= now
                    && now - quote.updatedAtUtcMs() <= ageLimit * 1000L
                    && Double.isFinite(quote.spreadPrice()) && quote.spreadPrice() > 0) {
                return new SpreadSelection(quote.spreadPrice(), "MT5_QUOTE");
            }
        }
        return new SpreadSelection(configured, "CONFIG_DEFAULT");
    }

    private static String warmupSourceKey(KlineDataSourceConfig.SourceEntry source, String symbol) {
        return CryptoHashUtils.sha256Hex(String.join("\n", source.getId(), source.getType(), source.getBaseUrl(),
                symbol, source.getSymbolOverrides().getOrDefault(symbol, "")));
    }

    private static List<String> syncWarmup(KlineDataSourceAdapter adapter, KlineDataSourceConfig.SourceEntry source,
            String symbol, Path dir, int maxAge, long firstTickUtc, int decimals, Map<String, Object> info) {
        List<String> frames = new ArrayList<>();
        if (warmupFresh(dir, symbol, maxAge)) {
            info.put("warmupRefreshed", false);
            return List.of("H1", "H4", "D1");
        }
        try {
            List<KlineBar> h1 = adapter.fetchOhlc(source, symbol, "1h", 300);
            addWarmup(dir, symbol, "H1", h1, 3600L, firstTickUtc, 60, decimals, frames);
            addWarmup(dir, symbol, "H4", aggregateH4(h1), 14400L, firstTickUtc, 40, decimals, frames);
        } catch (Exception ex) {
            info.put("warmupWarning", "H1/H4 预热当前不可用");
        }
        try {
            List<KlineBar> d1 = adapter.fetchOhlc(source, symbol, "1d", 90);
            addWarmup(dir, symbol, "D1", d1, 86400L, firstTickUtc, 40, decimals, frames);
        } catch (Exception ex) {
            info.put("warmupWarning", frames.isEmpty() ? "高周期预热当前不可用" : "部分高周期预热当前不可用");
        }
        info.put("warmupRefreshed", !frames.isEmpty());
        return List.copyOf(frames);
    }

    private static void addWarmup(Path dir, String symbol, String tf, List<KlineBar> bars, long seconds,
            long firstTickUtc, int limit, int decimals, List<String> frames) throws IOException {
        List<KlineBar> seeds = tail(bars.stream().filter(b -> b.openSec() + seconds <= firstTickUtc).toList(), limit);
        if (seeds.isEmpty()) return;
        Files.createDirectories(dir);
        writeBarCsv(dir.resolve(symbol + "_" + tf + ".csv"), seeds, decimals);
        frames.add(tf);
    }

    private static boolean warmupFresh(Path warmupDir, String sym, int maxAgeSec) {
        if (maxAgeSec <= 0) return false;
        long now = System.currentTimeMillis();
        for (String tf : List.of("H1", "H4", "D1")) {
            Path p = warmupDir.resolve(sym + "_" + tf + ".csv");
            try {
                if (!Files.exists(p) || (now - Files.getLastModifiedTime(p).toMillis()) > maxAgeSec * 1000L) {
                    return false;
                }
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }

    private static Instant toBrokerUsDstEet(long utcSec) {
        ZonedDateTime utc = Instant.ofEpochSecond(utcSec).atZone(ZoneOffset.UTC);
        int offsetH = isUsDst(utc) ? 3 : 2;
        return Instant.ofEpochSecond(utcSec + offsetH * 3600L);
    }

    private static boolean isUsDst(ZonedDateTime utc) {
        int year = utc.getYear();
        ZonedDateTime mar1 = ZonedDateTime.of(year, 3, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        int marDow = mar1.getDayOfWeek().getValue() % 7;
        ZonedDateTime dstStart = mar1.plusDays((7 - marDow) % 7 + 7).plusHours(7);
        ZonedDateTime nov1 = ZonedDateTime.of(year, 11, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        int novDow = nov1.getDayOfWeek().getValue() % 7;
        ZonedDateTime dstEnd = nov1.plusDays((7 - novDow) % 7).plusHours(6);
        return !utc.isBefore(dstStart) && utc.isBefore(dstEnd);
    }

    private static <T> List<T> tail(List<T> list, int n) {
        return list.size() <= n ? list : list.subList(list.size() - n, list.size());
    }
}
