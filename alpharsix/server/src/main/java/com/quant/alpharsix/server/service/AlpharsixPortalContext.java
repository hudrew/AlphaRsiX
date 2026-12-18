package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.admin.ChartNotesService;
import com.quant.alpharsix.backtest.admin.ConfigHistoryService;
import com.quant.alpharsix.backtest.admin.ForecastAccuracyTracker;
import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.backtest.admin.SessionBriefingService;
import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceConfig;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceManager;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.backtest.loader.NewsCalendarCsvReader;
import com.quant.alpharsix.backtest.scheduler.LiveMarketSyncScheduler;
import com.quant.alpharsix.backtest.scheduler.SchedulerConfig;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.quartz.Scheduler;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Spring-managed control plane facade owning lifecycle, resolved configuration paths,
 * and delegating live refresh, async backtest tasks, and status telemetry to focused collaborators.
 */
@Slf4j
@Service
public class AlpharsixPortalContext {

    private final AlpharsixServerProperties properties;
    private final Scheduler quartzScheduler;
    private final RunArchiveService runArchiveService;
    private final ConfigLoaderService configLoaderService;
    private final LiveMarketRefreshService liveMarketRefreshService;
    private final BacktestTaskService backtestTaskService;
    private final SystemStatusService systemStatusService;

    @Getter private Path engineConfigPath;
    @Getter private Path indicatorConfigPath;
    @Getter private Path schedulerConfigPath;
    @Getter private Path dataSourceConfigPath;
    @Getter private Path externalSourcesConfigPath;
    @Getter private Path customAlertsConfigPath;
    @Getter private Path mt5StrategiesConfigPath;
    @Getter private Path mt5BacktestConfigPath;
    @Getter private Path researchPlanPath;
    @Getter private Path uiPreferencesPath;
    @Getter private Path instrumentsPath;
    @Getter private Path aiConfigPath;
    @Getter private Path tickDir;
    @Getter private Path warmupDir;
    // Only generated LIVE data lives in this writable cache. CSV simulations use uploaded inputs.
    private Path liveTickDir;
    private Path liveWarmupDir;

    Path liveTickDir() { return liveTickDir; }

    Path liveWarmupDir() { return liveWarmupDir; }
    @Getter private Path outputDir;
    @Getter private Path sqlSchemaPath;

    private ExecutorService jobExecutor;
    private ForecastRuntimeService forecastRuntime;

    @Getter private LiveMarketSyncScheduler liveSyncScheduler;
    @Getter private final ExternalDataSourceHub externalDataSourceHub;
    @Getter private final Mt5LocalQuoteStore mt5LocalQuoteStore;
    @Getter private final KlineDataSourceManager klineDataSourceManager;
    @Getter private final MacroFactorService macroFactorService;
    @Getter private final SessionBriefingService sessionBriefingService;
    @Getter private final CustomAlertService customAlertService;
    @Getter private final ChartNotesService chartNotesService;
    @Getter private final Mt5StrategyControlService mt5ControlService;
    @Getter private final Mt5BacktestService mt5BacktestService;
    @Getter private final AdminEventBus eventBus;
    @Getter private final ConfigHistoryService configHistoryService;
    @Getter private final HotStateStore hotStateStore;
    @Getter private final NotificationConfigService notificationConfigService;

    public AlpharsixPortalContext(
            AlpharsixServerProperties properties,
            SseEventGateway sseGateway,
            Scheduler quartzScheduler,
            MeterRegistry metrics,
            RunArchiveService runArchiveService,
            ConfigLoaderService configLoaderService,
            Mt5LocalQuoteStore mt5LocalQuoteStore,
            ExternalDataSourceHub externalDataSourceHub,
            MacroFactorService macroFactorService,
            SessionBriefingService sessionBriefingService,
            CustomAlertService customAlertService,
            ChartNotesService chartNotesService,
            AdminEventBus eventBus,
            Mt5StrategyControlService mt5ControlService,
            Mt5BacktestService mt5BacktestService,
            ConfigHistoryService configHistoryService,
            KlineDataSourceManager klineDataSourceManager,
            HotStateStore hotStateStore,
            NotificationConfigService notificationConfigService
    ) {
        this.properties = properties;
        this.quartzScheduler = quartzScheduler;
        this.runArchiveService = runArchiveService;
        this.configLoaderService = configLoaderService;
        metrics.gauge("alpharsix.mt5.accounts.online", mt5ControlService, Mt5StrategyControlService::onlineAccountCount);
        this.mt5LocalQuoteStore = mt5LocalQuoteStore;
        this.externalDataSourceHub = externalDataSourceHub;
        this.macroFactorService = macroFactorService;
        this.sessionBriefingService = sessionBriefingService;
        this.customAlertService = customAlertService;
        this.chartNotesService = chartNotesService;
        this.eventBus = eventBus;
        this.mt5ControlService = mt5ControlService;
        this.mt5BacktestService = mt5BacktestService;
        this.configHistoryService = configHistoryService;
        this.klineDataSourceManager = klineDataSourceManager;
        this.hotStateStore = hotStateStore != null ? hotStateStore : HotStateStore.noop();
        this.notificationConfigService = notificationConfigService;
        this.liveMarketRefreshService = new LiveMarketRefreshService(this, metrics.timer("alpharsix.live.refresh"));
        this.backtestTaskService = new BacktestTaskService(this, () -> this.jobExecutor, () -> this.outputDir);
        this.systemStatusService = new SystemStatusService(this, properties, sseGateway, System.currentTimeMillis());
    }

    @PostConstruct
    public void init() throws IOException {
        this.engineConfigPath = properties.resolveEngineConfigPath();
        this.indicatorConfigPath = properties.resolveSiblingConfig("indicators-default.yaml");
        this.schedulerConfigPath = properties.resolveSiblingConfig("scheduler-default.yaml");
        this.dataSourceConfigPath = properties.resolveSiblingConfig("kline-datasources.yaml");
        this.externalSourcesConfigPath = properties.resolveSiblingConfig("external-sources.yaml");
        this.customAlertsConfigPath = properties.resolveSiblingConfig("custom-alerts.yaml");
        this.mt5StrategiesConfigPath = properties.resolveSiblingConfig("mt5-strategies.yaml");
        this.mt5BacktestConfigPath = properties.resolveSiblingConfig("mt5-backtest.yaml");
        this.researchPlanPath = properties.resolveSiblingConfig("xauusd-pilot-real.yaml");
        this.uiPreferencesPath = properties.resolveSiblingConfig("ui-preferences.yaml");
        this.instrumentsPath = properties.resolveInstrumentsPath();
        this.aiConfigPath = properties.resolveAiConfigPath();
        this.tickDir = properties.resolveTickDir();
        this.warmupDir = properties.resolveWarmupDir();
        this.outputDir = properties.resolveOutputDir();
        this.sqlSchemaPath = properties.resolveSqlSchemaPath();
        this.jobExecutor = Executors.newFixedThreadPool(Math.max(1, properties.getJobPoolSize()));

        Files.createDirectories(outputDir);
        this.forecastRuntime = new ForecastRuntimeService(outputDir);
        Files.createDirectories(outputDir.resolve("runs"));
        Path liveInputDir = canonicalPath(outputDir.resolve("live_inputs"));
        for (Path historical : List.of(tickDir, warmupDir)) {
            Path canonical = canonicalPath(historical);
            if (liveInputDir.startsWith(canonical) || canonical.startsWith(liveInputDir)) {
                throw new IOException("LIVE 缓存与历史行情目录不得重叠: " + canonical);
            }
        }
        this.liveTickDir = checkLiveInputChild(liveInputDir, "ticks");
        this.liveWarmupDir = checkLiveInputChild(liveInputDir, "warmup");

        InstrumentRegistry loadedRegistry = loadRegistrySafe();
        this.klineDataSourceManager.setInstrumentRegistry(loadedRegistry);
        Mt5LocalQuoteStore.registerCanonicalSymbols(
                loadedRegistry.all().stream().map(s -> s.symbol()).toList());

        wireKlineListeners();
        runArchiveService.bootstrapExistingRunArchiveIfNeeded();
        backtestTaskService.loadTaskHistory();
        initLiveSyncScheduler();

        log.info("Spring Boot 4.2.0 AlpharsixPortalContext initialized (authEnabled={}, outputDir={}, schedulerEnabled={})",
                properties.isAuthEnabled(), outputDir.toAbsolutePath(),
                liveSyncScheduler.getConfig().getLiveMarketSync().isEnabled());
    }

    private void wireKlineListeners() {
        this.klineDataSourceManager.setSwitchListener((from, to, mode, reason) -> {
            externalDataSourceHub.notifyDataSourceFailoverAsync("KLINE", from, to, mode, reason);
            publishEvent("DATA_SOURCE_FAILOVER", Map.of(
                    "domain", "KLINE", "from", from, "to", to, "mode", mode, "reason", reason == null ? "" : reason
            ));
        });
        this.klineDataSourceManager.setFreshnessListener(freshness -> {
            if (freshness == null) return;
            boolean stale = Boolean.TRUE.equals(freshness.get("stale"));
            long ageSec = freshness.get("dataAgeSec") instanceof Number n ? n.longValue() : -1L;
            String reason = freshness.get("reason") != null ? String.valueOf(freshness.get("reason")) : "";
            if (mt5ControlService != null) {
                mt5ControlService.updateMarketDataFreshness(stale, ageSec, reason);
            }
            if (stale) {
                publishEvent("MARKET_DATA_STALE", freshness);
            }
        });
    }

    private void initLiveSyncScheduler() {
        SchedulerConfig schedCfg = loadSchedulerConfigSafe();
        String envSchedEnabled = properties.getLiveSyncSchedulerEnabled();
        if (envSchedEnabled != null && !envSchedEnabled.isBlank()) {
            boolean enabled = "true".equalsIgnoreCase(envSchedEnabled.trim()) || "1".equals(envSchedEnabled.trim());
            schedCfg.getLiveMarketSync().setEnabled(enabled);
        }
        this.liveSyncScheduler = new LiveMarketSyncScheduler(
                schedCfg,
                this::runScheduledSyncAndTrack,
                (sessionCode, briefCfg) -> {
                    for (String sym : briefCfg.getSymbols()) {
                        generateTrackedBriefing(sessionCode, sym, true, briefCfg.isPushWebhook());
                    }
                },
                quartzScheduler
        );
        KlineDataSourceConfig dsCfg = this.klineDataSourceManager.getConfigSnapshot();
        this.liveSyncScheduler.setHealthCheckExecutor(
                () -> this.klineDataSourceManager.checkAllSourcesHealth(true),
                dsCfg.isAutoHealthCheckEnabled(),
                dsCfg.getHealthCheckIntervalSec()
        );
        this.liveSyncScheduler.start();
    }

    private Map<String, Object> runScheduledSyncAndTrack(SchedulerConfig.LiveMarketSyncConfig cfg) throws IOException {
        Map<String, Object> result = executeLiveSyncAndRefreshInternal(
                cfg.getSymbols(), cfg.getTotalMinutes(), cfg.getWarmupCacheSec(), cfg.getAiMode(),
                cfg.getThreads(), null, false);
        if (result.get("refresh") instanceof Map<?, ?> refresh && Boolean.TRUE.equals(refresh.get("refreshed"))
                && !Boolean.TRUE.equals(refresh.get("skippedUnchanged"))
                && refresh.get("runId") instanceof String runId) {
            try {
                var registry = loadRegistrySafe();
                forecastRuntime.onLiveRefresh(runId, cfg.getSymbols(), registry, macroFactorService,
                        createCalendarService().listEvents(registry, false), System.currentTimeMillis());
            } catch (IOException | RuntimeException unavailable) {
                log.warn("Forecast tracking skipped after live sync: {}", unavailable.getClass().getSimpleName());
            }
        }
        return result;
    }

    public Map<String, Object> generateTrackedBriefing(String session, String symbol, boolean force, boolean pushWebhook)
            throws IOException {
        var registry = loadRegistrySafe();
        var response = sessionBriefingService.generateOrGet(session, symbol, force, pushWebhook,
                loadAiConfigSafe(), loadIndicatorConfigSafe(), createCalendarService(), registry);
        try {
            forecastRuntime.recordBriefing(response, registry, System.currentTimeMillis());
        } catch (IOException | RuntimeException unavailable) {
            log.warn("Forecast tracking skipped after briefing: {}", unavailable.getClass().getSimpleName());
        }
        return response;
    }

    public ForecastAccuracyTracker.Summary forecastAccuracySummary() throws IOException {
        return forecastRuntime.summary();
    }

    @PreDestroy
    public void destroy() {
        if (liveSyncScheduler != null) liveSyncScheduler.close();
        if (jobExecutor != null) jobExecutor.shutdownNow();
    }

    public void publishEvent(String eventType, Map<String, Object> payload) {
        if (eventBus != null) {
            eventBus.publish(eventType, payload);
        }
    }

    public void invalidateLiveRefreshFingerprint() {
        liveMarketRefreshService.invalidateFingerprint();
    }

    public void snapshotConfigBeforeWrite(String configKey, String reason) {
        if (configHistoryService != null) {
            configHistoryService.snapshotBeforeWrite(configKey, reason);
        }
    }

    public Map<String, Object> buildSystemStatus(String bindHost) {
        return systemStatusService.buildSystemStatus(bindHost);
    }

    public Map<String, Object> buildAiConfigResponse(AiAdvisorConfig cfg) throws IOException {
        return configLoaderService.buildAiConfigResponse(cfg);
    }

    public EconomicCalendarService createCalendarService() {
        AlpharsixEngineConfig engCfg = loadEngineConfigSafe();
        return new EconomicCalendarService(
                tickDir,
                engCfg.getNewsBlackoutBeforeSec(),
                engCfg.getNewsBlackoutAfterSec(),
                externalDataSourceHub != null ? externalDataSourceHub.httpFactory() : null,
                mt5LocalQuoteStore
        );
    }

    public List<BacktestTaskRecord> listTasksNewestFirst() {
        return backtestTaskService.listTasksNewestFirst();
    }

    public BacktestTaskRecord submitBacktestTask(TaskSubmitRequest req) {
        return backtestTaskService.submitBacktestTask(req);
    }

    private static Path canonicalPath(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        if (Files.exists(normalized, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return normalized.toRealPath();
        }
        return canonicalPath(normalized.getParent()).resolve(normalized.getFileName());
    }

    private static Path checkLiveInputChild(Path root, String name) throws IOException {
        Path expected = root.resolve(name);
        if (!canonicalPath(expected).equals(expected)) {
            throw new IOException("LIVE 缓存目录不得重定向: " + expected);
        }
        return expected;
    }

    public Map<String, Object> executeLiveSyncAndRefreshInternal(
            List<String> requestedSymbols,
            int totalMinutes,
            int warmupCacheSec,
            String aiMode,
            int threads,
            String overrideSourceId,
            boolean forceRefresh
    ) throws IOException {
        return liveMarketRefreshService.executeLiveSyncAndRefresh(
                requestedSymbols, totalMinutes, warmupCacheSec, aiMode, threads, overrideSourceId, forceRefresh);
    }

    public Map<String, Object> executeLiveRefreshInternal(
            List<String> requestedSymbols,
            String aiMode,
            int threads,
            boolean force
    ) throws IOException {
        return liveMarketRefreshService.executeLiveRefresh(requestedSymbols, aiMode, threads, force);
    }

    BrokerTimeConverter createTimeConverter(AlpharsixEngineConfig engineConfig) {
        return new BrokerTimeConverter(
                engineConfig.getBrokerTimeZoneMode(),
                engineConfig.getBrokerFixedOffsetHours(),
                engineConfig.getBrokerCustomZoneId()
        );
    }

    List<CalendarEvent> loadNewsCalendar(AlpharsixEngineConfig engineConfig) throws IOException {
        Path newsCsv = tickDir.resolve("news_calendar.csv");
        return Files.exists(newsCsv)
                ? NewsCalendarCsvReader.load(newsCsv, engineConfig.getNewsBlackoutBeforeSec(), engineConfig.getNewsBlackoutAfterSec())
                : List.of();
    }

    void writeOutputs(
            Path targetDir,
            EngineRunMeta runMeta,
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            BrokerTimeConverter timeConverter,
            String aiMode,
            boolean exportFeatures
    ) throws IOException {
        runArchiveService.writeOutputs(targetDir, runMeta, results, timeConverter, aiMode, exportFeatures);
    }

    public List<Bar> loadWarmupBarsForSymbol(String symbol, BrokerTimeConverter conv) throws IOException {
        return runArchiveService.loadWarmupBarsForSymbol(symbol, conv);
    }

    List<Bar> loadWarmupBarsForSymbol(String symbol, BrokerTimeConverter conv, Path source) throws IOException {
        return runArchiveService.loadWarmupBarsForSymbol(symbol, conv, source);
    }

    List<Bar> loadWarmupBarsForSymbol(String symbol, BrokerTimeConverter conv, Path source,
                                     java.util.Set<String> frames) throws IOException {
        return runArchiveService.loadWarmupBarsForSymbol(symbol, conv, source, frames);
    }

    public void promoteRunToActive(Path srcRunDir) throws IOException {
        runArchiveService.promoteRunToActive(srcRunDir);
    }

    public List<Map<String, Object>> scanDataDirectory(Path dir) throws IOException {
        return runArchiveService.scanDataDirectory(dir);
    }

    public static Path findCsvForSymbol(Path dir, String symbol) throws IOException {
        return RunArchiveService.findCsvForSymbol(dir, symbol);
    }

    public InstrumentRegistry loadRegistrySafe() {
        return configLoaderService.loadRegistrySafe();
    }

    public AlpharsixEngineConfig loadEngineConfigSafe() {
        return configLoaderService.loadEngineConfigSafe();
    }

    public AiAdvisorConfig loadAiConfigSafe() {
        return configLoaderService.loadAiConfigSafe();
    }

    public IndicatorConfig loadIndicatorConfigSafe() {
        IndicatorConfig cfg = configLoaderService.loadIndicatorConfigSafe();
        if (notificationConfigService != null) {
            notificationConfigService.getAuthoritativeAlertConfig().ifPresent(cfg::setAlerts);
        }
        return cfg;
    }

    public SchedulerConfig loadSchedulerConfigSafe() {
        return configLoaderService.loadSchedulerConfigSafe();
    }

    public Map<String, Object> readManifestSafe(Path manifestPath) {
        return runArchiveService.readManifestSafe(manifestPath);
    }

    public static long countFileLines(Path path) {
        return ConfigLoaderService.countFileLines(path);
    }

    public static String inferSymbol(String name) {
        return RunArchiveService.inferSymbol(name);
    }

    public record TaskSubmitRequest(
            List<@NotBlank String> symbols,
            String sourceMode,
            String aiMode,
            int demoHours,
            int threads,
            boolean exportFeatures
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DiagnoseRequest(
            @NotBlank(message = "symbol 不能为空") String symbol,
            @NotBlank(message = "timeframe 不能为空") String timeframe,
            Long utcTimestampMs,
            CopilotPageContext pageContext
    ) {
        public DiagnoseRequest(String symbol, String timeframe, Long utcTimestampMs) {
            this(symbol, timeframe, utcTimestampMs, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CopilotPageContext(String page, String intent, String jobId, String trialId) {}

    public record NewsImpactRequest(
            @NotBlank(message = "symbol 不能为空") String symbol,
            String currency,
            String country,
            String importance,
            @NotBlank(message = "eventName 不能为空") String eventName,
            long eventUtcMs,
            String actual,
            String forecast,
            String previous
    ) {}

    public static final class BacktestTaskRecord {
        public String taskId;
        public List<String> symbols = List.of();
        public String sourceMode;
        public String aiMode;
        public int demoHours;
        public int threads;
        public long createdAtUtcMs = System.currentTimeMillis();
        public volatile String status = "QUEUED";
        public volatile String runId;
        public volatile String configHash;
        public volatile String inputFingerprint;
        public volatile long startedAtUtcMs;
        public volatile long finishedAtUtcMs;
        public volatile String errorMessage;
        public List<String> logs = new CopyOnWriteArrayList<>();

        public BacktestTaskRecord() {}

        public BacktestTaskRecord(String taskId, List<String> symbols, String sourceMode, String aiMode, int demoHours, int threads) {
            this.taskId = taskId;
            this.symbols = symbols;
            this.sourceMode = sourceMode;
            this.aiMode = aiMode;
            this.demoHours = demoHours;
            this.threads = threads;
        }

        boolean isTerminal() {
            return "COMPLETED".equals(status) || "FAILED".equals(status) || "INTERRUPTED".equals(status);
        }

        public void appendLog(String msg) {
            logs.add("[" + Instant.now().toString().substring(11, 19) + " UTC] " + msg);
        }
    }
}
