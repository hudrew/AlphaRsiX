package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.admin.RunComparisonService;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.NewsCalendarCsvReader;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import com.quant.alpharsix.server.service.BacktestTaskRecord;
import com.quant.alpharsix.server.service.HistoricalReplayChart;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.quant.alpharsix.backtest.metrics.DirectionalForecastSynthesizer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

@Tag(name = "Tasks, Runs & Experiments", description = "离线回测任务、历史批次回放、实时刷新与参数实验")
@RestController
@RequiredArgsConstructor
public class TaskAndRunController {

    private final AlpharsixPortalContext ctx;
    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();

    @Operation(summary = "获取跨品种相关性与货币强弱分析")
    @GetMapping("/api/analytics/cross-symbol")
    public Map<String, Object> getCrossSymbolAnalytics() throws IOException {
        Path crossFile = DashboardGeneration.active(ctx.getOutputDir()).resolve("cross_symbol_analytics.json");
        if (Files.exists(crossFile)) {
            Map<String, Object> payload = jsonMapper.readValue(crossFile.toFile(), new TypeReference<>() {});
            return attachOpportunityForecasts(crossFile.getParent(), payload);
        }
        return Map.of("analytics", Map.of(
                "symbolCount", 0,
                "currencyStrengthByTf", Map.of(),
                "strongestPairHint", "",
                "correlationMatrix", Map.of("timeframe", "H1", "symbols", List.of(), "matrix", List.of(), "highCorrelationPairs", List.of()),
                "opportunities", List.of()
        ));
    }

    private Map<String, Object> attachOpportunityForecasts(Path dashboard, Map<String, Object> payload) throws IOException {
        if (!(payload.get("analytics") instanceof Map<?, ?> analytics)
                || !(analytics.get("opportunities") instanceof List<?> opportunities)) return payload;
        var rows = opportunities.stream().filter(Map.class::isInstance).map(item -> (Map<?, ?>) item).toList();
        var symbols = rows.stream().map(row -> row.get("symbol")).filter(String.class::isInstance)
                .map(String.class::cast).distinct().toList();
        if (symbols.isEmpty()) return payload;

        var macro = ctx.getMacroFactorService();
        var calendar = ctx.createCalendarService().listForecastEvents(ctx.loadRegistrySafe());
        var forecasts = DirectionalForecastSynthesizer.fromDashboardContexts(dashboard, symbols,
                System.currentTimeMillis(), macro, macro == null ? Map.of() : macro.peekCachedContext(), calendar);
        var enriched = rows.stream().map(row -> {
            var copy = copyStringKeys(row);
            var forecast = forecasts.get(copy.get("symbol"));
            if (forecast != null && (forecast.runId().isBlank() || forecast.runId().equals(payload.get("runId")))) {
                copy.put("forecastSynthesis", forecast);
            }
            return copy;
        }).toList();
        var enrichedAnalytics = copyStringKeys(analytics);
        enrichedAnalytics.put("opportunities", enriched);
        var result = new LinkedHashMap<>(payload);
        result.put("analytics", enrichedAnalytics);
        return result;
    }

    private static Map<String, Object> copyStringKeys(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            if (key instanceof String string) copy.put(string, value);
        });
        return copy;
    }

    @Operation(summary = "A/B 对比两个历史运行批次")
    @GetMapping("/api/runs/compare")
    public Map<String, Object> compareRuns(
            @RequestParam(defaultValue = "active") String base,
            @RequestParam(defaultValue = "active") String target
    ) throws IOException {
        return RunComparisonService.compareRuns(ctx.getOutputDir(), base, target);
    }

    @Operation(summary = "列出可调实验参数元数据")
    @GetMapping("/api/experiments/params")
    public Map<String, Object> getExperimentParams() {
        return Map.of("params", RunComparisonService.TUNABLE_PARAMS);
    }

    @Operation(summary = "读取最近一次 2D 敏感性热力图实验结果")
    @GetMapping("/api/experiments/grid")
    public Map<String, Object> getSensitivityGrid() throws IOException {
        return RunComparisonService.readLatestExperiment(ctx.getOutputDir().resolve("grid_experiment_latest.json"));
    }

    @Operation(summary = "执行 2D 参数敏感性高原实验")
    @PostMapping("/api/experiments/grid")
    @AuditLog(module = "TASKANDRUN", action = "runSensitivityGrid")
    public Map<String, Object> runSensitivityGrid(@Valid @RequestBody(required = false) ControlPlaneDtos.SensitivityGridRequest req) throws IOException {
        String sym = req != null && req.symbol() != null && !req.symbol().isBlank() ? req.symbol().trim().toUpperCase(Locale.ROOT) : "XAUUSD";
        String tfStr = req != null && req.timeframe() != null && !req.timeframe().isBlank() ? req.timeframe().trim().toUpperCase(Locale.ROOT) : "M15";
        Timeframe tf = "M1".equals(tfStr) ? Timeframe.MICRO : Timeframe.valueOf(tfStr);
        String xParam = req != null && req.xParam() != null && !req.xParam().isBlank() ? req.xParam() : "bar.trendEnterAtrRatio";
        String yParam = req != null && req.yParam() != null ? req.yParam() : "";
        List<Double> xValues = parseDoubleList(req != null ? req.xValues() : null);
        List<Double> yValues = parseDoubleList(req != null ? req.yValues() : null);
        int demoHours = req != null && req.demoHours() != null ? req.demoHours() : 48;
        String sourceMode = req != null && req.sourceMode() != null && !req.sourceMode().isBlank() ? req.sourceMode().trim().toUpperCase(Locale.ROOT) : "AUTO";

        AlpharsixEngineConfig engCfg = ctx.loadEngineConfigSafe();
        InstrumentSpec spec = ctx.loadRegistrySafe().require(sym);
        BrokerTimeConverter conv = new BrokerTimeConverter(
                engCfg.getBrokerTimeZoneMode(), engCfg.getBrokerFixedOffsetHours(), engCfg.getBrokerCustomZoneId());
        Path csv = "SYNTHETIC".equals(sourceMode) ? null : AlpharsixPortalContext.findCsvForSymbol(ctx.getTickDir(), sym);
        List<Bar> warmup = ctx.loadWarmupBarsForSymbol(sym, conv);
        Path newsCsv = ctx.getTickDir().resolve("news_calendar.csv");
        List<CalendarEvent> news = Files.exists(newsCsv)
                ? NewsCalendarCsvReader.filterForInstrument(
                        NewsCalendarCsvReader.load(newsCsv, engCfg.getNewsBlackoutBeforeSec(), engCfg.getNewsBlackoutAfterSec()), spec)
                : List.of();

        return RunComparisonService.runSensitivityGrid(
                ctx.getOutputDir(), spec, engCfg, csv, warmup, news, demoHours, tf, xParam, xValues, yParam, yValues);
    }

    @Operation(summary = "读取最近一次 Walk-Forward 验证结果")
    @GetMapping("/api/experiments/walk-forward")
    public Map<String, Object> getWalkForward() throws IOException {
        return RunComparisonService.readLatestExperiment(ctx.getOutputDir().resolve("walk_forward_latest.json"));
    }

    @Operation(summary = "执行 Walk-Forward 样本外滚窗验证")
    @PostMapping("/api/experiments/walk-forward")
    @AuditLog(module = "TASKANDRUN", action = "runWalkForward")
    public Map<String, Object> runWalkForward(@Valid @RequestBody(required = false) ControlPlaneDtos.WalkForwardRequest req) throws IOException {
        String sym = req != null && req.symbol() != null && !req.symbol().isBlank() ? req.symbol().trim().toUpperCase(Locale.ROOT) : "XAUUSD";
        String tfStr = req != null && req.timeframe() != null && !req.timeframe().isBlank() ? req.timeframe().trim().toUpperCase(Locale.ROOT) : "M15";
        Timeframe tf = "M1".equals(tfStr) ? Timeframe.MICRO : Timeframe.valueOf(tfStr);
        int folds = req != null && req.folds() != null ? req.folds() : 3;
        int demoHours = req != null && req.demoHours() != null ? req.demoHours() : 72;
        String sourceMode = req != null && req.sourceMode() != null && !req.sourceMode().isBlank() ? req.sourceMode().trim().toUpperCase(Locale.ROOT) : "AUTO";

        AlpharsixEngineConfig engCfg = ctx.loadEngineConfigSafe();
        InstrumentSpec spec = ctx.loadRegistrySafe().require(sym);
        BrokerTimeConverter conv = new BrokerTimeConverter(
                engCfg.getBrokerTimeZoneMode(), engCfg.getBrokerFixedOffsetHours(), engCfg.getBrokerCustomZoneId());
        Path csv = "SYNTHETIC".equals(sourceMode) ? null : AlpharsixPortalContext.findCsvForSymbol(ctx.getTickDir(), sym);
        List<Bar> warmup = ctx.loadWarmupBarsForSymbol(sym, conv);
        Path newsCsv = ctx.getTickDir().resolve("news_calendar.csv");
        List<CalendarEvent> news = Files.exists(newsCsv)
                ? NewsCalendarCsvReader.filterForInstrument(
                        NewsCalendarCsvReader.load(newsCsv, engCfg.getNewsBlackoutBeforeSec(), engCfg.getNewsBlackoutAfterSec()), spec)
                : List.of();

        return RunComparisonService.runWalkForward(
                ctx.getOutputDir(), spec, engCfg, csv, warmup, news, demoHours, tf, folds);
    }

    @Operation(summary = "列出全部离线回测任务")
    @GetMapping("/api/tasks")
    public Map<String, Object> listTasks() {
        return Map.of("tasks", ctx.listTasksNewestFirst());
    }

    @Operation(summary = "提交异步多品种全周期回测任务")
    @PostMapping("/api/tasks")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @AuditLog(module = "TASKANDRUN", action = "submitTask")
    public BacktestTaskRecord submitTask(@Valid @RequestBody ControlPlaneDtos.TaskSubmitRequest request) {
        return ctx.submitBacktestTask(request);
    }

    @Operation(summary = "基于现有 CSV 立即触发一次准实时全周期重算刷新")
    @PostMapping("/api/live/refresh")
    @AuditLog(module = "TASKANDRUN", action = "liveRefresh")
    public Map<String, Object> liveRefresh(@Valid @RequestBody(required = false) ControlPlaneDtos.LiveRefreshRequest req) throws IOException {
        String aiMode = req != null && req.aiMode() != null && !req.aiMode().isBlank() ? req.aiMode() : "mock";
        int threads = req != null && req.threads() != null ? req.threads() : 4;
        List<String> requestedSymbols = normalizeSymbols(req != null ? req.symbols() : null);
        return ctx.executeLiveRefreshInternal(requestedSymbols, aiMode, threads, true);
    }

    @Operation(summary = "拉取外部最新 K 线并同步触发全周期刷新")
    @PostMapping("/api/live/sync")
    @AuditLog(module = "TASKANDRUN", action = "liveSyncAndRefresh")
    public Map<String, Object> liveSyncAndRefresh(@Valid @RequestBody(required = false) ControlPlaneDtos.LiveSyncRequest req) throws IOException {
        List<String> requestedSymbols = normalizeSymbols(req != null ? req.symbols() : null);
        if (requestedSymbols.isEmpty()) {
            requestedSymbols = new ArrayList<>(List.of("XAUUSD", "EURUSD", "USDJPY", "GBPJPY"));
        }
        int totalMinutes = req != null && req.totalMinutes() != null ? req.totalMinutes() : 720;
        int warmupCacheSec = req != null && req.warmupCacheSec() != null ? req.warmupCacheSec() : 600;
        String aiMode = req != null && req.aiMode() != null && !req.aiMode().isBlank() ? req.aiMode() : "mock";
        int threads = req != null && req.threads() != null ? req.threads() : 4;
        String sourceId = req != null && req.sourceId() != null && !req.sourceId().isBlank() ? req.sourceId().trim() : null;

        return ctx.executeLiveSyncAndRefreshInternal(
                requestedSymbols, totalMinutes, warmupCacheSec, aiMode, threads, sourceId, true);
    }

    @Operation(summary = "列出全部历史归档运行批次")
    @GetMapping("/api/runs")
    public Map<String, Object> listRuns() throws IOException {
        Path runsDir = ctx.getOutputDir().resolve("runs");
        Files.createDirectories(runsDir);
        Map<String, Object> activeManifest = ctx.readManifestSafe(DashboardGeneration.active(ctx.getOutputDir()).resolve("manifest.json"));
        String activeRunId = activeManifest != null ? String.valueOf(activeManifest.get("runId")) : null;

        List<Map<String, Object>> runs = new ArrayList<>();
        try (Stream<Path> s = Files.list(runsDir)) {
            List<Path> dirs = s.filter(Files::isDirectory)
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .toList();
            for (Path d : dirs) {
                Map<String, Object> m = ctx.readManifestSafe(d.resolve("dashboard_data/manifest.json"));
                if (m == null) continue;
                Map<String, Object> item = new LinkedHashMap<>(m);
                item.put("active", d.getFileName().toString().equals(activeRunId));
                runs.add(item);
            }
        }
        return Map.of("activeRunId", activeRunId == null ? "" : activeRunId, "runs", runs);
    }

    @Operation(summary = "读取独立历史回放，不修改 LIVE 数据")
    @GetMapping("/api/runs/{runId}/replay")
    public Map<String, Object> replayRun(@PathVariable String runId,
                                         @RequestParam(required = false) String chartSymbol,
                                         @RequestParam(required = false) String chartTf,
                                         @RequestParam(required = false) String chartSlice,
                                         @RequestParam(required = false) Long before) throws IOException {
        String safeId = SafePathUtils.sanitizeSegment(runId);
        Path runs = ctx.getOutputDir().resolve("runs");
        Path run = SafePathUtils.resolveInside(runs, safeId);
        Path dashboard = run.resolve("dashboard_data");
        Path manifestPath = dashboard.resolve("manifest.json");
        Path matrixPath = dashboard.resolve("matrix_snapshots.json");
        if (!Files.isDirectory(runs, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(run, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(dashboard, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(matrixPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new BizException(ErrorCode.RUN_NOT_FOUND);
        }
        var manifest = jsonMapper.readTree(manifestPath.toFile());
        if (!safeId.equals(manifest.path("runId").asText())) {
            throw new BizException(ErrorCode.CONFLICT, "回放归档批次不一致");
        }
        if (chartSymbol != null || chartTf != null || chartSlice != null || before != null) {
            if (chartSymbol == null || chartTf == null || chartSlice == null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "历史图表需要品种、周期和日期");
            }
            return HistoricalReplayChart.read(dashboard, safeId, manifest, jsonMapper, chartSymbol, chartTf, chartSlice, before);
        }
        var matrix = jsonMapper.readTree(matrixPath.toFile());
        if (!safeId.equals(matrix.path("runId").asText())
                || !matrix.path("frames").isArray()) {
            throw new BizException(ErrorCode.CONFLICT, "回放归档批次不一致");
        }
        // The file reader uses Jackson 2, while the Spring HTTP converter uses Jackson 3.
        List<Map<String, Object>> frames = jsonMapper.convertValue(matrix.path("frames"), new TypeReference<>() {});
        return Map.of("runId", safeId, "frames", frames, "chartCatalog", HistoricalReplayChart.catalog(manifest));
    }

    @Operation(summary = "已停用全局批次切换；请使用独立历史回放", deprecated = true)
    @PostMapping("/api/runs/{runId}/activate")
    public void activateRun(@PathVariable String runId) {
        throw new BizException(ErrorCode.METHOD_NOT_ALLOWED, "全局批次切换已停用，请打开独立历史回放");
    }

    @Operation(summary = "删除指定历史归档批次")
    @DeleteMapping("/api/runs/{runId}")
    @AuditLog(module = "TASKANDRUN", action = "deleteRun")
    public Map<String, Object> deleteRun(@PathVariable String runId) throws IOException {
        String safeId = SafePathUtils.sanitizeSegment(runId);
        Path target = ctx.getOutputDir().resolve("runs").resolve(safeId);
        if (!Files.isDirectory(target)) {
            throw new IllegalArgumentException("Run not found: " + safeId);
        }
        SafePathUtils.deleteDirectoryRecursive(target);
        return Map.of("deleted", true, "runId", safeId);
    }

    @Operation(summary = "读取指定批次的 Markdown 评估报告")
    @GetMapping("/api/runs/{runId}/report/{reportTarget}")
    public Map<String, Object> readReport(@PathVariable String runId, @PathVariable String reportTarget) throws IOException {
        String safeTarget = SafePathUtils.sanitizeSegment(reportTarget);
        Path base = "active".equalsIgnoreCase(runId)
                ? ctx.getOutputDir()
                : ctx.getOutputDir().resolve("runs").resolve(SafePathUtils.sanitizeSegment(runId));
        Path mdPath = "summary".equalsIgnoreCase(safeTarget)
                ? base.resolve("multi_symbol_summary.md")
                : base.resolve(safeTarget).resolve("evaluation_report.md");
        if (!Files.exists(mdPath)) {
            throw new IllegalArgumentException("Report not found: " + mdPath.getFileName());
        }
        return Map.of(
                "runId", runId,
                "target", safeTarget,
                "markdown", Files.readString(mdPath, StandardCharsets.UTF_8)
        );
    }

    private static List<String> normalizeSymbols(List<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String item : raw) {
                if (item != null && !item.isBlank()) {
                    out.add(item.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    private static List<Double> parseDoubleList(Object raw) {
        List<Double> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Number n) out.add(n.doubleValue());
                else if (o != null && !String.valueOf(o).isBlank()) {
                    out.add(Double.parseDouble(String.valueOf(o).trim()));
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split("[,\\s]+")) {
                if (!part.isBlank()) out.add(Double.parseDouble(part.trim()));
            }
        }
        return out;
    }
}
