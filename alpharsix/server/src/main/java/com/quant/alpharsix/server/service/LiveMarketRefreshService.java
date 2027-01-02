package com.quant.alpharsix.server.service;

import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.backtest.BatchExperimentRunner;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceManager;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.Mt5CsvTickFeed;
import com.quant.alpharsix.backtest.loader.NewsCalendarCsvReader;
import com.quant.alpharsix.backtest.loader.WebhookAlertNotifier;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.TickProvenance;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Cohesive service owning live market sync/refresh serialization, distributed locking,
 * input-fingerprint short-circuiting, hot-state snapshot mirroring, and alert fan-out.
 */
@Slf4j
final class LiveMarketRefreshService {

    private static final String REDIS_LIVE_FINGERPRINT_KEY = "live:fingerprint";
    private static final String REDIS_LIVE_SNAPSHOT_PREFIX = "live:snapshot:";
    private static final String REDIS_LIVE_SYNC_LOCK = "lock:live_sync";
    private static final Duration LIVE_HOT_TTL = Duration.ofHours(6);
    private static final Duration LIVE_SYNC_LOCK_TTL = Duration.ofSeconds(180);

    private final AlpharsixPortalContext ctx;
    private final Timer liveRefreshTimer;
    private final ReentrantLock liveSyncLock = new ReentrantLock();

    private volatile String lastLiveRefreshFingerprint = "";
    private volatile Map<String, MultiTimeframeSnapshot> lastLiveLatestSnapshots = Map.of();

    LiveMarketRefreshService(AlpharsixPortalContext ctx, Timer liveRefreshTimer) {
        this.ctx = ctx;
        this.liveRefreshTimer = liveRefreshTimer;
    }

    void invalidateFingerprint() {
        this.lastLiveRefreshFingerprint = "";
        HotStateStore store = ctx.getHotStateStore();
        if (store != null && store.isAvailable()) {
            store.delete(REDIS_LIVE_FINGERPRINT_KEY);
        }
    }

    Map<String, Object> executeLiveSyncAndRefresh(
            List<String> requestedSymbols,
            int totalMinutes,
            int warmupCacheSec,
            String aiMode,
            int threads,
            String overrideSourceId,
            boolean forceRefresh
    ) throws IOException {
        liveSyncLock.lock();
        HotStateStore store = ctx.getHotStateStore();
        String lockToken = UUID.randomUUID().toString();
        boolean acquiredDistributed = store.tryLock(REDIS_LIVE_SYNC_LOCK, lockToken, LIVE_SYNC_LOCK_TTL);
        try {
            if (!acquiredDistributed) {
                Map<String, Object> busy = new LinkedHashMap<>();
                busy.put("synced", false);
                busy.put("skippedLocked", true);
                busy.put("activeSourceId", ctx.getKlineDataSourceManager().getActiveSourceId());
                busy.put("message", "另一实例正在执行实时行情同步，本次调度跳过");
                return busy;
            }
            KlineDataSourceManager klineMgr = ctx.getKlineDataSourceManager();
            Map<String, Object> syncReport;
            Map<String, Object> refreshReport;
            long started = System.nanoTime();
            try {
                syncReport = klineMgr.syncSymbols(requestedSymbols, ctx.liveTickDir(), ctx.liveWarmupDir(),
                        totalMinutes, warmupCacheSec, overrideSourceId);
                boolean local = "LOCAL_CSV".equals(syncReport.get("sourceType"));
                MarketDataPublication marketData = MarketDataPublication.fromSync(syncReport);
                Map<String, Long> quoteTimes = marketData.onlineTimes(false);
                if (!local && quoteTimes.isEmpty()) {
                    throw new BizException(ErrorCode.TICK_DATA_MISSING, "本轮没有成功同步的在线行情");
                }
                List<String> liveSymbols = local ? marketData.offlineSymbols() : List.copyOf(quoteTimes.keySet());
                if (liveSymbols.isEmpty()) throw new BizException(ErrorCode.TICK_DATA_MISSING, "没有可发布的行情");
                refreshReport = refreshLiveData(liveSymbols, aiMode, threads, forceRefresh || !local,
                        local ? ctx.getTickDir() : ctx.liveTickDir(), local ? ctx.getWarmupDir() : ctx.liveWarmupDir(),
                        requestedSymbols, marketData);
            } catch (IOException | RuntimeException ex) {
                var mt5 = ctx.getMt5ControlService();
                if (mt5 != null) mt5.updateSyncedSnapshots(requestedSymbols, Map.of(), Map.of());
                throw ex;
            } finally {
                liveRefreshTimer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("synced", true);
            resp.put("activeSourceId", klineMgr.getActiveSourceId());
            resp.put("sync", syncReport);
            resp.put("refresh", refreshReport);
            return resp;
        } finally {
            if (acquiredDistributed) {
                store.unlock(REDIS_LIVE_SYNC_LOCK, lockToken);
            }
            liveSyncLock.unlock();
        }
    }

    Map<String, Object> executeLiveRefresh(
            List<String> requestedSymbols,
            String aiMode,
            int threads,
            boolean force
    ) throws IOException {
        liveSyncLock.lock();
        long started = System.nanoTime();
        try {
            // CSV resimulation is explicitly offline. Generated online caches belong to the validated sync path.
            return refreshLiveData(requestedSymbols, aiMode, threads, force, ctx.getTickDir(), ctx.getWarmupDir(),
                    null, MarketDataPublication.empty());
        } finally {
            liveSyncLock.unlock();
            liveRefreshTimer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    private Map<String, Object> refreshLiveData(List<String> requestedSymbols, String aiMode, int threads, boolean force,
                                                Path inputTicks, Path inputWarmup, List<String> syncScope,
                                                MarketDataPublication marketData)
            throws IOException {
        long t0 = System.currentTimeMillis();
        AlpharsixEngineConfig engineConfig = ctx.loadEngineConfigSafe();
        InstrumentRegistry registry = ctx.loadRegistrySafe();
        AiAdvisorConfig aiConfig = ctx.loadAiConfigSafe();
        aiConfig.setMode(aiMode);
        aiConfig.setCacheFilePath(ctx.getOutputDir().resolve("ai_cache.jsonl").toString());

        List<String> symbols = resolveRefreshSymbols(requestedSymbols, registry, inputTicks);
        EngineRunMeta runMeta = EngineConfigLoader.createRunMeta(engineConfig, "LIVE_POLL")
                .withTickProvenance(inputTicks.equals(ctx.liveTickDir())
                        ? TickProvenance.SYNTHETIC_FROM_M1 : TickProvenance.UNKNOWN);
        boolean online = inputTicks.equals(ctx.liveTickDir());
        String fingerprint = computeLiveInputFingerprint(runMeta.configHash(), symbols, aiMode, inputTicks, inputWarmup,
                marketData, online);
        if (!force && !fingerprint.isEmpty() && fingerprint.equals(lastLiveRefreshFingerprint) && !lastLiveLatestSnapshots.isEmpty()) {
            return buildSkippedResponse(runMeta, symbols, aiMode, t0);
        }

        BrokerTimeConverter timeConverter = ctx.createTimeConverter(engineConfig);
        List<CalendarEvent> allNews = ctx.loadNewsCalendar(engineConfig);
        List<BatchExperimentRunner.SymbolTask> symbolTasks = buildCsvTasks(symbols, registry, engineConfig, timeConverter, allNews,
                inputTicks, inputWarmup, marketData, online);

        try (HybridAiAlpharsixAdvisor aiAdvisor = "off".equalsIgnoreCase(aiMode)
                ? null : new HybridAiAlpharsixAdvisor(aiConfig)) {
            IndicatorConfig indCfg = ctx.loadIndicatorConfigSafe();
            List<SymbolBacktestPipeline.SymbolRunResult> results =
                    BatchExperimentRunner.runMultiSymbol(runMeta, engineConfig, indCfg, List.of(), symbolTasks, aiAdvisor, threads, 60);
            marketData.verifyFreshAt(System.currentTimeMillis());
            publishSnapshot(runMeta, results, timeConverter, aiMode, symbols, marketData);

            Map<String, MultiTimeframeSnapshot> latestBySym = extractLatestSnapshots(results);
            this.lastLiveLatestSnapshots = Map.copyOf(latestBySym);
            this.lastLiveRefreshFingerprint = fingerprint;
            mirrorLiveSnapshotsToHotStore(latestBySym, fingerprint);

            Mt5StrategyControlService mt5 = ctx.getMt5ControlService();
            if (mt5 != null) {
                if (syncScope == null) mt5.updateSnapshots(latestBySym);
                else mt5.updateSyncedSnapshots(syncScope, latestBySym, marketData.onlineTimes(true));
            }
            List<AlertSignal> customTriggered = ctx.getCustomAlertService() != null
                    ? ctx.getCustomAlertService().evaluateAgainstSnapshots(latestBySym)
                    : List.of();
            dispatchLiveAlerts(indCfg, results, customTriggered);
            persistLiveArtifactsQuietly(results, customTriggered);
        }

        long elapsed = System.currentTimeMillis() - t0;
        long updatedAt = System.currentTimeMillis();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("refreshed", true);
        resp.put("runId", runMeta.runId());
        resp.put("updatedAtUtcMs", updatedAt);
        resp.put("symbols", symbols);
        resp.put("aiMode", aiMode);
        resp.put("elapsedMs", elapsed);
        ctx.publishEvent("LIVE_REFRESH", Map.of(
                "runId", runMeta.runId(),
                "symbols", symbols,
                "elapsedMs", elapsed,
                "updatedAtUtcMs", updatedAt
        ));
        return resp;
    }

    private void publishSnapshot(EngineRunMeta run, List<SymbolBacktestPipeline.SymbolRunResult> results,
                                 BrokerTimeConverter converter, String aiMode, List<String> symbols,
                                 MarketDataPublication marketData) throws IOException {
        Files.createDirectories(ctx.getOutputDir());
        Path stage = Files.createTempDirectory(ctx.getOutputDir(), ".live-stage-");
        try {
            ctx.writeOutputs(stage, run, results, converter, aiMode, false);
            var publication = marketData.quotes().isEmpty() ? MarketDataPublication.offlineFiles(symbols) : marketData;
            publication.attachTo(stage.resolve("dashboard_data/manifest.json"));
            marketData.verifyFreshAt(System.currentTimeMillis());
            ctx.promoteRunToActive(stage);
        } finally {
            try {
                com.quant.alpharsix.server.framework.util.SafePathUtils.deleteDirectoryRecursive(stage);
            } catch (IOException ex) {
                log.warn("Could not clean live staging directory: {}", ex.getMessage());
            }
        }
    }

    private List<String> resolveRefreshSymbols(List<String> requestedSymbols, InstrumentRegistry registry,
                                               Path tickDir) throws IOException {
        List<String> symbols = new ArrayList<>(requestedSymbols);
        if (symbols.isEmpty() && Files.isDirectory(tickDir)) {
            try (Stream<Path> s = Files.list(tickDir)) {
                for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                    String fn = p.getFileName().toString();
                    if (fn.toLowerCase(Locale.ROOT).endsWith(".csv") && !fn.toLowerCase(Locale.ROOT).contains("news")) {
                        String candidate = fn.substring(0, fn.length() - 4).toUpperCase(Locale.ROOT);
                        if (registry.find(candidate) != null) {
                            symbols.add(candidate);
                        }
                    }
                }
            }
        }
        if (symbols.isEmpty()) {
            throw new BizException(ErrorCode.TICK_DATA_MISSING, "未在 " + tickDir + " 找到可用于实时刷新的品种 CSV 文件");
        }
        return symbols;
    }

    private List<BatchExperimentRunner.SymbolTask> buildCsvTasks(
            List<String> symbols,
            InstrumentRegistry registry,
            AlpharsixEngineConfig engineConfig,
            BrokerTimeConverter timeConverter,
            List<CalendarEvent> allNews,
            Path tickDir,
            Path warmupDir, MarketDataPublication marketData, boolean online
    ) throws IOException {
        List<BatchExperimentRunner.SymbolTask> symbolTasks = new ArrayList<>();
        for (String sym : symbols) {
            InstrumentSpec spec = registry.require(sym);
            Path csv = AlpharsixPortalContext.findCsvForSymbol(tickDir, sym);
            if (csv == null) continue;
            List<Bar> warmupBars;
            var warmup = marketData.warmups().get(sym);
            if (online) {
                // No verified source selection means no seeds, never the legacy flat online cache.
                warmupBars = warmup == null || warmup.frames().isEmpty() ? List.of()
                        : warmup.eligible(ctx.loadWarmupBarsForSymbol(sym, timeConverter,
                                warmup.directory(warmupDir), warmup.frames()));
            } else {
                warmupBars = ctx.loadWarmupBarsForSymbol(sym, timeConverter, warmupDir);
            }
            List<CalendarEvent> symNews = NewsCalendarCsvReader.filterForInstrument(allNews, spec);
            symbolTasks.add(new BatchExperimentRunner.SymbolTask(
                    spec,
                    () -> new Mt5CsvTickFeed(csv, spec, timeConverter, engineConfig.getMarketGapResetSec()),
                    warmupBars,
                    symNews
            ));
        }
        if (symbolTasks.isEmpty()) {
            throw new BizException(ErrorCode.TICK_DATA_MISSING, "未找到匹配的 Tick CSV 文件: " + symbols);
        }
        return symbolTasks;
    }

    private Map<String, Object> buildSkippedResponse(EngineRunMeta runMeta, List<String> symbols, String aiMode, long t0) {
        CustomAlertService customAlertService = ctx.getCustomAlertService();
        ExternalDataSourceHub externalHub = ctx.getExternalDataSourceHub();
        if (customAlertService != null) {
            List<AlertSignal> customFired = customAlertService.evaluateAgainstSnapshots(lastLiveLatestSnapshots);
            if (!customFired.isEmpty()) {
                MarketDataPersistenceService persistence = ctx.getMarketDataPersistenceService();
                if (persistence != null) {
                    persistence.persistTriggeredAlerts(customFired);
                }
                if (externalHub != null) {
                    IndicatorConfig indCfg = ctx.loadIndicatorConfigSafe();
                    for (AlertSignal sig : customFired) {
                        externalHub.dispatchIndicatorAlertToChannels(sig, 0L, indCfg.getAlerts());
                    }
                }
            }
        }
        Map<String, Object> skipped = new LinkedHashMap<>();
        skipped.put("refreshed", true);
        skipped.put("skippedUnchanged", true);
        skipped.put("runId", runMeta.runId());
        skipped.put("updatedAtUtcMs", System.currentTimeMillis());
        skipped.put("symbols", symbols);
        skipped.put("aiMode", aiMode);
        skipped.put("elapsedMs", System.currentTimeMillis() - t0);
        return skipped;
    }

    private static Map<String, MultiTimeframeSnapshot> extractLatestSnapshots(
            List<SymbolBacktestPipeline.SymbolRunResult> results
    ) {
        Map<String, MultiTimeframeSnapshot> latestBySym = new LinkedHashMap<>();
        for (SymbolBacktestPipeline.SymbolRunResult r : results) {
            if (r.latestProvisionalSnapshot() != null) {
                latestBySym.put(r.spec().symbol(), r.latestProvisionalSnapshot());
            }
        }
        return latestBySym;
    }

    private void persistLiveArtifactsQuietly(
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            List<AlertSignal> customTriggered
    ) {
        MarketDataPersistenceService persistence = ctx.getMarketDataPersistenceService();
        if (persistence == null || !persistence.isAvailable()) {
            return;
        }
        List<Bar> closedBars = new ArrayList<>();
        List<AlertSignal> allAlerts = new ArrayList<>();
        for (SymbolBacktestPipeline.SymbolRunResult r : results) {
            if (r.barsByTf() != null) {
                for (List<SymbolBacktestPipeline.BarWithFeatures> tfBars : r.barsByTf().values()) {
                    if (tfBars == null) continue;
                    for (SymbolBacktestPipeline.BarWithFeatures bwf : tfBars) {
                        if (bwf != null && bwf.bar() != null && bwf.bar().closed()) {
                            closedBars.add(bwf.bar());
                        }
                    }
                }
            }
            if (r.indicatorAlerts() != null) {
                allAlerts.addAll(r.indicatorAlerts());
            }
        }
        if (customTriggered != null && !customTriggered.isEmpty()) {
            allAlerts.addAll(customTriggered);
        }
        if (!closedBars.isEmpty()) {
            persistence.persistClosedBars(closedBars);
        }
        if (!allAlerts.isEmpty()) {
            persistence.persistTriggeredAlerts(allAlerts);
        }
    }

    private void dispatchLiveAlerts(
            IndicatorConfig indCfg,
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            List<AlertSignal> customTriggered
    ) {
        if (!indCfg.isEnabled() || !indCfg.getAlerts().isEnabled()) return;
        ExternalDataSourceHub externalHub = ctx.getExternalDataSourceHub();
        long freshCutoff = System.currentTimeMillis() - 300_000L;
        WebhookAlertNotifier legacyNotifier = (indCfg.getAlerts().isWebhookEnabled()
                && !indCfg.getAlerts().getWebhookUrl().isBlank())
                ? new WebhookAlertNotifier(indCfg.getAlerts().getWebhookUrl(), freshCutoff,
                externalHub != null ? externalHub.httpFactory() : null)
                : null;
        for (SymbolBacktestPipeline.SymbolRunResult r : results) {
            if (r.indicatorAlerts() == null) continue;
            for (AlertSignal sig : r.indicatorAlerts()) {
                if (indCfg.getAlerts().isSymbolMonitored(sig.symbol())) {
                    sendSignal(sig, freshCutoff, indCfg.getAlerts(), legacyNotifier, externalHub);
                }
            }
        }
        for (AlertSignal sig : customTriggered) {
            sendSignal(sig, 0L, indCfg.getAlerts(), legacyNotifier, externalHub);
        }
    }

    private static void sendSignal(
            AlertSignal sig,
            long cutoffMs,
            IndicatorConfig.AlertConfig alertCfg,
            WebhookAlertNotifier legacyNotifier,
            ExternalDataSourceHub externalHub
    ) {
        boolean muted = WebhookAlertNotifier.isMutedByQuietHours(System.currentTimeMillis(), alertCfg, sig.severity());
        if (!muted && legacyNotifier != null) {
            legacyNotifier.notifyAlert(sig);
        }
        if (externalHub != null) {
            externalHub.dispatchIndicatorAlertToChannels(sig, cutoffMs, alertCfg);
        }
    }

    private void mirrorLiveSnapshotsToHotStore(Map<String, MultiTimeframeSnapshot> latestBySym, String fingerprint) {
        HotStateStore hotStateStore = ctx.getHotStateStore();
        if (!hotStateStore.isAvailable()) return;
        try {
            if (fingerprint != null && !fingerprint.isBlank()) {
                hotStateStore.set(REDIS_LIVE_FINGERPRINT_KEY, fingerprint, LIVE_HOT_TTL);
            }
            for (Map.Entry<String, MultiTimeframeSnapshot> e : latestBySym.entrySet()) {
                String sym = e.getKey();
                MultiTimeframeSnapshot snap = e.getValue();
                if (sym == null || snap == null || snap.states() == null) continue;
                String key = REDIS_LIVE_SNAPSHOT_PREFIX + sym.toUpperCase(Locale.ROOT);
                for (Map.Entry<Timeframe, TimeframeAlpharsixState> tfEntry : snap.states().entrySet()) {
                    Timeframe tf = tfEntry.getKey();
                    TimeframeAlpharsixState st = tfEntry.getValue();
                    if (tf == null || st == null) continue;
                    Map<String, Object> compact = new LinkedHashMap<>();
                    compact.put("symbol", sym);
                    compact.put("timeframe", tf.name());
                    compact.put("utcTimestampMs", snap.utcTimestampMs());
                    compact.put("alpharsix", st.alpharsix() != null ? st.alpharsix().name() : "");
                    compact.put("direction", st.direction() != null ? st.direction().name() : "");
                    compact.put("confidence", st.confidence());
                    compact.put("latestMid", snap.latestMid());
                    compact.put("executionHaltActive", snap.executionHaltActive());
                    compact.put("warmupComplete", st.warmupComplete());
                    compact.put("barConfirmed", st.barConfirmed());
                    hotStateStore.hset(key, tf.name(), JsonYamlUtils.jsonMapper().writeValueAsString(compact), LIVE_HOT_TTL);
                }
            }
        } catch (Exception ex) {
            log.debug("Failed to mirror live snapshots to {}: {}", hotStateStore.backendName(), ex.getMessage());
        }
    }

    private String computeLiveInputFingerprint(String engineConfigHash, List<String> symbols, String aiMode,
                                               Path tickDir, Path warmupDir, MarketDataPublication marketData, boolean online) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(engineConfigHash).append('|').append(aiMode).append('|')
                .append(tickDir).append('|').append(warmupDir).append('|');
        appendFileSig(sb, ctx.getIndicatorConfigPath());
        appendFileSig(sb, ctx.getInstrumentsPath());
        appendFileSig(sb, ctx.getTickDir().resolve("news_calendar.csv"));
        for (String sym : symbols) {
            sb.append(sym).append(':');
            appendFileSig(sb, AlpharsixPortalContext.findCsvForSymbol(tickDir, sym));
            var warmup = marketData.warmups().get(sym);
            if (online && warmup == null) continue;
            Path scoped = online ? warmup.directory(warmupDir) : warmupDir;
            if (online) sb.append(warmup.sourceKey()).append('|');
            for (Timeframe tf : List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1)) {
                if (!online || warmup.frames().contains(tf.name())) appendFileSig(sb, scoped.resolve(sym + "_" + tf.name() + ".csv"));
            }
        }
        return sb.toString();
    }

    private static void appendFileSig(StringBuilder sb, Path p) {
        if (p == null || !Files.exists(p)) {
            sb.append("none;");
            return;
        }
        try {
            sb.append(Files.size(p)).append('@').append(Files.getLastModifiedTime(p).toMillis()).append(';');
        } catch (IOException ex) {
            sb.append("err;");
        }
    }
}
