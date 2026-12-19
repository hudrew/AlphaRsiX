package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.backtest.BatchExperimentRunner;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.Mt5CsvTickFeed;
import com.quant.alpharsix.backtest.loader.NewsCalendarCsvReader;
import com.quant.alpharsix.backtest.loader.SyntheticTickFeed;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext.BacktestTaskRecord;
import com.quant.alpharsix.server.service.AlpharsixPortalContext.TaskSubmitRequest;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * Cohesive service owning async backtest task queue, terminal-history retention (preserving active tasks),
 * disk persistence, restart recovery, and background execution.
 */
@Slf4j
final class BacktestTaskService {

    private static final int MAX_TASK_HISTORY = 100;

    private final AlpharsixPortalContext ctx;
    private final Supplier<ExecutorService> executorSupplier;
    private final Supplier<Path> outputDirSupplier;
    private final LinkedHashMap<String, BacktestTaskRecord> tasks = new LinkedHashMap<>();
    private final ReentrantReadWriteLock stateLock = new ReentrantReadWriteLock();
    private final Object ioLock = new Object();

    BacktestTaskService(
            AlpharsixPortalContext ctx,
            Supplier<ExecutorService> executorSupplier,
            Supplier<Path> outputDirSupplier
    ) {
        this.ctx = ctx;
        this.executorSupplier = executorSupplier;
        this.outputDirSupplier = outputDirSupplier;
    }

    List<BacktestTaskRecord> listTasksNewestFirst() {
        stateLock.readLock().lock();
        try {
            return List.copyOf(tasks.reversed().values());
        } finally {
            stateLock.readLock().unlock();
        }
    }

    BacktestTaskRecord submitBacktestTask(TaskSubmitRequest req) {
        List<String> symbols = (req.symbols() == null || req.symbols().isEmpty())
                ? List.of("XAUUSD", "EURUSD", "USDJPY", "GBPJPY")
                : req.symbols().stream().map(s -> s.trim().toUpperCase(Locale.ROOT)).toList();
        String sourceMode = (req.sourceMode() == null || req.sourceMode().isBlank())
                ? "SYNTHETIC" : req.sourceMode().toUpperCase(Locale.ROOT);
        String aiMode = (req.aiMode() == null || req.aiMode().isBlank())
                ? ctx.loadAiConfigSafe().getMode() : req.aiMode().toLowerCase(Locale.ROOT);
        int demoHours = req.demoHours() <= 0 ? 48 : Math.min(720, req.demoHours());
        int threads = req.threads() <= 0 ? 4 : Math.min(8, req.threads());
        boolean exportFeatures = req.exportFeatures();

        String taskId = "task_" + UUID.randomUUID().toString().substring(0, 8);
        BacktestTaskRecord rec = new BacktestTaskRecord(taskId, symbols, sourceMode, aiMode, demoHours, threads);
        stateLock.writeLock().lock();
        try {
            tasks.put(taskId, rec);
        } finally {
            stateLock.writeLock().unlock();
        }
        persistTaskHistory();

        executorSupplier.get().submit(() -> executeBacktestTask(rec, exportFeatures));
        return rec;
    }

    void loadTaskHistory() {
        Path outputDir = outputDirSupplier.get();
        if (outputDir == null) return;
        Path histFile = outputDir.resolve("tasks_history.json");
        if (!Files.exists(histFile)) return;
        try {
            List<BacktestTaskRecord> loaded;
            synchronized (ioLock) {
                loaded = JsonYamlUtils.jsonMapper().readValue(histFile.toFile(), new TypeReference<>() {});
            }
            stateLock.writeLock().lock();
            try {
                for (BacktestTaskRecord r : loaded) {
                    if ("RUNNING".equals(r.status) || "QUEUED".equals(r.status)) {
                        r.status = "INTERRUPTED";
                        r.appendLog("容器重启导致上次未完成任务中断");
                    }
                    tasks.put(r.taskId, r);
                }
                trimInMemoryTasks();
            } finally {
                stateLock.writeLock().unlock();
            }
        } catch (Exception e) {
            log.warn("Failed to load tasks_history.json: {}", e.getMessage());
        }
    }

    private void executeBacktestTask(BacktestTaskRecord rec, boolean exportFeatures) {
        rec.startedAtUtcMs = System.currentTimeMillis();
        rec.appendLog("任务开始执行: symbols=" + rec.symbols + ", source=" + rec.sourceMode + ", aiMode=" + rec.aiMode);
        rec.status = "RUNNING";
        persistTaskHistory();
        try {
            Path outputDir = outputDirSupplier.get();
            Path tickDir = ctx.getTickDir();
            Path warmupDir = ctx.getWarmupDir();
            try (BacktestInputSnapshot snapshot = new BacktestInputSnapshot(outputDir)) {
                AlpharsixEngineConfig engineConfig = ctx.loadEngineConfigSafe();
                InstrumentRegistry registry = ctx.loadRegistrySafe();
                AiAdvisorConfig aiConfig = ctx.loadAiConfigSafe();
                aiConfig.setMode(rec.aiMode);
                aiConfig.setCacheFilePath(outputDir.resolve("ai_cache.jsonl").toString());

                EngineRunMeta runMeta = EngineConfigLoader.createRunMeta(engineConfig, "BACKTEST");
                rec.runId = runMeta.runId();
                rec.configHash = runMeta.configHash();
                BrokerTimeConverter timeConverter = ctx.createTimeConverter(engineConfig);
                IndicatorConfig indCfg = ctx.loadIndicatorConfigSafe();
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
                        Path csv = AlpharsixPortalContext.findCsvForSymbol(tickDir, sym);
                        if (csv == null) {
                            throw new BizException(ErrorCode.TICK_DATA_MISSING, "未在 " + tickDir + " 找到品种 " + sym + " 的 Tick CSV 文件");
                        }
                        Path frozenCsv = snapshot.copyRequired(csv, sym + "_ticks.csv");
                        for (Timeframe tf : List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1)) {
                            String warmupName = sym + "_" + tf.name() + ".csv";
                            Path warmupSource = warmupDir.resolve(warmupName);
                            if (Files.isRegularFile(warmupSource)) snapshot.copyRequired(warmupSource, warmupName);
                        }
                        List<Bar> warmupBars = ctx.loadWarmupBarsForSymbol(sym, timeConverter, snapshot.directory());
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
                    ctx.writeOutputs(runArchiveDir, runMeta, results, timeConverter, aiConfig.getMode(), exportFeatures);
                    rec.appendLog("全部 " + results.size() + " 个品种报告与前端 JSON 已归档，未切换当前看板批次。");
                }

            }

            rec.finishedAtUtcMs = System.currentTimeMillis();
            rec.status = "COMPLETED";
            ctx.publishEvent("TASK_UPDATE", Map.of(
                    "taskId", rec.taskId, "status", rec.status, "runId", rec.runId == null ? "" : rec.runId
            ));
        } catch (Exception e) {
            rec.errorMessage = e.getMessage();
            rec.finishedAtUtcMs = System.currentTimeMillis();
            rec.appendLog("任务失败: " + e.getMessage());
            rec.status = "FAILED";
            log.error("Backtest task {} failed", rec.taskId, e);
            ctx.publishEvent("TASK_UPDATE", Map.of(
                    "taskId", rec.taskId, "status", rec.status, "error", rec.errorMessage == null ? "" : rec.errorMessage
            ));
        } finally {
            persistTaskHistory();
        }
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

    private void persistTaskHistory() {
        Path outputDir = outputDirSupplier.get();
        if (outputDir == null) return;
        synchronized (ioLock) {
            List<BacktestTaskRecord> snapshot;
            stateLock.writeLock().lock();
            try {
                trimInMemoryTasks();
                snapshot = List.copyOf(tasks.values());
            } finally {
                stateLock.writeLock().unlock();
            }
            try {
                Path histFile = outputDir.resolve("tasks_history.json");
                SafePathUtils.writeStringAtomic(histFile, JsonYamlUtils.jsonMapper().writeValueAsString(snapshot));
            } catch (IOException e) {
                log.warn("Failed to persist tasks_history.json: {}", e.getMessage());
            }
        }
    }
}
