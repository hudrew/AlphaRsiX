package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiSecretStore;
import com.quant.alpharsix.ai.config.AiTaskType;
import com.quant.alpharsix.backtest.BatchExperimentRunner;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.admin.ChartNotesService;
import com.quant.alpharsix.backtest.admin.ConfigHistoryService;
import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.admin.InMemoryLogBufferAppender;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.backtest.admin.SessionBriefingService;
import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceConfig;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceManager;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.HistoricalBarCsvReader;
import com.quant.alpharsix.backtest.loader.IndicatorConfigLoader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.backtest.loader.Mt5CsvTickFeed;
import com.quant.alpharsix.backtest.loader.NewsCalendarCsvReader;
import com.quant.alpharsix.backtest.loader.SyntheticTickFeed;
import com.quant.alpharsix.backtest.loader.WebhookAlertNotifier;
import com.quant.alpharsix.backtest.report.DashboardDataExporter;
import com.quant.alpharsix.backtest.report.MarkdownReportWriter;
import com.quant.alpharsix.backtest.report.MultiSymbolSummaryWriter;
import com.quant.alpharsix.backtest.report.TimelineCsvExporter;
import com.quant.alpharsix.backtest.scheduler.LiveMarketSyncScheduler;
import com.quant.alpharsix.backtest.scheduler.SchedulerConfig;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.framework.cache.RedisHotStateStore;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.quartz.Scheduler;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Spring-managed control plane coordinator owning domain services, configuration paths,
 * async backtest task queue, live market refresh lock, atomic run promotion, and SSE bridging.
 */
@Slf4j
@Service
public class AlpharsixPortalContext {

    private final AlpharsixServerProperties properties;
    private final SseEventGateway sseGateway;
    private final Scheduler quartzScheduler;
    private final Timer liveRefreshTimer;
    private final RunArchiveService runArchiveService;
    private final ConfigLoaderService configLoaderService;

    @Getter private Path engineConfigPath;
    @Getter private Path indicatorConfigPath;
    @Getter private Path schedulerConfigPath;
    @Getter private Path dataSourceConfigPath;
    @Getter private Path externalSourcesConfigPath;
    @Getter private Path customAlertsConfigPath;
    @Getter private Path mt5StrategiesConfigPath;
    @Getter private Path mt5BacktestConfigPath;
    @Getter private Path instrumentsPath;
    @Getter private Path aiConfigPath;
    @Getter private Path tickDir;
    @Getter private Path warmupDir;
    // Only generated LIVE data lives in this writable cache. CSV simulations use uploaded inputs.
    private Path liveTickDir;
    private Path liveWarmupDir;
    @Getter private Path outputDir;
    @Getter private Path sqlSchemaPath;

    private static final int MAX_TASK_HISTORY = 100;
    private final LinkedHashMap<String, BacktestTaskRecord> tasks = new LinkedHashMap<>();
    private ExecutorService jobExecutor;
    private final ReentrantLock liveSyncLock = new ReentrantLock();
    private final long serverStartMs = System.currentTimeMillis();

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

    private static final String REDIS_LIVE_FINGERPRINT_KEY = "live:fingerprint";
    private static final String REDIS_LIVE_SNAPSHOT_PREFIX = "live:snapshot:";
    private static final String REDIS_LIVE_SYNC_LOCK = "lock:live_sync";
    private static final Duration LIVE_HOT_TTL = Duration.ofHours(6);
    private static final Duration LIVE_SYNC_LOCK_TTL = Duration.ofSeconds(180);

    private volatile String lastLiveRefreshFingerprint = "";
    private volatile Map<String, MultiTimeframeSnapshot> lastLiveLatestSnapshots = Map.of();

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
            HotStateStore hotStateStore
    ) {
        this.properties = properties;
        this.sseGateway = sseGateway;
        this.quartzScheduler = quartzScheduler;
        this.liveRefreshTimer = metrics.timer("alpharsix.live.refresh");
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
        this.instrumentsPath = properties.resolveInstrumentsPath();
        this.aiConfigPath = properties.resolveAiConfigPath();
        this.tickDir = properties.resolveTickDir();
        this.warmupDir = properties.resolveWarmupDir();
        this.outputDir = properties.resolveOutputDir();
        this.sqlSchemaPath = properties.resolveSqlSchemaPath();
        this.jobExecutor = Executors.newFixedThreadPool(Math.max(1, properties.getJobPoolSize()));

        Files.createDirectories(outputDir);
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

        bootstrapExistingRunArchiveIfNeeded();
        loadTaskHistory();

        SchedulerConfig schedCfg = loadSchedulerConfigSafe();
        String envSchedEnabled = properties.getLiveSyncSchedulerEnabled();
        if (envSchedEnabled != null && !envSchedEnabled.isBlank()) {
            boolean enabled = "true".equalsIgnoreCase(envSchedEnabled.trim()) || "1".equals(envSchedEnabled.trim());
            schedCfg.getLiveMarketSync().setEnabled(enabled);
        }
        this.liveSyncScheduler = new LiveMarketSyncScheduler(
                schedCfg,
                cfg -> executeLiveSyncAndRefreshInternal(
                        cfg.getSymbols(),
                        cfg.getTotalMinutes(),
                        cfg.getWarmupCacheSec(),
                        cfg.getAiMode(),
                        cfg.getThreads(),
                        null,
                        false
                ),
                (sessionCode, briefCfg) -> {
                    for (String sym : briefCfg.getSymbols()) {
                        sessionBriefingService.generateOrGet(
                                sessionCode,
                                sym,
                                true,
                                briefCfg.isPushWebhook(),
                                loadAiConfigSafe(),
                                loadIndicatorConfigSafe(),
                                createCalendarService(),
                                loadRegistrySafe()
                        );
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

        log.info("Spring Boot 4.2.0 AlpharsixPortalContext initialized (authEnabled={}, outputDir={}, schedulerEnabled={})",
                properties.isAuthEnabled(), outputDir.toAbsolutePath(), schedCfg.getLiveMarketSync().isEnabled());
    }

    @PreDestroy
    public void destroy() {
        if (liveSyncScheduler != null) liveSyncScheduler.close();
        if (jobExecutor != null) jobExecutor.shutdownNow();
    }

    public void publishEvent(String eventType, Map<String, Object> payload) {
        eventBus.publish(eventType, payload);
    }

    public void invalidateLiveRefreshFingerprint() {
        this.lastLiveRefreshFingerprint = "";
        if (hotStateStore.isAvailable()) {
            hotStateStore.delete(REDIS_LIVE_FINGERPRINT_KEY);
        }
    }

    public void snapshotConfigBeforeWrite(String configKey, String reason) {
        if (configHistoryService != null) {
            configHistoryService.snapshotBeforeWrite(configKey, reason);
        }
    }

    public Map<String, Object> buildSystemStatus(String bindHost) {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        long heapUsedMb = mem.getHeapMemoryUsage().getUsed() / (1024 * 1024);
        long heapMaxMb = mem.getHeapMemoryUsage().getMax() / (1024 * 1024);

        InstrumentRegistry reg = loadRegistrySafe();
        AlpharsixEngineConfig engCfg = loadEngineConfigSafe();
        EngineRunMeta meta = EngineConfigLoader.createRunMeta(engCfg, "ADMIN");
        AiAdvisorConfig aiCfg = loadAiConfigSafe();
        Map<String, Object> activeManifest = readManifestSafe(outputDir.resolve("dashboard_data/manifest.json"));

        long cacheLines = countFileLines(outputDir.resolve("ai_cache.jsonl"));
        var taskSnapshot = listTasksNewestFirst();
        long runningTasks = taskSnapshot.stream().filter(t -> "RUNNING".equals(t.status)).count();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "UP");
        resp.put("framework", "Spring Boot 4.2.0 (Java 25 Virtual Threads)");
        resp.put("bindHost", bindHost);
        resp.put("authEnabled", properties.isAuthEnabled());
        resp.put("utcNowIso", Instant.now().toString());
        resp.put("utcNowMs", System.currentTimeMillis());
        resp.put("uptimeSec", (System.currentTimeMillis() - serverStartMs) / 1000L);
        resp.put("javaVersion", System.getProperty("java.version"));
        resp.put("timezone", System.getProperty("user.timezone"));
        resp.put("engineVersion", engCfg.getEngineVersion());
        resp.put("currentConfigHash", meta.configHash());
        resp.put("heapUsedMb", heapUsedMb);
        resp.put("heapMaxMb", heapMaxMb);
        resp.put("instrumentCount", reg.all().size());
        resp.put("aiMode", aiCfg.getMode());
        resp.put("aiActiveModelId", aiCfg.getActiveModelId());
        resp.put("aiProvider", aiCfg.effectiveProviderName(AiTaskType.ALPHARSIX_REVIEW));
        resp.put("aiModel", aiCfg.effectiveModelName(AiTaskType.ALPHARSIX_REVIEW));
        resp.put("aiCacheEntries", cacheLines);
        resp.put("runningTasks", runningTasks);
        resp.put("totalTasks", taskSnapshot.size());
        resp.put("activeRunId", activeManifest != null ? activeManifest.get("runId") : null);
        resp.put("activeRunSymbols", activeManifest != null ? activeManifest.get("symbols") : List.of());
        resp.put("liveSyncScheduler", liveSyncScheduler != null ? liveSyncScheduler.getSummary() : Map.of());
        resp.put("activeKlineSource", klineDataSourceManager != null ? klineDataSourceManager.getActiveSourceSummary() : Map.of());
        resp.put("redis", buildRedisStatus());
        resp.put("sseClients", sseGateway.activeClientCount());
        resp.put("logCounts", InMemoryLogBufferAppender.levelCounts());
        Map<String, String> paths = new LinkedHashMap<>();
        paths.put("engineConfig", engineConfigPath.toString());
        paths.put("indicatorConfig", indicatorConfigPath.toString());
        paths.put("schedulerConfig", schedulerConfigPath.toString());
        paths.put("dataSourceConfig", dataSourceConfigPath.toString());
        paths.put("externalSourcesConfig", externalSourcesConfigPath.toString());
        paths.put("instruments", instrumentsPath.toString());
        paths.put("aiConfig", aiConfigPath.toString());
        paths.put("tickDir", tickDir.toString());
        paths.put("warmupDir", warmupDir.toString());
        paths.put("outputDir", outputDir.toString());
        resp.put("paths", paths);
        return resp;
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

    public synchronized List<BacktestTaskRecord> listTasksNewestFirst() {
        return List.copyOf(tasks.reversed().values());
    }

    public BacktestTaskRecord submitBacktestTask(TaskSubmitRequest req) {
        List<String> symbols = (req.symbols() == null || req.symbols().isEmpty())
                ? List.of("XAUUSD", "EURUSD", "USDJPY", "GBPJPY")
                : req.symbols().stream().map(s -> s.trim().toUpperCase(Locale.ROOT)).toList();
        String sourceMode = (req.sourceMode() == null || req.sourceMode().isBlank())
                ? "SYNTHETIC" : req.sourceMode().toUpperCase(Locale.ROOT);
        String aiMode = (req.aiMode() == null || req.aiMode().isBlank())
                ? loadAiConfigSafe().getMode() : req.aiMode().toLowerCase(Locale.ROOT);
        int demoHours = req.demoHours() <= 0 ? 48 : Math.min(720, req.demoHours());
        int threads = req.threads() <= 0 ? 4 : Math.min(8, req.threads());
        boolean exportFeatures = req.exportFeatures();

        String taskId = "task_" + UUID.randomUUID().toString().substring(0, 8);
        BacktestTaskRecord rec = new BacktestTaskRecord(
                taskId, symbols, sourceMode, aiMode, demoHours, threads);
        synchronized (this) {
            tasks.put(taskId, rec);
            persistTaskHistory();
        }

        jobExecutor.submit(() -> executeBacktestTask(rec, exportFeatures));
        return rec;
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
        liveSyncLock.lock();
        String lockToken = UUID.randomUUID().toString();
        boolean acquiredDistributed = hotStateStore.tryLock(REDIS_LIVE_SYNC_LOCK, lockToken, LIVE_SYNC_LOCK_TTL);
        try {
            if (!acquiredDistributed) {
                Map<String, Object> busy = new LinkedHashMap<>();
                busy.put("synced", false);
                busy.put("skippedLocked", true);
                busy.put("activeSourceId", klineDataSourceManager.getActiveSourceId());
                busy.put("message", "另一实例正在执行实时行情同步，本次调度跳过");
                return busy;
            }
            Map<String, Object> syncReport;
            Map<String, Object> refreshReport;
            long started = System.nanoTime();
            try {
                syncReport = klineDataSourceManager.syncSymbols(
                        requestedSymbols, liveTickDir, liveWarmupDir, totalMinutes, warmupCacheSec, overrideSourceId);
                boolean local = "LOCAL_CSV".equals(syncReport.get("sourceType"));
                Map<String, Long> quoteTimes = onlineBarTimes(syncReport);
                if (!local && quoteTimes.isEmpty()) {
                    throw new BizException(ErrorCode.TICK_DATA_MISSING, "本轮没有成功同步的在线行情");
                }
                List<String> liveSymbols = local ? requestedSymbols : List.copyOf(quoteTimes.keySet());
                refreshReport = refreshLiveData(liveSymbols, aiMode, threads, forceRefresh || !local,
                        local ? tickDir : liveTickDir, local ? warmupDir : liveWarmupDir,
                        requestedSymbols, quoteTimes);
            } catch (IOException | RuntimeException ex) {
                if (mt5ControlService != null) {
                    mt5ControlService.updateSyncedSnapshots(requestedSymbols, Map.of(), Map.of());
                }
                throw ex;
            } finally {
                liveRefreshTimer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("synced", true);
            resp.put("activeSourceId", klineDataSourceManager.getActiveSourceId());
            resp.put("sync", syncReport);
            resp.put("refresh", refreshReport);
            return resp;
        } finally {
            if (acquiredDistributed) {
                hotStateStore.unlock(REDIS_LIVE_SYNC_LOCK, lockToken);
            }
            liveSyncLock.unlock();
        }
    }

    private static Map<String, Long> onlineBarTimes(Map<String, Object> report) {
        Map<String, Long> times = new LinkedHashMap<>();
        if (!"LOCAL_CSV".equals(report.get("sourceType")) && report.get("symbols") instanceof Map<?, ?> details) {
            details.forEach((key, value) -> {
                if (key instanceof String symbol && value instanceof Map<?, ?> info
                        && Boolean.TRUE.equals(info.get("ok")) && !Boolean.TRUE.equals(info.get("localReuse"))
                        && info.get("lastUtcIso") instanceof String iso) {
                    try {
                        times.put(symbol, Instant.parse(iso).toEpochMilli());
                    } catch (java.time.format.DateTimeParseException ignored) {
                        // Unverifiable timestamps cannot authorize AUTO.
                    }
                }
            });
        }
        return times;
    }

    public Map<String, Object> executeLiveRefreshInternal(
            List<String> requestedSymbols,
            String aiMode,
            int threads,
            boolean force
    ) throws IOException {
        liveSyncLock.lock();
        long started = System.nanoTime();
        try {
            boolean generated = Files.isDirectory(liveTickDir);
            return refreshLiveData(requestedSymbols, aiMode, threads, force,
                    generated ? liveTickDir : tickDir, generated ? liveWarmupDir : warmupDir, null, Map.of());
        } finally {
            liveSyncLock.unlock();
            liveRefreshTimer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    private Map<String, Object> refreshLiveData(List<String> requestedSymbols, String aiMode, int threads,
                                                boolean force, Path inputTicks, Path inputWarmup,
                                                List<String> syncScope, Map<String, Long> onlineBarTimes)
            throws IOException {
        long t0 = System.currentTimeMillis();
        AlpharsixEngineConfig engineConfig = loadEngineConfigSafe();
        InstrumentRegistry registry = loadRegistrySafe();
        AiAdvisorConfig aiConfig = loadAiConfigSafe();
        aiConfig.setMode(aiMode);
        aiConfig.setCacheFilePath(outputDir.resolve("ai_cache.jsonl").toString());

        List<String> symbols = new ArrayList<>(requestedSymbols);
        if (symbols.isEmpty() && Files.isDirectory(inputTicks)) {
            try (Stream<Path> s = Files.list(inputTicks)) {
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
            throw new BizException(ErrorCode.TICK_DATA_MISSING, "未在 " + inputTicks + " 找到可用于实时刷新的品种 CSV 文件");
        }

        EngineRunMeta runMeta = EngineConfigLoader.createRunMeta(engineConfig, "LIVE_POLL");
        String fingerprint = computeLiveInputFingerprint(runMeta.configHash(), symbols, aiMode, inputTicks, inputWarmup);
        if (!force && !fingerprint.isEmpty() && fingerprint.equals(lastLiveRefreshFingerprint) && !lastLiveLatestSnapshots.isEmpty()) {
            if (customAlertService != null) {
                List<AlertSignal> customFired = customAlertService.evaluateAgainstSnapshots(lastLiveLatestSnapshots);
                if (!customFired.isEmpty() && externalDataSourceHub != null) {
                    IndicatorConfig indCfg = loadIndicatorConfigSafe();
                    for (AlertSignal sig : customFired) {
                        externalDataSourceHub.dispatchIndicatorAlertToChannels(sig, 0L, indCfg.getAlerts());
                    }
                }
            }
            if (syncScope != null && mt5ControlService != null) {
                mt5ControlService.updateSyncedSnapshots(syncScope, Map.of(), Map.of());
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

        BrokerTimeConverter timeConverter = createTimeConverter(engineConfig);
        List<CalendarEvent> allNews = loadNewsCalendar(engineConfig);

        List<BatchExperimentRunner.SymbolTask> symbolTasks = new ArrayList<>();
        for (String sym : symbols) {
            InstrumentSpec spec = registry.require(sym);
            // The online receipt describes only the exact file generated for that symbol.
            Path csv = onlineBarTimes.containsKey(sym) ? inputTicks.resolve(sym + ".csv") : findCsvForSymbol(inputTicks, sym);
            if (csv == null || !Files.isRegularFile(csv)) continue;
            List<Bar> warmupBars = runArchiveService.loadWarmupBarsForSymbol(sym, timeConverter, inputWarmup);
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

        Path liveArchiveDir = outputDir.resolve("runs").resolve("live_latest");
        Files.createDirectories(liveArchiveDir);

        try (HybridAiAlpharsixAdvisor aiAdvisor = "off".equalsIgnoreCase(aiMode)
                ? null : new HybridAiAlpharsixAdvisor(aiConfig)) {
            IndicatorConfig indCfg = loadIndicatorConfigSafe();
            List<SymbolBacktestPipeline.SymbolRunResult> results =
                    BatchExperimentRunner.runMultiSymbol(runMeta, engineConfig, indCfg, List.of(), symbolTasks, aiAdvisor, threads, 60);
            writeOutputs(liveArchiveDir, runMeta, results, timeConverter, aiMode, false);
            promoteRunToActive(liveArchiveDir);

            List<AlertSignal> customTriggered = List.of();
            Map<String, MultiTimeframeSnapshot> latestBySym = new LinkedHashMap<>();
            for (SymbolBacktestPipeline.SymbolRunResult r : results) {
                if (r.latestProvisionalSnapshot() != null) {
                    latestBySym.put(r.spec().symbol(), r.latestProvisionalSnapshot());
                }
            }
            this.lastLiveLatestSnapshots = Map.copyOf(latestBySym);
            this.lastLiveRefreshFingerprint = fingerprint;
            mirrorLiveSnapshotsToHotStore(latestBySym, fingerprint);
            if (mt5ControlService != null) {
                if (syncScope == null) {
                    mt5ControlService.updateSnapshots(latestBySym);
                } else {
                    mt5ControlService.updateSyncedSnapshots(syncScope, latestBySym, onlineBarTimes);
                }
            }
            if (customAlertService != null) {
                customTriggered = customAlertService.evaluateAgainstSnapshots(latestBySym);
            }

            if (indCfg.isEnabled() && indCfg.getAlerts().isEnabled()) {
                long freshCutoff = System.currentTimeMillis() - 300_000L;
                WebhookAlertNotifier legacyNotifier = (indCfg.getAlerts().isWebhookEnabled()
                        && !indCfg.getAlerts().getWebhookUrl().isBlank())
                        ? new WebhookAlertNotifier(indCfg.getAlerts().getWebhookUrl(), freshCutoff,
                        externalDataSourceHub != null ? externalDataSourceHub.httpFactory() : null)
                        : null;
                for (SymbolBacktestPipeline.SymbolRunResult r : results) {
                    if (r.indicatorAlerts() != null) {
                        for (AlertSignal sig : r.indicatorAlerts()) {
                            if (indCfg.getAlerts().isSymbolMonitored(sig.symbol())) {
                                boolean muted = WebhookAlertNotifier.isMutedByQuietHours(
                                        System.currentTimeMillis(), indCfg.getAlerts(), sig.severity());
                                if (!muted && legacyNotifier != null) {
                                    legacyNotifier.notifyAlert(sig);
                                }
                                if (externalDataSourceHub != null) {
                                    externalDataSourceHub.dispatchIndicatorAlertToChannels(sig, freshCutoff, indCfg.getAlerts());
                                }
                            }
                        }
                    }
                }
                for (AlertSignal sig : customTriggered) {
                    boolean muted = WebhookAlertNotifier.isMutedByQuietHours(
                            System.currentTimeMillis(), indCfg.getAlerts(), sig.severity());
                    if (!muted && legacyNotifier != null) {
                        legacyNotifier.notifyAlert(sig);
                    }
                    if (externalDataSourceHub != null) {
                        externalDataSourceHub.dispatchIndicatorAlertToChannels(sig, 0L, indCfg.getAlerts());
                    }
                }
            }
        }

        long elapsed = System.currentTimeMillis() - t0;
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("refreshed", true);
        resp.put("runId", runMeta.runId());
        resp.put("updatedAtUtcMs", System.currentTimeMillis());
        resp.put("symbols", symbols);
        resp.put("aiMode", aiMode);
        resp.put("elapsedMs", elapsed);
        publishEvent("LIVE_REFRESH", Map.of(
                "runId", runMeta.runId(),
                "symbols", symbols,
                "elapsedMs", elapsed,
                "updatedAtUtcMs", resp.get("updatedAtUtcMs")
        ));
        return resp;
    }

    private void executeBacktestTask(BacktestTaskRecord rec, boolean exportFeatures) {
        rec.startedAtUtcMs = System.currentTimeMillis();
        rec.appendLog("任务开始执行: symbols=" + rec.symbols + ", source=" + rec.sourceMode + ", aiMode=" + rec.aiMode);
        rec.status = "RUNNING";
        persistTaskHistory();
        try {
            try (BacktestInputSnapshot snapshot = new BacktestInputSnapshot(outputDir)) {
                AlpharsixEngineConfig engineConfig = loadEngineConfigSafe();
                InstrumentRegistry registry = loadRegistrySafe();
                AiAdvisorConfig aiConfig = loadAiConfigSafe();
                aiConfig.setMode(rec.aiMode);
                aiConfig.setCacheFilePath(outputDir.resolve("ai_cache.jsonl").toString());

                EngineRunMeta runMeta = EngineConfigLoader.createRunMeta(engineConfig, "BACKTEST");
                rec.runId = runMeta.runId();
                rec.configHash = runMeta.configHash();
                BrokerTimeConverter timeConverter = createTimeConverter(engineConfig);
                IndicatorConfig indCfg = loadIndicatorConfigSafe();
                Path newsSource = tickDir.resolve("news_calendar.csv");
                List<CalendarEvent> allNews = Files.isRegularFile(newsSource)
                        ? NewsCalendarCsvReader.load(snapshot.copyRequired(newsSource, "news_calendar.csv"),
                                engineConfig.getNewsBlackoutBeforeSec(), engineConfig.getNewsBlackoutAfterSec())
                        : List.of();
                if (!allNews.isEmpty()) {
                    rec.appendLog("加载财经日历事件 " + allNews.size() + " 条 (news_calendar.csv)");
                }

                List<BatchExperimentRunner.SymbolTask> symbolTasks = new ArrayList<>();
                List<InstrumentSpec> specs = new ArrayList<>();
                for (String sym : rec.symbols) {
                    InstrumentSpec spec = registry.require(sym);
                    specs.add(spec);
                    List<CalendarEvent> symNews = NewsCalendarCsvReader.filterForInstrument(allNews, spec);
                    if ("CSV".equalsIgnoreCase(rec.sourceMode)) {
                        Path csv = findCsvForSymbol(tickDir, sym);
                        if (csv == null) {
                            throw new BizException(ErrorCode.TICK_DATA_MISSING, "未在 " + tickDir + " 找到品种 " + sym + " 的 Tick CSV 文件");
                        }
                        Path frozenCsv = snapshot.copyRequired(csv, sym + "_ticks.csv");
                        for (Timeframe tf : List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1)) {
                            String warmupName = sym + "_" + tf.name() + ".csv";
                            Path warmupSource = warmupDir.resolve(warmupName);
                            if (Files.isRegularFile(warmupSource)) snapshot.copyRequired(warmupSource, warmupName);
                        }
                        List<Bar> warmupBars = runArchiveService.loadWarmupBarsForSymbol(sym, timeConverter, snapshot.directory());
                        rec.appendLog("加载 MT5 CSV: " + csv.getFileName() + (warmupBars.isEmpty() ? "" : " (预热Bar=" + warmupBars.size() + ")"));
                        symbolTasks.add(new BatchExperimentRunner.SymbolTask(
                                spec,
                                () -> new Mt5CsvTickFeed(frozenCsv, spec, timeConverter, engineConfig.getMarketGapResetSec()),
                                warmupBars,
                                symNews
                        ));
                    } else {
                        List<Bar> seedBars = SyntheticTickFeed.generateWarmupBars(spec);
                        symbolTasks.add(new BatchExperimentRunner.SymbolTask(
                                spec,
                                () -> SyntheticTickFeed.defaultDemo(spec, rec.demoHours),
                                seedBars,
                                symNews
                        ));
                    }
                }

                rec.appendLog("启动全 8 周期并行引擎 (threads=" + rec.threads + ")...");
                Path runArchiveDir = outputDir.resolve("runs").resolve(runMeta.runId());
                Files.createDirectories(runArchiveDir);

                try (HybridAiAlpharsixAdvisor aiAdvisor = "off".equalsIgnoreCase(aiConfig.getMode())
                        ? null : new HybridAiAlpharsixAdvisor(aiConfig)) {
                    List<SymbolBacktestPipeline.SymbolRunResult> results =
                            BatchExperimentRunner.runMultiSymbol(runMeta, engineConfig, indCfg, List.of(), symbolTasks, aiAdvisor, rec.threads, 300);

                    rec.inputFingerprint = snapshot.writeManifest(runArchiveDir, Map.of(
                            "engineVersion", runMeta.engineVersion(),
                            "engineConfigHash", runMeta.configHash(),
                            "indicatorConfig", indCfg,
                            "instruments", specs,
                            "sourceMode", rec.sourceMode,
                            "demoHours", rec.demoHours,
                            "threads", rec.threads,
                            "exportFeatures", exportFeatures,
                            "aiMode", aiConfig.getMode()
                    ));
                    writeOutputs(runArchiveDir, runMeta, results, timeConverter, aiConfig.getMode(), exportFeatures);
                    rec.appendLog("全部 " + results.size() + " 个品种报告与前端 JSON 已归档，未切换当前看板批次。");
                }

            }

            rec.finishedAtUtcMs = System.currentTimeMillis();
            rec.status = "COMPLETED";
            publishEvent("TASK_UPDATE", Map.of(
                    "taskId", rec.taskId, "status", rec.status, "runId", rec.runId == null ? "" : rec.runId
            ));
        } catch (Exception e) {
            rec.errorMessage = e.getMessage();
            rec.finishedAtUtcMs = System.currentTimeMillis();
            rec.appendLog("任务失败: " + e.getMessage());
            rec.status = "FAILED";
            log.error("Backtest task {} failed", rec.taskId, e);
            publishEvent("TASK_UPDATE", Map.of(
                    "taskId", rec.taskId, "status", rec.status, "error", rec.errorMessage == null ? "" : rec.errorMessage
            ));
        } finally {
            persistTaskHistory();
        }
    }

    public List<Bar> loadWarmupBarsForSymbol(String symbol, BrokerTimeConverter conv) throws IOException {
        return runArchiveService.loadWarmupBarsForSymbol(symbol, conv);
    }

    public void promoteRunToActive(Path srcRunDir) throws IOException {
        runArchiveService.promoteRunToActive(srcRunDir);
    }

    private void writeOutputs(
            Path targetDir,
            EngineRunMeta runMeta,
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            BrokerTimeConverter timeConverter,
            String aiMode,
            boolean exportFeatures
    ) throws IOException {
        runArchiveService.writeOutputs(targetDir, runMeta, results, timeConverter, aiMode, exportFeatures);
    }

    private BrokerTimeConverter createTimeConverter(AlpharsixEngineConfig engineConfig) {
        return new BrokerTimeConverter(
                engineConfig.getBrokerTimeZoneMode(),
                engineConfig.getBrokerFixedOffsetHours(),
                engineConfig.getBrokerCustomZoneId()
        );
    }

    private List<CalendarEvent> loadNewsCalendar(AlpharsixEngineConfig engineConfig) throws IOException {
        Path newsCsv = tickDir.resolve("news_calendar.csv");
        return Files.exists(newsCsv)
                ? NewsCalendarCsvReader.load(newsCsv, engineConfig.getNewsBlackoutBeforeSec(), engineConfig.getNewsBlackoutAfterSec())
                : List.of();
    }

    private void trimInMemoryTasks() {
        int terminalCount = 0;
        var newestFirst = tasks.reversed().values().iterator();
        while (newestFirst.hasNext()) {
            var task = newestFirst.next();
            if (task.isTerminal() && ++terminalCount > MAX_TASK_HISTORY) {
                newestFirst.remove();
            }
        }
    }

    private synchronized void persistTaskHistory() {
        try {
            trimInMemoryTasks();
            var snapshot = List.copyOf(tasks.values());
            Path histFile = outputDir.resolve("tasks_history.json");
            SafePathUtils.writeStringAtomic(histFile, JsonYamlUtils.jsonMapper().writeValueAsString(snapshot));
        } catch (IOException e) {
            log.warn("Failed to persist tasks_history.json: {}", e.getMessage());
        }
    }

    private synchronized void loadTaskHistory() {
        Path histFile = outputDir.resolve("tasks_history.json");
        if (!Files.exists(histFile)) return;
        try {
            List<BacktestTaskRecord> loaded =
                    JsonYamlUtils.jsonMapper().readValue(histFile.toFile(), new TypeReference<>() {});
            for (BacktestTaskRecord r : loaded) {
                if ("RUNNING".equals(r.status) || "QUEUED".equals(r.status)) {
                    r.status = "INTERRUPTED";
                    r.appendLog("容器重启导致上次未完成任务中断");
                }
                tasks.put(r.taskId, r);
            }
            trimInMemoryTasks();
        } catch (Exception e) {
            log.warn("Failed to load tasks_history.json: {}", e.getMessage());
        }
    }

    private void bootstrapExistingRunArchiveIfNeeded() {
        runArchiveService.bootstrapExistingRunArchiveIfNeeded();
    }

    private Map<String, Object> buildRedisStatus() {
        if (hotStateStore instanceof RedisHotStateStore redisStore) {
            return redisStore.describeStatus();
        }
        Map<String, Object> disabled = new LinkedHashMap<>();
        disabled.put("enabled", false);
        disabled.put("backend", hotStateStore.backendName());
        disabled.put("connected", false);
        disabled.put("fallbackMode", "LOCAL_CAFFEINE_AND_FILE");
        return disabled;
    }

    private void mirrorLiveSnapshotsToHotStore(Map<String, MultiTimeframeSnapshot> latestBySym, String fingerprint) {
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
                                               Path inputTicks, Path inputWarmup) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(engineConfigHash).append('|').append(aiMode).append('|')
                .append(inputTicks).append('|').append(inputWarmup).append('|');
        appendFileSig(sb, indicatorConfigPath);
        appendFileSig(sb, instrumentsPath);
        appendFileSig(sb, tickDir.resolve("news_calendar.csv"));
        for (String sym : symbols) {
            sb.append(sym).append(':');
            appendFileSig(sb, findCsvForSymbol(inputTicks, sym));
            for (Timeframe tf : List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1)) {
                appendFileSig(sb, inputWarmup.resolve(sym + "_" + tf.name() + ".csv"));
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
        return configLoaderService.loadIndicatorConfigSafe();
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

    public record DiagnoseRequest(
            @NotBlank(message = "symbol 不能为空") String symbol,
            @NotBlank(message = "timeframe 不能为空") String timeframe,
            long utcTimestampMs,
            String alpharsix,
            String direction,
            double confidence,
            double closePrice,
            double spreadPips,
            double atrRatio,
            double volPercentile,
            double efficiencyRatio,
            double rangePosition,
            Double adx,
            Double choppinessIndex,
            double extraScore,
            boolean executionHaltActive,
            int intradayAlignmentScore,
            int macroAlignmentScore,
            int overallAlignmentScore
    ) {}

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

        private boolean isTerminal() {
            return "COMPLETED".equals(status) || "FAILED".equals(status) || "INTERRUPTED".equals(status);
        }

        public void appendLog(String msg) {
            logs.add("[" + Instant.now().toString().substring(11, 19) + " UTC] " + msg);
        }
    }
}
