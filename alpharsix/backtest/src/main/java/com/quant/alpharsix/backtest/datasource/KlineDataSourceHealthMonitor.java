package com.quant.alpharsix.backtest.datasource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Health-check auto-switch/failback evaluation, freshness assessment, FX weekend clock helper,
 * and status view builders extracted from {@link KlineDataSourceManager} (Architecture Refactoring Plan P2-2).
 */
final class KlineDataSourceHealthMonitor {

    private static final Logger log = LoggerFactory.getLogger(KlineDataSourceHealthMonitor.class);

    @FunctionalInterface
    interface SourceSwitcher {
        Map<String, Object> switchTo(String targetSourceId, String mode, String reason) throws Exception;
    }

    private KlineDataSourceHealthMonitor() {}

    static Map<String, Object> evaluateAutoSwitchAfterHealthCheck(
            KlineDataSourceConfig snap,
            String activeId,
            KlineDataSourceAdapters adapters,
            Map<String, KlineDataSourceManager.SourceHealthState> healthStates,
            Map<String, KlineDataSourceAdapter.HealthProbeResult> probeResults,
            SourceSwitcher switcher
    ) {
        KlineDataSourceConfig.SourceEntry activeEntry = snap.findSource(activeId);
        KlineDataSourceManager.SourceHealthState activeState = healthStates.get(activeId);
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
                    .filter(s -> isProbeHealthyAndFresh(s.getId(), healthStates, probeResults))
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
                return switcher.switchTo(candidate.getId(), "AUTO_HEALTH_CHECK", reason);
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
                    .filter(s -> isProbeHealthyAndFresh(s.getId(), healthStates, probeResults))
                    .filter(s -> {
                        KlineDataSourceManager.SourceHealthState hs = healthStates.get(s.getId());
                        return hs != null && hs.consecutiveSuccesses >= recThreshold;
                    })
                    .min(Comparator.comparingInt(KlineDataSourceConfig.SourceEntry::getPriority)
                            .thenComparing(KlineDataSourceConfig.SourceEntry::getId))
                    .orElse(null);

            if (better != null) {
                KlineDataSourceManager.SourceHealthState bhs = healthStates.get(better.getId());
                String reason = "高优先级实时源 " + better.getName() + " 已连续健康恢复 "
                        + (bhs != null ? bhs.consecutiveSuccesses : recThreshold)
                        + " 次，自动从 " + activeEntry.getName() + " 回切至主链路";
                try {
                    return switcher.switchTo(better.getId(), "AUTO_FAILBACK", reason);
                } catch (Exception ex) {
                    log.error("Auto-failback from {} to {} failed: {}", activeId, better.getId(), ex.getMessage());
                }
            }
        }

        return null;
    }

    static boolean isProbeHealthyAndFresh(
            String sourceId,
            Map<String, KlineDataSourceManager.SourceHealthState> healthStates,
            Map<String, KlineDataSourceAdapter.HealthProbeResult> probeResults
    ) {
        KlineDataSourceAdapter.HealthProbeResult pr = probeResults.get(sourceId);
        if (pr == null || !pr.ok()) return false;
        KlineDataSourceManager.SourceHealthState st = healthStates.get(sourceId);
        return st == null || !st.stale;
    }

    static Map<String, Object> buildProbeSummary(
            KlineDataSourceConfig snap,
            String probeSym,
            KlineDataSourceAdapters adapters,
            Map<String, KlineDataSourceManager.SourceHealthState> healthStates,
            Map<String, KlineDataSourceAdapter.HealthProbeResult> results
    ) {
        Map<String, Object> probeSummary = new LinkedHashMap<>();
        for (Map.Entry<String, KlineDataSourceAdapter.HealthProbeResult> e : results.entrySet()) {
            KlineDataSourceAdapter.HealthProbeResult p = e.getValue();
            KlineDataSourceManager.SourceHealthState st = healthStates.get(e.getKey());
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
        return probeSummary;
    }

    static Map<String, Object> buildFullState(
            Path configPath,
            KlineDataSourceConfig snap,
            KlineDataSourceAdapters adapters,
            Map<String, KlineDataSourceManager.SourceHealthState> healthStates,
            List<Map<String, Object>> historyCopy,
            long lastFullHealthCheckUtcMs,
            boolean marketOpen
    ) {
        List<Map<String, Object>> sourceViews = new ArrayList<>();
        String activeId = snap.getActiveSourceId();

        for (KlineDataSourceConfig.SourceEntry s : snap.getSources()) {
            KlineDataSourceManager.SourceHealthState hs = healthStates.computeIfAbsent(
                    s.getId(), k -> new KlineDataSourceManager.SourceHealthState());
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

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configPath", configPath != null ? configPath.toString() : "");
        out.put("activeSourceId", activeId);
        out.put("activeSource", buildActiveSourceSummary(snap, healthStates));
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
        out.put("freshness", buildMarketDataFreshness(snap, healthStates, marketOpen));
        if (adapters.mt5LocalQuoteStore() != null) {
            out.put("mt5LocalStatus", adapters.mt5LocalQuoteStore().getStatus());
        }
        out.put("supportedTypes", adapters.supportedTypeMetadata());
        out.put("sources", sourceViews);
        out.put("switchHistory", historyCopy);
        return out;
    }

    static Map<String, Object> buildMarketDataFreshness(
            KlineDataSourceConfig snap,
            Map<String, KlineDataSourceManager.SourceHealthState> healthStates,
            boolean marketOpen
    ) {
        KlineDataSourceConfig.SourceEntry active = snap.findSource(snap.getActiveSourceId());
        KlineDataSourceManager.SourceHealthState hs = active != null ? healthStates.get(active.getId()) : null;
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
                        KlineDataSourceManager.SourceHealthState st = healthStates.get(s.getId());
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

    static Map<String, Object> buildActiveSourceSummary(
            KlineDataSourceConfig snap,
            Map<String, KlineDataSourceManager.SourceHealthState> healthStates
    ) {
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
        KlineDataSourceManager.SourceHealthState hs = healthStates.computeIfAbsent(
                active.getId(), k -> new KlineDataSourceManager.SourceHealthState());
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

    static boolean isFxWeekendClosedUtc(Instant now) {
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

    static long parseIsoUtcMs(String iso) {
        if (iso == null || iso.isBlank()) return 0L;
        try {
            return Instant.parse(iso.trim()).toEpochMilli();
        } catch (Exception ignored) {
            return 0L;
        }
    }
}
