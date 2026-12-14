package com.quant.alpharsix.backtest;

import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.spi.AlertNotifier;
import com.quant.alpharsix.common.spi.MarketDataFeed;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Supports multi-symbol parallel execution (--threads) with deterministic result ordering
 * and parameter-grid batch experiments (--batch-config-dir -> batch_comparison.csv).
 */
public final class BatchExperimentRunner {
    private static final Logger log = LoggerFactory.getLogger(BatchExperimentRunner.class);

    private BatchExperimentRunner() {}

    public record SymbolTask(
            InstrumentSpec spec,
            Supplier<MarketDataFeed> feedSupplier,
            List<Bar> warmupBars,
            List<CalendarEvent> symbolNews
    ) {}

    public static List<SymbolBacktestPipeline.SymbolRunResult> runMultiSymbol(
            EngineRunMeta runMeta,
            AlpharsixEngineConfig config,
            List<SymbolTask> tasks,
            HybridAiAlpharsixAdvisor aiAdvisor,
            int threads,
            int matrixSampleIntervalSec
    ) {
        return runMultiSymbol(runMeta, config, IndicatorConfig.defaults(), List.of(),
                tasks, aiAdvisor, threads, matrixSampleIntervalSec);
    }

    public static List<SymbolBacktestPipeline.SymbolRunResult> runMultiSymbol(
            EngineRunMeta runMeta,
            AlpharsixEngineConfig config,
            IndicatorConfig indicatorConfig,
            List<AlertNotifier> alertNotifiers,
            List<SymbolTask> tasks,
            HybridAiAlpharsixAdvisor aiAdvisor,
            int threads,
            int matrixSampleIntervalSec
    ) {
        int poolSize = Math.max(1, Math.min(threads, Math.max(1, tasks.size())));
        if (poolSize == 1) {
            List<SymbolBacktestPipeline.SymbolRunResult> results = new ArrayList<>(tasks.size());
            for (SymbolTask t : tasks) {
                log.info("Running symbol pipeline [{}]...", t.spec().symbol());
                try (MarketDataFeed feed = t.feedSupplier().get()) {
                    results.add(SymbolBacktestPipeline.run(
                            runMeta, t.spec(), config, indicatorConfig, alertNotifiers,
                            feed, t.warmupBars(), t.symbolNews(), aiAdvisor, matrixSampleIntervalSec));
                }
            }
            return results;
        }

        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        try {
            List<Future<SymbolBacktestPipeline.SymbolRunResult>> futures = new ArrayList<>(tasks.size());
            for (SymbolTask t : tasks) {
                Callable<SymbolBacktestPipeline.SymbolRunResult> job = () -> {
                    log.info("Running symbol pipeline [{}] on worker thread...", t.spec().symbol());
                    try (MarketDataFeed feed = t.feedSupplier().get()) {
                        return SymbolBacktestPipeline.run(
                                runMeta, t.spec(), config, indicatorConfig, alertNotifiers,
                                feed, t.warmupBars(), t.symbolNews(), aiAdvisor, matrixSampleIntervalSec);
                    }
                };
                futures.add(pool.submit(job));
            }
            List<SymbolBacktestPipeline.SymbolRunResult> results = new ArrayList<>(tasks.size());
            for (Future<SymbolBacktestPipeline.SymbolRunResult> f : futures) {
                results.add(f.get());
            }
            // Deterministic sort order matching original tasks order (already preserved by futures list)
            return results;
        } catch (Exception e) {
            throw new IllegalStateException("Multi-symbol parallel execution failed", e);
        } finally {
            pool.shutdownNow();
        }
    }

    public static void runBatchConfigGrid(
            Path batchConfigDir,
            Path outputFile,
            List<SymbolTask> tasks,
            HybridAiAlpharsixAdvisor aiAdvisor,
            int threads
    ) throws IOException {
        List<Path> configFiles;
        try (Stream<Path> s = Files.list(batchConfigDir)) {
            configFiles = s.filter(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return n.endsWith(".yaml") || n.endsWith(".yml");
            }).sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }
        Files.createDirectories(outputFile.getParent());
        try (BufferedWriter w = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
            w.write("config_file,config_hash,symbol,micro_trend_prec,micro_chop_prec,micro_delta_tc,micro_norm_exp_usd,m15_delta_tc,h1_delta_tc,micro_pass");
            w.newLine();
            for (Path cfgFile : configFiles) {
                AlpharsixEngineConfig cfg = EngineConfigLoader.loadYaml(cfgFile);
                EngineRunMeta meta = EngineConfigLoader.createRunMeta(cfg, "BATCH");
                List<SymbolBacktestPipeline.SymbolRunResult> resList =
                        runMultiSymbol(meta, cfg, tasks, aiAdvisor, threads, 600);
                for (SymbolBacktestPipeline.SymbolRunResult r : resList) {
                    AcceptanceEvaluator.TimeframeEvalResult micro = r.oosResults().get(Timeframe.MICRO);
                    AcceptanceEvaluator.TimeframeEvalResult m15 = r.oosResults().get(Timeframe.M15);
                    AcceptanceEvaluator.TimeframeEvalResult h1 = r.oosResults().get(Timeframe.H1);
                    w.write(String.format(Locale.ROOT,
                            "%s,%s,%s,%.4f,%.4f,%.4f,%.2f,%.4f,%.4f,%s",
                            cfgFile.getFileName(),
                            meta.configHash().substring(0, 12),
                            r.spec().symbol(),
                            micro.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND),
                            micro.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_CHOP),
                            micro.separation().deltaTcAtr(),
                            micro.quantSignalProbe().fixedNormal().netExpectancyUsd(),
                            m15.separation().deltaTcAtr(),
                            h1.separation().deltaTcAtr(),
                            micro.allGatesPassed()));
                    w.newLine();
                }
            }
        }
    }
}
