package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.service.Mt5BacktestAiService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Archive repository and lifecycle manager extracted from {@link Mt5BacktestService}
 * (Architecture Refactoring Plan P1-B).
 *
 * <p>Owns per-archive atomic file I/O, index loading/persistence, deduplication, auto-archive
 * retention pruning, starred delete protection, trade pagination, scenario analytics reads,
 * and archive ZIP export while sharing {@link Mt5BacktestService}'s single {@code stateLock}.</p>
 */
final class Mt5BacktestArchiveStore {

    private static final Logger log = LoggerFactory.getLogger(Mt5BacktestArchiveStore.class);
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.prettyJson();

    static final class ArchiveRequest {
        String name = "";
        String versionTag = "";
        String eaName = "";
        String eaPath = "";
        String strategyId = "";
        String symbol = "";
        String timeframe = "";
        String fromDate = "";
        String toDate = "";
        String modelingMode = "";
        String archiveMode = "MANUAL";
        String source = "MANUAL_UPLOAD";
        String jobId = "";
        String parentArchiveId = "";
        String notes = "";
        boolean starred = false;
        boolean forceArchive = false;
        List<String> tags = new ArrayList<>();
        String reportText = "";
        String reportFilename = "report.html";
        String setText = "";
        String eaSourceSnippet = "";
    }

    private final Path outputDir;
    private final Path archivesDir;
    private final Path archivesIndexPath;
    private final Mt5BacktestJobFiles jobFiles;
    private final Object stateLock;
    private final Map<String, Mt5BacktestService.ArchiveSummary> archiveIndex;
    private final Supplier<Mt5BacktestService.Mt5BacktestConfig> configSupplier;
    private final BiConsumer<String, Map<String, Object>> broadcaster;
    private final Predicate<String> isJobTracked;
    private final Consumer<String> autoAiReviewTrigger;

    Mt5BacktestArchiveStore(
            Path outputDir,
            Path archivesDir,
            Path archivesIndexPath,
            Mt5BacktestJobFiles jobFiles,
            Object stateLock,
            Map<String, Mt5BacktestService.ArchiveSummary> archiveIndex,
            Supplier<Mt5BacktestService.Mt5BacktestConfig> configSupplier,
            BiConsumer<String, Map<String, Object>> broadcaster,
            Predicate<String> isJobTracked,
            Consumer<String> autoAiReviewTrigger) {
        this.outputDir = outputDir;
        this.archivesDir = archivesDir;
        this.archivesIndexPath = archivesIndexPath;
        this.jobFiles = jobFiles;
        this.stateLock = stateLock;
        this.archiveIndex = archiveIndex;
        this.configSupplier = configSupplier;
        this.broadcaster = broadcaster;
        this.isJobTracked = isJobTracked;
        this.autoAiReviewTrigger = autoAiReviewTrigger;
    }

    Path archivesDir() {
        return archivesDir;
    }

    Path archiveDir(String archiveId) {
        return archivesDir.resolve(archiveId);
    }

    Mt5BacktestService.ArchiveSummary getNullable(String archiveId) {
        return archiveId == null ? null : archiveIndex.get(archiveId);
    }

    Collection<Mt5BacktestService.ArchiveSummary> allSummaries() {
        return archiveIndex.values();
    }

    Mt5BacktestService.ArchiveSummary requireArchive(String archiveId) {
        Mt5BacktestService.ArchiveSummary s = archiveIndex.get(archiveId);
        if (s == null) {
            throw new IllegalArgumentException("MT5 回测存档不存在: " + archiveId);
        }
        return s;
    }

    void loadArchiveIndex() {
        if (!Files.exists(archivesIndexPath)) return;
        try {
            List<Mt5BacktestService.ArchiveSummary> list = JSON.readValue(archivesIndexPath.toFile(), new TypeReference<>() {});
            if (list != null) {
                for (Mt5BacktestService.ArchiveSummary a : list) {
                    if (a != null && a.archiveId != null) {
                        archiveIndex.put(a.archiveId, a);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to load MT5 backtest archive index: {}", ex.getMessage());
        }
    }

    void persistArchiveIndexLocked() {
        try {
            List<Mt5BacktestService.ArchiveSummary> sorted = archiveIndex.values().stream()
                    .sorted(Comparator.comparingLong((Mt5BacktestService.ArchiveSummary a) -> a.createdAtUtcMs).reversed())
                    .toList();
            writeJsonAtomic(archivesIndexPath, sorted);
        } catch (IOException ex) {
            log.warn("Failed to persist MT5 backtest archive index: {}", ex.getMessage());
        }
    }

    void pruneAutoArchivesLocked() {
        Mt5BacktestService.Mt5BacktestConfig cfg = configSupplier.get();
        List<Mt5BacktestService.ArchiveSummary> prunable = archiveIndex.values().stream()
                .filter(a -> "AUTO".equalsIgnoreCase(a.archiveMode) && !a.starred)
                .sorted(Comparator.comparingLong((Mt5BacktestService.ArchiveSummary a) -> a.createdAtUtcMs).reversed())
                .toList();
        long now = System.currentTimeMillis();
        long maxAgeMs = cfg.getAutoArchiveRetentionDays() > 0
                ? cfg.getAutoArchiveRetentionDays() * 86_400_000L : Long.MAX_VALUE;
        int maxCount = Math.max(10, cfg.getMaxAutoArchivesRetained());

        for (int i = 0; i < prunable.size(); i++) {
            Mt5BacktestService.ArchiveSummary a = prunable.get(i);
            boolean tooMany = i >= maxCount;
            boolean expired = cfg.getAutoArchiveRetentionDays() > 0 && (now - a.createdAtUtcMs) > maxAgeMs;
            if (tooMany || expired) {
                archiveIndex.remove(a.archiveId);
                deleteDirectoryQuietly(archivesDir.resolve(a.archiveId));
                removeUnreferencedJobFiles(a.jobId);
            }
        }
    }

    void syncSummaryIntoMetaFile(Mt5BacktestService.ArchiveSummary summary) throws IOException {
        Path metaFile = archivesDir.resolve(summary.archiveId).resolve("meta.json");
        if (Files.exists(metaFile)) {
            Map<String, Object> meta = new LinkedHashMap<>(readJsonMap(metaFile));
            meta.put("summary", summary);
            writeJsonAtomic(metaFile, meta);
        }
    }

    Map<String, Object> ingestAndStoreArchive(ArchiveRequest req) throws IOException {
        Mt5BacktestService.Mt5BacktestConfig cfg = configSupplier.get();
        String contentHash = Mt5BacktestAiService.sha256(req.reportText + "|" + (req.setText == null ? "" : req.setText));

        if ("AUTO".equalsIgnoreCase(req.archiveMode)) {
            for (Mt5BacktestService.ArchiveSummary existing : archiveIndex.values()) {
                if (contentHash.equals(existing.contentSha256)) {
                    Map<String, Object> dup = new LinkedHashMap<>();
                    dup.put("ok", true);
                    dup.put("deduplicated", true);
                    dup.put("archiveId", existing.archiveId);
                    dup.put("archive", existing);
                    return dup;
                }
            }
        }

        Mt5BacktestReportParser.ParsedReport parsed = Mt5BacktestReportParser.parseReport(
                req.reportText, req.setText, req.eaName, req.symbol, req.timeframe
        );
        Map<String, Object> diagnostics = Mt5BacktestDiagnosticExtractor.computeDiagnostics(parsed.metrics(), parsed.trades());
        Map<String, Object> alpharsixAttr = Mt5BacktestDiagnosticExtractor.computeAlpharsixAttribution(
                outputDir, parsed.symbol(), parsed.timeframe(), parsed.trades()
        );

        String archiveId = "arch_" + Long.toString(System.currentTimeMillis(), 36) + "_" + contentHash.substring(0, 6);
        String finalEa = !req.eaName.isBlank() ? req.eaName : parsed.eaName();
        String finalSym = !req.symbol.isBlank() ? req.symbol.toUpperCase(Locale.ROOT) : parsed.symbol();
        String finalTf = !req.timeframe.isBlank() ? req.timeframe.toUpperCase(Locale.ROOT) : parsed.timeframe();
        String finalName = !req.name.isBlank()
                ? req.name
                : (finalEa + " · " + finalSym + " " + finalTf + (req.versionTag != null && !req.versionTag.isBlank() ? " (" + req.versionTag + ")" : ""));

        String status = "ARCHIVED";
        if ("AUTO".equalsIgnoreCase(req.archiveMode) && !req.forceArchive) {
            boolean tradesOk = parsed.metrics().totalTrades() >= cfg.getAutoArchiveMinTrades()
                    || !parsed.optimizationPasses().isEmpty();
            boolean pfOk = cfg.getAutoArchiveMinProfitFactor() <= 0.0
                    || parsed.metrics().profitFactor() >= cfg.getAutoArchiveMinProfitFactor();
            if (!tradesOk || !pfOk) {
                status = "STAGING";
            }
        }

        Set<String> tagSet = new LinkedHashSet<>();
        if (req.tags != null) {
            req.tags.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).forEach(tagSet::add);
        }
        tagSet.add(finalSym);
        tagSet.add(finalTf);
        if (parsed.hasForward()) tagSet.add("含前向验证");
        if (!parsed.optimizationPasses().isEmpty()) tagSet.add("参数优化");
        if ("AUTO".equalsIgnoreCase(req.archiveMode)) tagSet.add("自动存档");
        else tagSet.add("手动存档");

        Mt5BacktestService.ArchiveSummary summary = new Mt5BacktestService.ArchiveSummary();
        summary.archiveId = archiveId;
        summary.name = finalName;
        summary.versionTag = req.versionTag == null ? "" : req.versionTag;
        summary.eaName = finalEa;
        summary.eaPath = req.eaPath == null ? "" : req.eaPath;
        summary.strategyId = req.strategyId == null ? "" : req.strategyId;
        summary.symbol = finalSym;
        summary.timeframe = finalTf;
        summary.periodRange = !parsed.periodRange().isBlank()
                ? parsed.periodRange()
                : ((req.fromDate != null && !req.fromDate.isBlank()) ? (req.fromDate + " ~ " + req.toDate) : "");
        summary.modelingMode = !parsed.modelingMode().isBlank() ? parsed.modelingMode() : (req.modelingMode == null ? "" : req.modelingMode);
        summary.currency = parsed.currency();
        summary.formatDetected = parsed.formatDetected();
        summary.archiveMode = req.archiveMode.toUpperCase(Locale.ROOT);
        summary.source = req.source;
        summary.status = status;
        summary.starred = req.starred;
        summary.jobId = req.jobId == null ? "" : req.jobId;
        summary.parentArchiveId = req.parentArchiveId == null ? "" : req.parentArchiveId;
        summary.notes = req.notes == null ? "" : req.notes;
        summary.tags = new ArrayList<>(tagSet);
        summary.contentSha256 = contentHash;
        summary.createdAtUtcMs = System.currentTimeMillis();
        summary.hasForward = parsed.hasForward();
        summary.forwardNetProfit = parsed.forwardNetProfit();
        summary.forwardProfitFactor = parsed.forwardProfitFactor();
        summary.hasOptimizationPasses = !parsed.optimizationPasses().isEmpty();
        summary.optimizationPassCount = parsed.optimizationPasses().size();
        summary.hasEaSnippet = req.eaSourceSnippet != null && !req.eaSourceSnippet.isBlank();
        summary.metrics = parsed.metrics();
        summary.monteCarloDd95Pct = Mt5BacktestService.doubleVal(diagnostics.get("monteCarloDd95Pct"), 0.0);
        summary.alpharsixMatchedTrades = Mt5BacktestService.intVal(alpharsixAttr.get("matchedTrades"), 0);

        Path dir = archivesDir.resolve(archiveId);
        Files.createDirectories(dir);

        Map<String, Object> metaPayload = new LinkedHashMap<>();
        metaPayload.put("summary", summary);
        metaPayload.put("diagnostics", diagnostics);
        metaPayload.put("alpharsixAttribution", alpharsixAttr);
        metaPayload.put("parameters", parsed.parameters());
        metaPayload.put("optimizationPasses", parsed.optimizationPasses());
        metaPayload.put("reportFilename", req.reportFilename);
        writeJsonAtomic(dir.resolve("meta.json"), metaPayload);
        writeJsonAtomic(dir.resolve("trades.json"), parsed.trades());
        writeJsonAtomic(dir.resolve("equity_curve.json"), parsed.equityCurve());
        writeJsonAtomic(dir.resolve("ai_reviews.json"), List.of());

        String finalSetContent = (req.setText != null && !req.setText.isBlank())
                ? req.setText
                : Mt5BacktestReportParser.serializeSetContent(parsed.parameters());
        Files.writeString(dir.resolve("params.set"), finalSetContent, StandardCharsets.UTF_8);

        String rawExt = req.reportFilename != null && req.reportFilename.toLowerCase(Locale.ROOT).endsWith(".xml")
                ? ".xml"
                : (req.reportFilename != null && req.reportFilename.toLowerCase(Locale.ROOT).endsWith(".json") ? ".json" : ".html");
        Files.writeString(dir.resolve("raw_report" + rawExt), req.reportText, StandardCharsets.UTF_8);
        if (summary.hasEaSnippet) {
            Files.writeString(dir.resolve("ea_snippet.mq5"), req.eaSourceSnippet, StandardCharsets.UTF_8);
        }

        synchronized (stateLock) {
            archiveIndex.put(archiveId, summary);
            pruneAutoArchivesLocked();
            persistArchiveIndexLocked();
        }

        broadcaster.accept("MT5_BT_ARCHIVED", Map.of(
                "archiveId", archiveId,
                "name", summary.name,
                "archiveMode", summary.archiveMode,
                "status", summary.status,
                "symbol", summary.symbol
        ));

        if ("AUTO".equalsIgnoreCase(summary.archiveMode) && "ARCHIVED".equals(summary.status) && cfg.isAutoTriggerAiReview()) {
            autoAiReviewTrigger.accept(archiveId);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("deduplicated", false);
        resp.put("archiveId", archiveId);
        resp.put("archive", summary);
        return resp;
    }

    List<Mt5BacktestService.ArchiveSummary> listArchives(Map<String, String> query) {
        String sym = query.getOrDefault("symbol", "").trim().toUpperCase(Locale.ROOT);
        String tf = query.getOrDefault("timeframe", "").trim().toUpperCase(Locale.ROOT);
        String mode = query.getOrDefault("archiveMode", "").trim().toUpperCase(Locale.ROOT);
        String status = query.getOrDefault("status", "").trim().toUpperCase(Locale.ROOT);
        String tag = query.getOrDefault("tag", "").trim();
        String kw = query.getOrDefault("q", "").trim().toLowerCase(Locale.ROOT);
        boolean starredOnly = "true".equalsIgnoreCase(query.get("starredOnly"));

        return archiveIndex.values().stream()
                .filter(a -> sym.isEmpty() || sym.equals("ALL") || sym.equalsIgnoreCase(a.symbol))
                .filter(a -> tf.isEmpty() || tf.equals("ALL") || tf.equalsIgnoreCase(a.timeframe))
                .filter(a -> mode.isEmpty() || mode.equals("ALL") || mode.equalsIgnoreCase(a.archiveMode))
                .filter(a -> status.isEmpty() || status.equals("ALL") || status.equalsIgnoreCase(a.status))
                .filter(a -> !starredOnly || a.starred)
                .filter(a -> tag.isEmpty() || (a.tags != null && a.tags.contains(tag)))
                .filter(a -> kw.isEmpty()
                        || a.name.toLowerCase(Locale.ROOT).contains(kw)
                        || a.eaName.toLowerCase(Locale.ROOT).contains(kw)
                        || a.notes.toLowerCase(Locale.ROOT).contains(kw)
                        || a.archiveId.toLowerCase(Locale.ROOT).contains(kw))
                .sorted(Comparator.comparingLong((Mt5BacktestService.ArchiveSummary a) -> a.createdAtUtcMs).reversed())
                .toList();
    }

    Map<String, Object> getArchiveDetail(String archiveId) throws IOException {
        Mt5BacktestService.ArchiveSummary summary = requireArchive(archiveId);
        Path dir = archivesDir.resolve(archiveId);
        Map<String, Object> meta = readJsonMap(dir.resolve("meta.json"));
        List<Mt5BacktestReportParser.EquityPoint> curve = readJsonList(
                dir.resolve("equity_curve.json"), new TypeReference<>() {}
        );
        List<Mt5BacktestAiService.ReviewExecutionResult> aiReviews = readJsonList(
                dir.resolve("ai_reviews.json"), new TypeReference<>() {}
        );
        String setContent = Files.exists(dir.resolve("params.set"))
                ? Files.readString(dir.resolve("params.set"), StandardCharsets.UTF_8) : "";
        String eaSnippet = Files.exists(dir.resolve("ea_snippet.mq5"))
                ? Files.readString(dir.resolve("ea_snippet.mq5"), StandardCharsets.UTF_8) : "";

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("summary", summary);
        detail.put("diagnostics", meta.getOrDefault("diagnostics", Map.of()));
        detail.put("alpharsixAttribution", meta.getOrDefault("alpharsixAttribution", Map.of()));
        detail.put("parameters", meta.getOrDefault("parameters", List.of()));
        detail.put("optimizationPasses", meta.getOrDefault("optimizationPasses", List.of()));
        detail.put("equityCurve", curve);
        detail.put("setContent", setContent);
        detail.put("eaSourceSnippet", eaSnippet);
        detail.put("aiReviews", aiReviews);
        return detail;
    }

    Mt5ArchiveAnalytics.WhatIfResult simulateWhatIf(
            Mt5BacktestService.BacktestJob job,
            Mt5ArchiveAnalytics.WhatIfFilter filter) throws IOException {
        if (!"COMPLETED".equals(job.status) || job.archiveId == null || job.archiveId.isBlank()) {
            throw new IllegalArgumentException("仅支持已完成并归档的回测任务");
        }
        var summary = requireArchive(job.archiveId);
        var archive = Mt5ScenarioArchive.read(archivesDir, summary);
        var regimes = filter != null && filter.excludeRegimes() != null && !filter.excludeRegimes().isEmpty()
                ? Mt5BacktestDiagnosticExtractor.whatIfRegimes(outputDir, summary.symbol, summary.timeframe, archive.trades())
                : Map.<Long, String>of();
        return Mt5BacktestDiagnosticExtractor.simulateWhatIf(summary.metrics, archive.trades(), regimes, filter);
    }

    Mt5ArchiveAnalytics.PortfolioResult analyzePortfolio(List<String> ids) throws IOException {
        if (ids == null || ids.size() < 2 || ids.size() > 8 || ids.stream().anyMatch(id -> id == null || id.isBlank())
                || new LinkedHashSet<>(ids).size() != ids.size()) {
            throw new IllegalArgumentException("请选择 2 至 8 个不同的回测存档");
        }
        Set<String> hashes = new LinkedHashSet<>();
        var archives = new ArrayList<Mt5ArchiveAnalytics.ArchiveTrades>();
        for (String id : ids) {
            var summary = requireArchive(id);
            if (summary.contentSha256 == null || summary.contentSha256.isBlank() || !hashes.add(summary.contentSha256)) {
                throw new IllegalArgumentException("不得重复计算同一份回测报告");
            }
            archives.add(Mt5ScenarioArchive.read(archivesDir, summary));
        }
        return Mt5BacktestDiagnosticExtractor.analyzePortfolio(archives);
    }

    List<Mt5BacktestReportParser.TradeRecord> readAllArchiveTrades(String archiveId) {
        requireArchive(archiveId);
        Path tradesFile = archivesDir.resolve(archiveId).resolve("trades.json");
        return readJsonList(tradesFile, new TypeReference<>() {});
    }

    Map<String, Object> getArchiveTrades(String archiveId, int page, int pageSize, String sideFilter, String outcomeFilter) {
        requireArchive(archiveId);
        Path tradesFile = archivesDir.resolve(archiveId).resolve("trades.json");
        List<Mt5BacktestReportParser.TradeRecord> all = readJsonList(tradesFile, new TypeReference<>() {});
        String side = sideFilter == null ? "" : sideFilter.trim().toUpperCase(Locale.ROOT);
        String outcome = outcomeFilter == null ? "" : outcomeFilter.trim().toUpperCase(Locale.ROOT);

        List<Mt5BacktestReportParser.TradeRecord> filtered = all.stream()
                .filter(t -> side.isEmpty() || "ALL".equals(side) || side.equalsIgnoreCase(t.side()))
                .filter(t -> outcome.isEmpty() || "ALL".equals(outcome)
                        || ("WIN".equals(outcome) && t.netProfit() >= 0)
                        || ("LOSS".equals(outcome) && t.netProfit() < 0))
                .toList();

        int safeSize = Math.max(10, Math.min(200, pageSize));
        int safePage = Math.max(1, page);
        int from = Math.min(filtered.size(), (safePage - 1) * safeSize);
        int to = Math.min(filtered.size(), from + safeSize);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("archiveId", archiveId);
        out.put("total", filtered.size());
        out.put("page", safePage);
        out.put("pageSize", safeSize);
        out.put("items", filtered.subList(from, to));
        return out;
    }

    Mt5BacktestService.ArchiveSummary updateArchiveMetadata(String archiveId, Map<String, Object> body) throws IOException {
        synchronized (stateLock) {
            Mt5BacktestService.ArchiveSummary s = requireArchive(archiveId);
            if (body.containsKey("name")) {
                String n = Mt5BacktestService.str(body.get("name"), "").trim();
                if (!n.isEmpty()) s.name = n;
            }
            if (body.containsKey("versionTag")) s.versionTag = Mt5BacktestService.str(body.get("versionTag"), "");
            if (body.containsKey("notes")) s.notes = Mt5BacktestService.str(body.get("notes"), "");
            if (body.containsKey("strategyId")) s.strategyId = Mt5BacktestService.str(body.get("strategyId"), "");
            if (body.containsKey("starred")) s.starred = Mt5BacktestService.boolVal(body.get("starred"), s.starred);
            if (body.containsKey("tags")) s.tags = Mt5BacktestService.readStringList(body.get("tags"));
            if (body.containsKey("eaSourceSnippet")) {
                String snippet = Mt5BacktestService.str(body.get("eaSourceSnippet"), "");
                Path snippetPath = archivesDir.resolve(archiveId).resolve("ea_snippet.mq5");
                if (snippet.isBlank()) {
                    Files.deleteIfExists(snippetPath);
                    s.hasEaSnippet = false;
                } else {
                    Files.writeString(snippetPath, snippet, StandardCharsets.UTF_8);
                    s.hasEaSnippet = true;
                }
            }
            syncSummaryIntoMetaFile(s);
            persistArchiveIndexLocked();
            return s;
        }
    }

    Mt5BacktestService.ArchiveSummary promoteToManualArchive(String archiveId, Map<String, Object> body) throws IOException {
        synchronized (stateLock) {
            Mt5BacktestService.ArchiveSummary s = requireArchive(archiveId);
            s.archiveMode = "MANUAL";
            s.status = "ARCHIVED";
            s.starred = Mt5BacktestService.boolVal(body.get("starred"), true);
            if (body.containsKey("name") && !Mt5BacktestService.str(body.get("name"), "").isBlank()) {
                s.name = Mt5BacktestService.str(body.get("name"), s.name);
            }
            if (body.containsKey("versionTag")) s.versionTag = Mt5BacktestService.str(body.get("versionTag"), s.versionTag);
            if (body.containsKey("notes")) s.notes = Mt5BacktestService.str(body.get("notes"), s.notes);
            if (s.tags == null) s.tags = new ArrayList<>();
            if (!s.tags.contains("手动存档")) s.tags.add("手动存档");
            syncSummaryIntoMetaFile(s);
            persistArchiveIndexLocked();
            broadcaster.accept("MT5_BT_ARCHIVED", Map.of("archiveId", archiveId, "status", "ARCHIVED", "archiveMode", "MANUAL"));
            return s;
        }
    }

    Map<String, Object> deleteArchive(String archiveId, boolean forceStarred) throws IOException {
        synchronized (stateLock) {
            Mt5BacktestService.ArchiveSummary s = requireArchive(archiveId);
            if (s.starred && !forceStarred) {
                throw new IllegalArgumentException("该存档已星标保护，请先取消星标或二次确认强制删除");
            }
            archiveIndex.remove(archiveId);
            deleteDirectoryQuietly(archivesDir.resolve(archiveId));
            removeUnreferencedJobFiles(s.jobId);
            persistArchiveIndexLocked();
            return Map.of("ok", true, "deletedArchiveId", archiveId);
        }
    }

    byte[] exportArchiveZip(
            String archiveId,
            String sourceJob,
            BiFunction<Mt5BacktestService.ArchiveSummary, Mt5BacktestAiService.ReviewExecutionResult, String> reviewMarkdownFormatter) throws IOException {
        Mt5BacktestService.ArchiveSummary summary = requireArchive(archiveId);
        Path dir = archivesDir.resolve(archiveId);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            addFileToZipIfExists(zos, dir.resolve("meta.json"), "meta.json");
            addFileToZipIfExists(zos, dir.resolve("params.set"), summary.eaName + "_" + summary.symbol + ".set");
            addFileToZipIfExists(zos, dir.resolve("raw_report.html"), "raw_report.html");
            addFileToZipIfExists(zos, dir.resolve("raw_report.xml"), "raw_report.xml");
            addFileToZipIfExists(zos, dir.resolve("raw_report.json"), "raw_report.json");
            addFileToZipIfExists(zos, dir.resolve("ea_snippet.mq5"), "ea_snippet.mq5");
            if (sourceJob != null && !sourceJob.isBlank()) {
                jobFiles.addToZip(sourceJob, zos);
            }

            List<Mt5BacktestReportParser.TradeRecord> trades = readJsonList(dir.resolve("trades.json"), new TypeReference<>() {});
            StringBuilder csv = new StringBuilder("ticket,symbol,side,volume,openTimeUtc,closeTimeUtc,openPrice,closePrice,commission,swap,profit,netProfit,balanceAfter,comment\n");
            for (Mt5BacktestReportParser.TradeRecord t : trades) {
                csv.append(t.ticket()).append(',')
                        .append(t.symbol()).append(',')
                        .append(t.side()).append(',')
                        .append(t.volume()).append(',')
                        .append(t.openTimeUtcMs() > 0 ? Instant.ofEpochMilli(t.openTimeUtcMs()) : "").append(',')
                        .append(t.closeTimeUtcMs() > 0 ? Instant.ofEpochMilli(t.closeTimeUtcMs()) : "").append(',')
                        .append(t.openPrice()).append(',')
                        .append(t.closePrice()).append(',')
                        .append(t.commission()).append(',')
                        .append(t.swap()).append(',')
                        .append(t.profit()).append(',')
                        .append(t.netProfit()).append(',')
                        .append(t.balanceAfter()).append(',')
                        .append('"').append((t.comment() == null ? "" : t.comment()).replace("\"", "'")).append("\"\n");
            }
            addBytesToZip(zos, "trades.csv", csv.toString().getBytes(StandardCharsets.UTF_8));

            List<Mt5BacktestAiService.ReviewExecutionResult> reviews = readJsonList(dir.resolve("ai_reviews.json"), new TypeReference<>() {});
            if (!reviews.isEmpty()) {
                addBytesToZip(zos, "ai_review.md", reviewMarkdownFormatter.apply(summary, reviews.get(0)).getBytes(StandardCharsets.UTF_8));
            }
        }
        return baos.toByteArray();
    }

    void removeUnreferencedJobFiles(String jobId) {
        if (jobId != null && jobId.matches("mt5(?:bt|ho)_[a-z0-9]+_[a-f0-9]{4}") && !isJobTracked.test(jobId)
                && archiveIndex.values().stream().noneMatch(archive -> jobId.equals(archive.jobId))) {
            deleteDirectoryQuietly(jobFiles.directory(jobId));
        }
    }

    static void writeJsonAtomic(Path path, Object obj) throws IOException {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling("." + path.getFileName() + ".tmp_" + System.nanoTime());
        JSON.writeValue(tmp.toFile(), obj);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static Map<String, Object> readJsonMap(Path path) {
        if (!Files.exists(path)) return Map.of();
        try {
            return JSON.readValue(path.toFile(), new TypeReference<>() {});
        } catch (Exception ex) {
            return Map.of();
        }
    }

    static <T> List<T> readJsonList(Path path, TypeReference<List<T>> typeRef) {
        if (!Files.exists(path)) return List.of();
        try {
            List<T> list = JSON.readValue(path.toFile(), typeRef);
            return list != null ? list : List.of();
        } catch (Exception ex) {
            return List.of();
        }
    }

    static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ex) {
                    log.debug("Failed to delete archive path {}: {}", p, ex.getMessage());
                }
            });
        } catch (IOException ex) {
            log.debug("Failed to walk archive directory {}: {}", dir, ex.getMessage());
        }
    }

    private static void addFileToZipIfExists(ZipOutputStream zos, Path file, String entryName) throws IOException {
        if (Files.isRegularFile(file)) {
            addBytesToZip(zos, entryName, Files.readAllBytes(file));
        }
    }

    private static void addBytesToZip(ZipOutputStream zos, String entryName, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(entryName));
        zos.write(data);
        zos.closeEntry();
    }
}
