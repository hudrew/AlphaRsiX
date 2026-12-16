package com.quant.alpharsix.backtest;

import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.HistoricalBarCsvReader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.Mt5CsvTickFeed;
import com.quant.alpharsix.backtest.loader.NewsCalendarCsvReader;
import com.quant.alpharsix.backtest.loader.SyntheticTickFeed;
import com.quant.alpharsix.backtest.report.DashboardDataExporter;
import com.quant.alpharsix.backtest.report.JdbcPersistenceExporter;
import com.quant.alpharsix.backtest.report.MarkdownReportWriter;
import com.quant.alpharsix.backtest.report.MultiSymbolSummaryWriter;
import com.quant.alpharsix.backtest.report.TimelineCsvExporter;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.spi.MarketDataFeed;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Main CLI entrypoint for Market Alpharsix Engine Offline Evaluation Lab.
 * Supports:
 *   --config <path>              (default config/alpharsix-engine-default.yaml)
 *   --instruments <path>         (default config/instruments.yaml)
 *   --ai-config <path>           (default config/ai-advisor-default.yaml)
 *   --ai-mode <off|mock|cache-only|live>
 *   --symbol <SYMBOL>            (single symbol mode)
 *   --tick-csv <path>            (single symbol CSV)
 *   --tick-dir <dir>             (multi-symbol directory)
 *   --warmup-bars-dir <dir>      (optional historical bars dir for H4/D1 warmup)
 *   --news-csv <path>            (optional economic calendar CSV)
 *   --output <dir>               (default output)
 *   --threads <N>                (default 2)
 *   --export-features            (also emit feature_snapshots.csv)
 *   --batch-config-dir <dir>     (parameter grid sweep -> batch_comparison.csv)
 *   --demo-synthetic             (generate realistic multi-symbol demo dataset for XAUUSD,EURUSD,USDJPY,GBPJPY)
 *   --demo-hours <H>             (default 72 hours for synthetic demo)
 *   --db-url <jdbc:postgresql:...> (optional archive in the migrated control-plane database)
 */
public final class BacktestRunner {
    private static final Logger log = LoggerFactory.getLogger(BacktestRunner.class);

    public static void main(String[] args) throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Map<String, String> cli = parseArgs(args);

        Path configPath = Path.of(cli.getOrDefault("config", "config/alpharsix-engine-default.yaml"));
        Path instrumentsPath = Path.of(cli.getOrDefault("instruments", "config/instruments.yaml"));
        Path aiConfigPath = Path.of(cli.getOrDefault("ai-config", "config/ai-advisor-default.yaml"));
        Path outputDir = Path.of(cli.getOrDefault("output", "output"));

        int threads = Integer.parseInt(cli.getOrDefault("threads", "2"));
        boolean exportFeatures = cli.containsKey("export-features");
        boolean demoSynthetic = cli.containsKey("demo-synthetic");
        int demoHours = Integer.parseInt(cli.getOrDefault("demo-hours", "72"));

        AlpharsixEngineConfig engineConfig = Files.exists(configPath)
                ? EngineConfigLoader.loadYaml(configPath)
                : AlpharsixEngineConfig.defaults();
        InstrumentRegistry registry = Files.exists(instrumentsPath)
                ? InstrumentRegistry.loadYaml(instrumentsPath)
                : InstrumentRegistry.builtInDefaults();
        AiAdvisorConfig aiConfig = Files.exists(aiConfigPath)
                ? AiAdvisorConfig.loadYaml(aiConfigPath)
                : AiAdvisorConfig.defaults();

        if (cli.containsKey("ai-mode")) {
            aiConfig.setMode(cli.get("ai-mode"));
        }
        aiConfig.setCacheFilePath(outputDir.resolve("ai_cache.jsonl").toString());

        EngineRunMeta runMeta = EngineConfigLoader.createRunMeta(engineConfig, "BACKTEST");
        BrokerTimeConverter timeConverter = new BrokerTimeConverter(
                engineConfig.getBrokerTimeZoneMode(),
                engineConfig.getBrokerFixedOffsetHours(),
                engineConfig.getBrokerCustomZoneId()
        );

        List<CalendarEvent> allNews = cli.containsKey("news-csv")
                ? NewsCalendarCsvReader.load(Path.of(cli.get("news-csv")),
                engineConfig.getNewsBlackoutBeforeSec(), engineConfig.getNewsBlackoutAfterSec())
                : List.of();
        Path warmupDir = cli.containsKey("warmup-bars-dir") ? Path.of(cli.get("warmup-bars-dir")) : null;
        var quoteDigests = cli.containsKey("db-url") && !cli.containsKey("batch-config-dir")
                ? new HashMap<String, Supplier<String>>() : null;

        List<BatchExperimentRunner.SymbolTask> tasks = resolveTasks(
                cli, registry, timeConverter, engineConfig, warmupDir, allNews, demoSynthetic, demoHours, quoteDigests
        );

        if (tasks.isEmpty()) {
            log.warn("No tick CSV files found. Pass --tick-csv, --tick-dir, or --demo-synthetic to run.");
            return;
        }

        log.info("Starting Market Alpharsix Lab runId={} symbols={} aiMode={} threads={}",
                runMeta.runId(),
                tasks.stream().map(t -> t.spec().symbol()).toList(),
                aiConfig.getMode(),
                threads);

        try (HybridAiAlpharsixAdvisor aiAdvisor = "off".equalsIgnoreCase(aiConfig.getMode())
                ? null : new HybridAiAlpharsixAdvisor(aiConfig)) {

            if (cli.containsKey("batch-config-dir")) {
                Path batchDir = Path.of(cli.get("batch-config-dir"));
                BatchExperimentRunner.runBatchConfigGrid(
                        batchDir, outputDir.resolve("batch_comparison.csv"), tasks, aiAdvisor, threads);
                log.info("Batch comparison written to {}", outputDir.resolve("batch_comparison.csv"));
                return;
            }

            List<SymbolBacktestPipeline.SymbolRunResult> results =
                    BatchExperimentRunner.runMultiSymbol(runMeta, engineConfig, tasks, aiAdvisor, threads, 300);

            Files.createDirectories(outputDir);
            for (SymbolBacktestPipeline.SymbolRunResult res : results) {
                String sym = res.spec().symbol();
                Path symOut = outputDir.resolve(sym);
                MarkdownReportWriter.writeSymbolReport(symOut.resolve("evaluation_report.md"), runMeta, res, aiConfig.getMode());
                TimelineCsvExporter.writeTimeline(symOut.resolve("alpharsix_timeline.csv"), res.events(), timeConverter);
                if (exportFeatures) {
                    TimelineCsvExporter.writeFeatureSnapshots(symOut.resolve("feature_snapshots.csv"), res);
                }
            }
            MultiSymbolSummaryWriter.writeSummary(outputDir.resolve("multi_symbol_summary.md"), runMeta, results, aiConfig.getMode());
            DashboardDataExporter.exportAll(outputDir.resolve("dashboard_data"), runMeta, results, aiConfig.getMode());

            if (quoteDigests != null) {
                var inputs = new HashMap<String, JdbcPersistenceExporter.ArchiveInput>();
                for (var task : tasks) {
                    String symbol = task.spec().symbol();
                    inputs.put(symbol, JdbcPersistenceExporter.ArchiveInput.of(
                            demoSynthetic ? "SYNTHETIC" : "CSV",
                            quoteDigests.get(symbol).get(), task.warmupBars(), task.symbolNews()));
                }
                JdbcPersistenceExporter.persistAll(
                        cli.get("db-url"),
                        cli.getOrDefault("db-user", "quant"),
                        cli.getOrDefault("db-password", "quant_pass"),
                        runMeta,
                        results, inputs
                );
            }

            log.info("Completed runId={}. Reports & dashboard_data exported to {}", runMeta.runId(), outputDir.toAbsolutePath());
        }
    }

    private static List<BatchExperimentRunner.SymbolTask> resolveTasks(
            Map<String, String> cli,
            InstrumentRegistry registry,
            BrokerTimeConverter timeConverter,
            AlpharsixEngineConfig cfg,
            Path warmupDir,
            List<CalendarEvent> allNews,
            boolean demoSynthetic,
            int demoHours,
            Map<String, Supplier<String>> quoteDigests
    ) throws IOException {
        List<BatchExperimentRunner.SymbolTask> tasks = new ArrayList<>();

        if (demoSynthetic) {
            List<String> demoSymbols = cli.containsKey("symbol")
                    ? List.of(cli.get("symbol").split(","))
                    : List.of("XAUUSD", "EURUSD", "USDJPY", "GBPJPY");
            for (String raw : demoSymbols) {
                String sym = raw.trim().toUpperCase(Locale.ROOT);
                InstrumentSpec spec = registry.require(sym);
                List<Bar> seedBars = SyntheticTickFeed.generateWarmupBars(spec);
                if (quoteDigests != null) {
                    registerQuoteDigest(quoteDigests, sym,
                            () -> CryptoHashUtils.sha256Hex("synthetic-demo-v1|" + sym + "|" + demoHours));
                }
                tasks.add(new BatchExperimentRunner.SymbolTask(
                        spec,
                        () -> SyntheticTickFeed.defaultDemo(spec, demoHours),
                        seedBars,
                        NewsCalendarCsvReader.filterForInstrument(allNews, spec)
                ));
            }
            return tasks;
        }

        if (cli.containsKey("tick-csv")) {
            Path csv = Path.of(cli.get("tick-csv"));
            String sym = cli.getOrDefault("symbol", inferSymbolFromFilename(csv.getFileName().toString()));
            InstrumentSpec spec = registry.require(sym);
            tasks.add(csvTask(csv, spec, timeConverter, cfg, warmupDir, allNews, quoteDigests));
            return tasks;
        }

        if (cli.containsKey("tick-dir")) {
            Path tickDir = Path.of(cli.get("tick-dir"));
            if (Files.isDirectory(tickDir)) {
                List<Path> csvs;
                try (Stream<Path> s = Files.list(tickDir)) {
                    csvs = s.filter(p -> {
                        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return n.endsWith(".csv") || n.endsWith(".tsv") || n.endsWith(".txt");
                    }).sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
                }
                for (Path csv : csvs) {
                    String sym = inferSymbolFromFilename(csv.getFileName().toString());
                    InstrumentSpec spec = registry.find(sym);
                    if (spec == null) {
                        log.warn("Skipping tick CSV {} (unknown symbol '{}')", csv.getFileName(), sym);
                        continue;
                    }
                    tasks.add(csvTask(csv, spec, timeConverter, cfg, warmupDir, allNews, quoteDigests));
                }
            }
        }
        return tasks;
    }

    private static BatchExperimentRunner.SymbolTask csvTask(
            Path csv, InstrumentSpec spec, BrokerTimeConverter converter, AlpharsixEngineConfig config,
            Path warmupDir, List<CalendarEvent> news, Map<String, Supplier<String>> quoteDigests
    ) throws IOException {
        Supplier<MarketDataFeed> feed =
                () -> new Mt5CsvTickFeed(csv, spec, converter, config.getMarketGapResetSec());
        if (quoteDigests != null) {
            var tracked = new Mt5CsvTickFeed(csv, spec, converter, config.getMarketGapResetSec(), true);
            registerQuoteDigest(quoteDigests, spec.symbol(), tracked::contentSha256);
            feed = () -> tracked;
        }
        return new BatchExperimentRunner.SymbolTask(spec, feed, loadWarmupBars(warmupDir, spec.symbol(), converter),
                NewsCalendarCsvReader.filterForInstrument(news, spec));
    }

    private static void registerQuoteDigest(Map<String, Supplier<String>> digests, String symbol, Supplier<String> sha) {
        if (digests.putIfAbsent(symbol, sha) != null) {
            throw new IllegalArgumentException("Database archive requires one quote input per symbol: " + symbol);
        }
    }

    private static List<Bar> loadWarmupBars(Path warmupDir, String symbol, BrokerTimeConverter conv) throws IOException {
        if (warmupDir == null || !Files.isDirectory(warmupDir)) return List.of();
        List<Bar> all = new ArrayList<>();
        for (Timeframe tf : List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1)) {
            Path candidate = warmupDir.resolve(symbol + "_" + tf.name() + ".csv");
            if (Files.exists(candidate)) {
                all.addAll(HistoricalBarCsvReader.readBars(candidate, symbol, tf, conv));
            }
        }
        return all;
    }

    private static String inferSymbolFromFilename(String filename) {
        String base = filename.toUpperCase(Locale.ROOT);
        int dot = base.indexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        int sep = base.indexOf('_');
        if (sep > 0) base = base.substring(0, sep);
        int dash = base.indexOf('-');
        if (dash > 0) base = base.substring(0, dash);
        return base.trim();
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--")) {
                String key = a.substring(2);
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    map.put(key, args[++i]);
                } else {
                    map.put(key, "true");
                }
            }
        }
        return map;
    }
}
