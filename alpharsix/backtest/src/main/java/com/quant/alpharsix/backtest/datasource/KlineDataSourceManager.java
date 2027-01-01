package com.quant.alpharsix.backtest.datasource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
 * - Atomic MT5 tick CSV + strictly causal H1/H4/D1 warmup CSV generation (via {@link KlineSyncFileWriter})
 */
public final class KlineDataSourceManager {
    private static final Logger log = LoggerFactory.getLogger(KlineDataSourceManager.class);
    private static final int MAX_SWITCH_HISTORY = 50;

    private volatile com.quant.alpharsix.backtest.loader.InstrumentRegistry instrumentRegistry =
            com.quant.alpharsix.backtest.loader.InstrumentRegistry.builtInDefaults();

    public void setInstrumentRegistry(com.quant.alpharsix.backtest.loader.InstrumentRegistry registry) {
        if (registry != null) {
            this.instrumentRegistry = registry;
        }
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

            long parsedBarMs = KlineDataSourceHealthMonitor.parseIsoUtcMs(probe.lastBarUtcIso());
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
                boolean transientOfflineFallback = "LOCAL_CSV".equals(target.getType())
                        && mode != null && !"MANUAL".equalsIgnoreCase(mode);
                if (transientOfflineFallback) {
                    next.validateAndNormalize();
                    this.currentConfig = next;
                } else {
                    persistLocked(next);
                }
                recordSwitch(fromId, targetKey, mode, reason);
                log.info("Switched active K-line data source: {} -> {} (mode={}, persisted={}, reason={})",
                        fromId, targetKey, mode, !transientOfflineFallback, reason);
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
            switchOutcome = KlineDataSourceHealthMonitor.evaluateAutoSwitchAfterHealthCheck(
                    snap, currentConfig.getActiveSourceId(), adapters, healthStates, results,
                    this::switchActiveSource);
        }

        long healthyCount = results.entrySet().stream().filter(e -> {
            SourceHealthState st = healthStates.get(e.getKey());
            return e.getValue().ok() && (st == null || !st.stale);
        }).count();
        long unhealthyCount = results.size() - healthyCount;

        Map<String, Object> probeSummary = KlineDataSourceHealthMonitor.buildProbeSummary(
                snap, probeSym, adapters, healthStates, results);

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

        Set<String> attempted = new HashSet<>();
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
        return KlineSyncFileWriter.syncWithSingleSource(
                adapters, instrumentRegistry, tickDir, healthStates, isMarketOpenNow(),
                source, symbols, targetTickDir, targetWarmupDir, totalMinutes, warmupCacheSec, failureThreshold, maxStaleSec);
    }

    // =========================================================================
    // Status & View Models
    // =========================================================================

    public Map<String, Object> getFullState() {
        KlineDataSourceConfig snap = getConfigSnapshot();
        List<Map<String, Object>> historyCopy;
        synchronized (switchHistory) {
            historyCopy = new ArrayList<>(switchHistory);
        }
        return KlineDataSourceHealthMonitor.buildFullState(
                configPath, snap, adapters, healthStates, historyCopy, lastFullHealthCheckUtcMs, isMarketOpenNow());
    }

    public Map<String, Object> getMarketDataFreshness() {
        return KlineDataSourceHealthMonitor.buildMarketDataFreshness(
                getConfigSnapshot(), healthStates, isMarketOpenNow());
    }

    private void notifyFreshnessListeners() {
        Consumer<Map<String, Object>> listener = this.freshnessListener;
        if (listener != null) {
            try {
                listener.accept(getMarketDataFreshness());
            } catch (Exception ex) {
                log.debug("Market data freshness listener failed: {}", ex.getMessage());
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
        return KlineDataSourceHealthMonitor.isFxWeekendClosedUtc(now);
    }

    public Map<String, Object> getActiveSourceSummary() {
        return KlineDataSourceHealthMonitor.buildActiveSourceSummary(getConfigSnapshot(), healthStates);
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
            } catch (Exception ex) {
                // Never break switching on notification failure
                log.debug("Data source switch listener failed ({} -> {}): {}", fromId, toId, ex.getMessage());
            }
        }
    }
}
