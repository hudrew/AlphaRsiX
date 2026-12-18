package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.HistoricalBarCsvReader;
import com.quant.alpharsix.backtest.report.DashboardDataExporter;
import com.quant.alpharsix.backtest.report.MarkdownReportWriter;
import com.quant.alpharsix.backtest.report.MultiSymbolSummaryWriter;
import com.quant.alpharsix.backtest.report.TimelineCsvExporter;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Manages run output archiving, bind-mount-safe atomic promotion to active dashboard_data,
 * CSV data directory scanning, and historical warmup bar loading.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RunArchiveService {

    private final AlpharsixServerProperties properties;
    private final ReentrantLock activeOutputLock = new ReentrantLock();

    public void writeOutputs(
            Path targetDir,
            EngineRunMeta runMeta,
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            BrokerTimeConverter timeConverter,
            String aiMode,
            boolean exportFeatures
    ) throws IOException {
        Files.createDirectories(targetDir);
        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            Path symOut = targetDir.resolve(res.spec().symbol());
            MarkdownReportWriter.writeSymbolReport(symOut.resolve("evaluation_report.md"), runMeta, res, aiMode);
            TimelineCsvExporter.writeTimeline(symOut.resolve("alpharsix_timeline.csv"), res.events(), timeConverter);
            if (exportFeatures) {
                TimelineCsvExporter.writeFeatureSnapshots(symOut.resolve("feature_snapshots.csv"), res);
            }
        }
        MultiSymbolSummaryWriter.writeSummary(targetDir.resolve("multi_symbol_summary.md"), runMeta, results, aiMode);
        DashboardDataExporter.exportAll(targetDir.resolve("dashboard_data"), runMeta, results, aiMode);
    }

    public void promoteRunToActive(Path srcRunDir) throws IOException {
        Path outputDir = properties.resolveOutputDir();
        activeOutputLock.lock();
        try {
            Path srcDash = srcRunDir.resolve("dashboard_data");
            Path activeDash = outputDir.resolve("dashboard_data");
            Files.createDirectories(activeDash);

            Set<String> expectedTopEntries = new HashSet<>();
            try (Stream<Path> s = Files.list(srcDash)) {
                for (Path p : s.toList()) {
                    String name = p.getFileName().toString();
                    expectedTopEntries.add(name);
                    if ("manifest.json".equals(name)) continue;
                    Path dst = activeDash.resolve(name);
                    if (Files.isDirectory(p)) {
                        syncDirectoryInPlace(p, dst);
                    } else {
                        SafePathUtils.copyFileAtomic(p, dst);
                    }
                }
            }
            Path srcManifest = srcDash.resolve("manifest.json");
            if (Files.exists(srcManifest)) {
                SafePathUtils.copyFileAtomic(srcManifest, activeDash.resolve("manifest.json"));
            }
            try (Stream<Path> s = Files.list(activeDash)) {
                for (Path existing : s.toList()) {
                    String name = existing.getFileName().toString();
                    if (!expectedTopEntries.contains(name) && !name.startsWith(".")) {
                        SafePathUtils.deleteDirectoryRecursive(existing);
                    }
                }
            }

            Path srcSummary = srcRunDir.resolve("multi_symbol_summary.md");
            if (Files.exists(srcSummary)) {
                SafePathUtils.copyFileAtomic(srcSummary, outputDir.resolve("multi_symbol_summary.md"));
            }
            try (Stream<Path> s = Files.list(srcRunDir)) {
                for (Path p : s.toList()) {
                    String name = p.getFileName().toString();
                    if (Files.isDirectory(p) && !"dashboard_data".equals(name)) {
                        syncDirectoryInPlace(p, outputDir.resolve(name));
                    }
                }
            }
        } finally {
            activeOutputLock.unlock();
        }
    }

    public void bootstrapExistingRunArchiveIfNeeded() {
        Path outputDir = properties.resolveOutputDir();
        try {
            Path activeManifestPath = outputDir.resolve("dashboard_data/manifest.json");
            if (!Files.exists(activeManifestPath)) return;
            Map<String, Object> m = readManifestSafe(activeManifestPath);
            if (m == null || m.get("runId") == null) return;
            String runId = SafePathUtils.sanitizeSegment(String.valueOf(m.get("runId")));
            Path archiveDir = outputDir.resolve("runs").resolve(runId);
            if (!Files.exists(archiveDir)) {
                Files.createDirectories(archiveDir);
                SafePathUtils.copyDirectoryRecursive(outputDir.resolve("dashboard_data"), archiveDir.resolve("dashboard_data"));
                if (Files.exists(outputDir.resolve("multi_symbol_summary.md"))) {
                    Files.copy(outputDir.resolve("multi_symbol_summary.md"), archiveDir.resolve("multi_symbol_summary.md"));
                }
                if (m.get("symbols") instanceof List<?> syms) {
                    for (Object o : syms) {
                        if (o instanceof Map<?, ?> sm && sm.get("symbol") != null) {
                            String sym = SafePathUtils.sanitizeSegment(String.valueOf(sm.get("symbol")));
                            Path srcSym = outputDir.resolve(sym);
                            if (Files.isDirectory(srcSym)) {
                                SafePathUtils.copyDirectoryRecursive(srcSym, archiveDir.resolve(sym));
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Could not bootstrap existing run archive: {}", e.getMessage());
        }
    }

    public List<Bar> loadWarmupBarsForSymbol(String symbol, BrokerTimeConverter conv) throws IOException {
        return loadWarmupBarsForSymbol(symbol, conv, properties.resolveWarmupDir());
    }

    List<Bar> loadWarmupBarsForSymbol(String symbol, BrokerTimeConverter conv, Path warmupDir) throws IOException {
        return loadWarmupBarsForSymbol(symbol, conv, warmupDir, Set.of("H1", "H4", "D1"));
    }

    List<Bar> loadWarmupBarsForSymbol(String symbol, BrokerTimeConverter conv, Path warmupDir,
                                     Set<String> frames) throws IOException {
        if (warmupDir == null || !Files.isDirectory(warmupDir)) return List.of();
        List<Bar> all = new ArrayList<>();
        for (Timeframe tf : List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1)) {
            if (!frames.contains(tf.name())) continue;
            Path candidate = warmupDir.resolve(symbol + "_" + tf.name() + ".csv");
            if (Files.exists(candidate)) {
                all.addAll(HistoricalBarCsvReader.readBars(candidate, symbol, tf, conv));
            }
        }
        return all;
    }

    public List<Map<String, Object>> scanDataDirectory(Path dir) throws IOException {
        List<Map<String, Object>> items = new ArrayList<>();
        if (dir == null || !Files.isDirectory(dir)) return items;
        try (Stream<Path> s = Files.list(dir)) {
            List<Path> files = s.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path f : files) {
                String name = f.getFileName().toString();
                items.add(Map.of(
                        "name", name,
                        "sizeBytes", Files.size(f),
                        "lastModifiedUtc", Files.getLastModifiedTime(f).toInstant().toString(),
                        "inferredSymbol", inferSymbol(name)
                ));
            }
        }
        return items;
    }

    public Map<String, Object> readManifestSafe(Path manifestPath) {
        try {
            return JsonYamlUtils.readJsonMap(manifestPath);
        } catch (IOException e) {
            return null;
        }
    }

    public static Path findCsvForSymbol(Path dir, String symbol) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) return null;
        String upper = symbol.toUpperCase(Locale.ROOT);
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toUpperCase(Locale.ROOT).startsWith(upper))
                    .findFirst().orElse(null);
        }
    }

    public static String inferSymbol(String name) {
        String s = name.toUpperCase(Locale.ROOT);
        int dot = s.indexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        int us = s.indexOf('_');
        if (us > 0) s = s.substring(0, us);
        return s;
    }

    private void syncDirectoryInPlace(Path srcDir, Path dstDir) throws IOException {
        Files.createDirectories(dstDir);
        Set<String> expected = new HashSet<>();
        try (Stream<Path> s = Files.list(srcDir)) {
            for (Path p : s.toList()) {
                String name = p.getFileName().toString();
                expected.add(name);
                Path dst = dstDir.resolve(name);
                if (Files.isDirectory(p)) {
                    syncDirectoryInPlace(p, dst);
                } else {
                    SafePathUtils.copyFileAtomic(p, dst);
                }
            }
        }
        try (Stream<Path> s = Files.list(dstDir)) {
            for (Path existing : s.toList()) {
                String name = existing.getFileName().toString();
                if (!expected.contains(name) && !name.startsWith(".")) {
                    SafePathUtils.deleteDirectoryRecursive(existing);
                }
            }
        }
    }
}
