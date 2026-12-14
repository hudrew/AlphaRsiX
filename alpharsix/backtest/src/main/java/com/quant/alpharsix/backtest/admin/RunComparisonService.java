package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.Mt5CsvTickFeed;
import com.quant.alpharsix.backtest.loader.SyntheticTickFeed;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.MarketDataFeed;
import com.quant.alpharsix.engine.config.BarAlpharsixConfig;
import com.quant.alpharsix.engine.config.MicroAlpharsixConfig;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * F4 Quantitative Research Lab Service:
 * 1. Dual-Run A/B Diff (configJson diff + per-symbol x per-timeframe OOS metric deltas)
 * 2. 2D Engine Parameter Sensitivity Grid (identifies stable parameter plateaus, rejects overfitting spikes)
 * 3. Chronological K-Fold Rolling Walk-Forward Validation
 */
public final class RunComparisonService {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final int MAX_GRID_CELLS = 25;

    public static final List<Map<String, Object>> TUNABLE_PARAMS = List.of(
            Map.of("key", "micro.trendEnterAtrRatio", "label", "MICRO 单边进入 ATR 倍数", "defaultValues", List.of(1.25, 1.40, 1.50, 1.65, 1.80)),
            Map.of("key", "micro.trendEnterEr30s", "label", "MICRO 单边进入 30s 效率比 ER", "defaultValues", List.of(0.40, 0.46, 0.52, 0.58, 0.64)),
            Map.of("key", "micro.trendEnterVolPct", "label", "MICRO 单边进入波动分位", "defaultValues", List.of(0.75, 0.80, 0.85, 0.90)),
            Map.of("key", "micro.chopEnterAtrRatio", "label", "MICRO 洗盘进入 ATR 倍数", "defaultValues", List.of(1.15, 1.25, 1.35, 1.50)),
            Map.of("key", "micro.chopEnterFlipRateMin", "label", "MICRO 洗盘进入翻转率下限", "defaultValues", List.of(0.50, 0.54, 0.58, 0.64)),
            Map.of("key", "bar.trendEnterAtrRatio", "label", "Bar 级单边进入 ATR 倍数", "defaultValues", List.of(1.05, 1.15, 1.25, 1.35, 1.45)),
            Map.of("key", "bar.trendEnterEr10", "label", "Bar 级单边进入 ER(10)", "defaultValues", List.of(0.32, 0.37, 0.42, 0.48, 0.54)),
            Map.of("key", "bar.trendConfirmAdxStrong", "label", "Bar 级强趋势 ADX 门槛", "defaultValues", List.of(22.0, 25.0, 28.0, 32.0)),
            Map.of("key", "bar.chopEnterAtrRatio", "label", "Bar 级洗盘进入 ATR 倍数", "defaultValues", List.of(1.10, 1.20, 1.25, 1.35)),
            Map.of("key", "bar.chopEnterChopMin", "label", "Bar 级洗盘 Choppiness 下限", "defaultValues", List.of(52.0, 55.0, 58.0, 62.0)),
            Map.of("key", "bar.rangeEnterAtrRatioMax", "label", "Bar 级低波盘整 ATR 上限", "defaultValues", List.of(0.68, 0.74, 0.78, 0.85))
    );

    private RunComparisonService() {}

    // =========================================================================
    // 1. Dual-Run A/B Diff
    // =========================================================================

    public static Map<String, Object> compareRuns(Path outputDir, String baseRunId, String targetRunId) throws IOException {
        Path baseDir = resolveRunDashDir(outputDir, baseRunId);
        Path targetDir = resolveRunDashDir(outputDir, targetRunId);
        if (!Files.exists(baseDir.resolve("manifest.json"))) {
            throw new IllegalArgumentException("基准批次不存在或缺少数据: " + baseRunId);
        }
        if (!Files.exists(targetDir.resolve("manifest.json"))) {
            throw new IllegalArgumentException("对比批次不存在或缺少数据: " + targetRunId);
        }

        Map<String, Object> baseManifest = JSON.readValue(baseDir.resolve("manifest.json").toFile(), new TypeReference<>() {});
        Map<String, Object> targetManifest = JSON.readValue(targetDir.resolve("manifest.json").toFile(), new TypeReference<>() {});

        // Config diff (if config_snapshot.json exists)
        Map<String, String> baseFlat = loadFlattenedConfig(baseDir.resolve("config_snapshot.json"));
        Map<String, String> targetFlat = loadFlattenedConfig(targetDir.resolve("config_snapshot.json"));
        List<Map<String, String>> configDiffs = new ArrayList<>();
        Set<String> allKeys = new LinkedHashSet<>();
        allKeys.addAll(baseFlat.keySet());
        allKeys.addAll(targetFlat.keySet());
        for (String k : allKeys) {
            String bv = baseFlat.getOrDefault(k, "--");
            String tv = targetFlat.getOrDefault(k, "--");
            if (!Objects.equals(bv, tv)) {
                configDiffs.add(Map.of("path", k, "baseValue", bv, "targetValue", tv));
            }
        }

        Set<String> symbols = new LinkedHashSet<>();
        extractSymbolsFromManifest(baseManifest, symbols);
        extractSymbolsFromManifest(targetManifest, symbols);

        List<Map<String, Object>> deltas = new ArrayList<>();
        int improved = 0;
        int degraded = 0;
        int basePassCnt = 0;
        int targetPassCnt = 0;

        for (String sym : symbols) {
            Map<String, Object> baseMet = readMetricsSafe(baseDir.resolve(sym).resolve("metrics_summary.json"));
            Map<String, Object> targetMet = readMetricsSafe(targetDir.resolve(sym).resolve("metrics_summary.json"));
            Map<String, Object> baseOos = asMap(baseMet.get("oos"));
            Map<String, Object> targetOos = asMap(targetMet.get("oos"));

            for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
                Map<String, Object> bm = asMap(baseOos.get(tf.name()));
                Map<String, Object> tm = asMap(targetOos.get(tf.name()));
                if (bm.isEmpty() && tm.isEmpty()) continue;

                double bTp = num(bm.get("trendPrecision"));
                double tTp = num(tm.get("trendPrecision"));
                double bCp = num(bm.get("chopPrecision"));
                double tCp = num(tm.get("chopPrecision"));
                double bDtc = num(asMap(bm.get("separation")).get("deltaTcAtr"));
                double tDtc = num(asMap(tm.get("separation")).get("deltaTcAtr"));
                double bExp = num(asMap(asMap(bm.get("quantSignalProbe")).get("fixedNormal")).get("netExpectancyUsd"));
                double tExp = num(asMap(asMap(tm.get("quantSignalProbe")).get("fixedNormal")).get("netExpectancyUsd"));
                boolean bPass = Boolean.TRUE.equals(bm.get("allGatesPassed"));
                boolean tPass = Boolean.TRUE.equals(tm.get("allGatesPassed"));
                if (bPass) basePassCnt++;
                if (tPass) targetPassCnt++;

                double scoreDelta = (tDtc - bDtc) * 2.0 + (tTp - bTp) + (tCp - bCp);
                if (scoreDelta > 0.02) improved++;
                else if (scoreDelta < -0.02) degraded++;

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("symbol", sym);
                row.put("timeframe", tf.name());
                row.put("baseTrendPrec", round4(bTp));
                row.put("targetTrendPrec", round4(tTp));
                row.put("deltaTrendPrec", round4(tTp - bTp));
                row.put("baseChopPrec", round4(bCp));
                row.put("targetChopPrec", round4(tCp));
                row.put("deltaChopPrec", round4(tCp - bCp));
                row.put("baseDeltaTc", round3(bDtc));
                row.put("targetDeltaTc", round3(tDtc));
                row.put("deltaTcDiff", round3(tDtc - bDtc));
                row.put("baseExpNormal", round2(bExp));
                row.put("targetExpNormal", round2(tExp));
                row.put("expNormalDiff", round2(tExp - bExp));
                row.put("basePassed", bPass);
                row.put("targetPassed", tPass);
                deltas.add(row);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("baseRunId", baseManifest.getOrDefault("runId", baseRunId));
        out.put("targetRunId", targetManifest.getOrDefault("runId", targetRunId));
        out.put("baseConfigHash", baseManifest.getOrDefault("configHash", ""));
        out.put("targetConfigHash", targetManifest.getOrDefault("configHash", ""));
        out.put("configDiffs", configDiffs);
        out.put("summary", Map.of(
                "totalPairs", deltas.size(),
                "improvedCount", improved,
                "degradedCount", degraded,
                "baseGatesPassed", basePassCnt,
                "targetGatesPassed", targetPassCnt,
                "gatesDelta", targetPassCnt - basePassCnt
        ));
        out.put("deltas", deltas);
        return out;
    }

    // =========================================================================
    // 2. 2D Parameter Sensitivity Grid (Plateau Heatmap)
    // =========================================================================

    public static Map<String, Object> runSensitivityGrid(
            Path outputDir,
            InstrumentSpec spec,
            AlpharsixEngineConfig baseConfig,
            Path tickCsvOrNull,
            List<Bar> warmupBars,
            List<CalendarEvent> symbolNews,
            int demoHours,
            Timeframe targetTf,
            String xParam,
            List<Double> xValues,
            String yParam,
            List<Double> yValues
    ) throws IOException {
        if (xParam == null || xParam.isBlank() || xValues == null || xValues.isEmpty()) {
            throw new IllegalArgumentException("X 轴参数与取值列表不能为空");
        }
        List<Double> cleanX = xValues.stream().filter(v -> v != null && Double.isFinite(v)).limit(5).toList();
        List<Double> cleanY = (yParam != null && !yParam.isBlank() && yValues != null && !yValues.isEmpty())
                ? yValues.stream().filter(v -> v != null && Double.isFinite(v)).limit(5).toList()
                : List.of(0.0);
        boolean twoDim = yParam != null && !yParam.isBlank() && yValues != null && !yValues.isEmpty();
        if (cleanX.size() * cleanY.size() > MAX_GRID_CELLS) {
            throw new IllegalArgumentException("网格组合数不得超过 " + MAX_GRID_CELLS + " 组");
        }

        BrokerTimeConverter converter = new BrokerTimeConverter(
                baseConfig.getBrokerTimeZoneMode(),
                baseConfig.getBrokerFixedOffsetHours(),
                baseConfig.getBrokerCustomZoneId()
        );
        IndicatorConfig disabledInd = IndicatorConfig.defaults();
        disabledInd.setEnabled(false);

        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> cells = new ArrayList<>();
        Map<String, Object> bestCell = null;
        double bestScore = Double.NEGATIVE_INFINITY;

        for (int yi = 0; yi < cleanY.size(); yi++) {
            for (int xi = 0; xi < cleanX.size(); xi++) {
                double xv = cleanX.get(xi);
                double yv = cleanY.get(yi);
                AlpharsixEngineConfig cfg = deepCloneConfig(baseConfig);
                applyParam(cfg, xParam, xv);
                if (twoDim) {
                    applyParam(cfg, yParam, yv);
                }

                EngineRunMeta meta = EngineConfigLoader.createRunMeta(cfg, "GRID");
                try (MarketDataFeed feed = createFeed(spec, tickCsvOrNull, converter, cfg.getMarketGapResetSec(), demoHours)) {
                    SymbolBacktestPipeline.SymbolRunResult res = SymbolBacktestPipeline.run(
                            meta, spec, cfg, disabledInd, List.of(),
                            feed, warmupBars, symbolNews, null, 600);
                    AcceptanceEvaluator.TimeframeEvalResult eval = res.oosResults().get(targetTf);
                    double tp = eval != null ? eval.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND) : 0.0;
                    double cp = eval != null ? eval.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_CHOP) : 0.0;
                    double dtc = eval != null ? eval.separation().deltaTcAtr() : 0.0;
                    double exp = eval != null ? eval.quantSignalProbe().fixedNormal().netExpectancyUsd() : 0.0;
                    boolean passed = eval != null && eval.allGatesPassed();
                    int n = eval != null ? eval.sampleCount() : 0;

                    Map<String, Object> cell = new LinkedHashMap<>();
                    cell.put("xi", xi);
                    cell.put("yi", yi);
                    cell.put("xValue", xv);
                    cell.put("yValue", twoDim ? yv : null);
                    cell.put("trendPrecision", round4(tp));
                    cell.put("chopPrecision", round4(cp));
                    cell.put("deltaTcAtr", round3(dtc));
                    cell.put("netExpectancyNormal", round2(exp));
                    cell.put("allGatesPassed", passed);
                    cell.put("sampleCount", n);
                    cells.add(cell);

                    double composite = dtc * 2.0 + tp + cp + (passed ? 0.5 : 0.0);
                    if (composite > bestScore) {
                        bestScore = composite;
                        bestCell = cell;
                    }
                }
            }
        }

        // Plateau stability assessment: fraction of cells with positive deltaTcAtr
        long positiveCells = cells.stream().filter(c -> num(c.get("deltaTcAtr")) > 0.0).count();
        double plateauRatio = cells.isEmpty() ? 0.0 : (double) positiveCells / cells.size();

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("updatedAtUtcMs", System.currentTimeMillis());
        report.put("elapsedMs", System.currentTimeMillis() - t0);
        report.put("symbol", spec.symbol());
        report.put("timeframe", targetTf.name());
        report.put("sourceMode", tickCsvOrNull != null ? "CSV" : "SYNTHETIC");
        report.put("xParam", xParam);
        report.put("xValues", cleanX);
        report.put("yParam", twoDim ? yParam : "");
        report.put("yValues", twoDim ? cleanY : List.of());
        report.put("plateauRatio", round3(plateauRatio));
        report.put("bestCell", bestCell);
        report.put("cells", cells);

        writeAtomic(outputDir.resolve("grid_experiment_latest.json"), JSON.writeValueAsString(report));
        return report;
    }

    // =========================================================================
    // 3. Chronological K-Fold Rolling Walk-Forward Validation
    // =========================================================================

    public static Map<String, Object> runWalkForward(
            Path outputDir,
            InstrumentSpec spec,
            AlpharsixEngineConfig config,
            Path tickCsvOrNull,
            List<Bar> warmupBars,
            List<CalendarEvent> symbolNews,
            int demoHours,
            Timeframe targetTf,
            int folds
    ) throws IOException {
        int k = Math.max(2, Math.min(6, folds));
        BrokerTimeConverter converter = new BrokerTimeConverter(
                config.getBrokerTimeZoneMode(),
                config.getBrokerFixedOffsetHours(),
                config.getBrokerCustomZoneId()
        );

        long t0 = System.currentTimeMillis();
        DefaultMultiTimeframeEngine engine = new DefaultMultiTimeframeEngine(spec, config);
        if (warmupBars != null) {
            for (Bar b : warmupBars) {
                engine.seedHistoricalBar(b);
            }
        }

        CompactEvalSeries series = new CompactEvalSeries(targetTf == Timeframe.MICRO ? 65_536 : 4_096);
        final long[] lastMicroSec = {Long.MIN_VALUE};

        if (targetTf.isBarLevel()) {
            engine.setClosedBarListener(closedBar -> {
                if (closedBar.timeframe() != targetTf) return;
                TimeframeAlpharsixState st = engine.currentState(targetTf);
                if (!st.warmupComplete()) return;
                double atr20 = engine.currentBarAtr20(targetTf);
                MarketDirection h1Dir = engine.currentState(Timeframe.H1).direction();
                series.add(
                        closedBar.closeTimeUtcMs(),
                        closedBar.close(),
                        closedBar.high(),
                        closedBar.low(),
                        engine.currentSnapshot().spreadPips(),
                        Double.isFinite(atr20) ? atr20 : closedBar.range(),
                        st.alpharsix(),
                        st.direction(),
                        st.rangePosition(),
                        h1Dir,
                        false,
                        st.alpharsix()
                );
            });
        }

        try (MarketDataFeed feed = createFeed(spec, tickCsvOrNull, converter, config.getMarketGapResetSec(), demoHours)) {
            feed.streamTicks(tick -> {
                engine.onTick(tick);
                if (targetTf == Timeframe.MICRO) {
                    long sec = Math.floorDiv(tick.utcTimestampMs(), 1000L);
                    if (sec > lastMicroSec[0]) {
                        lastMicroSec[0] = sec;
                        TimeframeAlpharsixState ms = engine.currentState(Timeframe.MICRO);
                        if (ms.warmupComplete()) {
                            MarketDirection h1Dir = engine.currentState(Timeframe.H1).direction();
                            series.add(
                                    tick.utcTimestampMs(),
                                    tick.mid(), tick.mid(), tick.mid(),
                                    tick.spreadPips(),
                                    engine.currentMicroAtrBase(),
                                    ms.alpharsix(),
                                    ms.direction(),
                                    ms.rangePosition(),
                                    h1Dir,
                                    false,
                                    ms.alpharsix()
                            );
                        }
                    }
                }
            });
        }

        int total = series.size();
        int foldSize = Math.max(1, total / k);
        List<Map<String, Object>> foldRows = new ArrayList<>();
        int passedFolds = 0;
        double sumDtc = 0.0;
        List<Double> dtcList = new ArrayList<>();

        for (int i = 0; i < k; i++) {
            int start = i * foldSize;
            int end = (i == k - 1) ? total : Math.min(total, (i + 1) * foldSize);
            if (start >= end) continue;
            CompactEvalSeries slice = series.slice(start, end);
            AcceptanceEvaluator.TimeframeEvalResult res = AcceptanceEvaluator.evaluate(slice, targetTf, "WF_" + (i + 1), spec);
            double tp = res.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND);
            double cp = res.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_CHOP);
            double dtc = res.separation().deltaTcAtr();
            double exp = res.quantSignalProbe().fixedNormal().netExpectancyUsd();
            double pf = res.quantSignalProbe().fixedNormal().profitFactor();
            if (res.allGatesPassed()) passedFolds++;
            sumDtc += dtc;
            dtcList.add(dtc);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("fold", i + 1);
            row.put("label", "Fold-" + (i + 1));
            row.put("startUtcMs", slice.utcMs(0));
            row.put("endUtcMs", slice.utcMs(slice.size() - 1));
            row.put("sampleCount", slice.size());
            row.put("trendPrecision", round4(tp));
            row.put("chopPrecision", round4(cp));
            row.put("deltaTcAtr", round3(dtc));
            row.put("deltaTcPValue", round4(res.separation().deltaTcPValue()));
            row.put("netExpectancyNormal", round2(exp));
            row.put("profitFactor", round2(pf));
            row.put("allGatesPassed", res.allGatesPassed());
            foldRows.add(row);
        }

        double meanDtc = dtcList.isEmpty() ? 0.0 : sumDtc / dtcList.size();
        double var = 0.0;
        for (double v : dtcList) var += (v - meanDtc) * (v - meanDtc);
        double stdDtc = dtcList.size() > 1 ? Math.sqrt(var / dtcList.size()) : 0.0;
        long posFolds = dtcList.stream().filter(v -> v > 0.0).count();
        String rating = (posFolds == dtcList.size() && meanDtc > 0.10) ? "HIGH_STABILITY"
                : (posFolds >= Math.ceil(dtcList.size() * 0.66) ? "MODERATE" : "UNSTABLE");

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("updatedAtUtcMs", System.currentTimeMillis());
        report.put("elapsedMs", System.currentTimeMillis() - t0);
        report.put("symbol", spec.symbol());
        report.put("timeframe", targetTf.name());
        report.put("sourceMode", tickCsvOrNull != null ? "CSV" : "SYNTHETIC");
        report.put("totalSamples", total);
        report.put("foldsRequested", k);
        report.put("passedFolds", passedFolds);
        report.put("positiveDeltaTcFolds", posFolds);
        report.put("meanDeltaTcAtr", round3(meanDtc));
        report.put("stdDeltaTcAtr", round3(stdDtc));
        report.put("stabilityRating", rating);
        report.put("folds", foldRows);

        writeAtomic(outputDir.resolve("walk_forward_latest.json"), JSON.writeValueAsString(report));
        return report;
    }

    public static Map<String, Object> readLatestExperiment(Path path) {
        if (path == null || !Files.exists(path)) return Map.of();
        try {
            return JSON.readValue(path.toFile(), new TypeReference<>() {});
        } catch (Exception ex) {
            return Map.of();
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static MarketDataFeed createFeed(
            InstrumentSpec spec,
            Path tickCsvOrNull,
            BrokerTimeConverter converter,
            int gapResetSec,
            int demoHours
    ) {
        if (tickCsvOrNull != null && Files.exists(tickCsvOrNull)) {
            return new Mt5CsvTickFeed(tickCsvOrNull, spec, converter, gapResetSec);
        }
        return SyntheticTickFeed.defaultDemo(spec, Math.max(24, demoHours));
    }

    private static AlpharsixEngineConfig deepCloneConfig(AlpharsixEngineConfig base) throws IOException {
        String raw = JSON.writeValueAsString(base);
        return JSON.readValue(raw, AlpharsixEngineConfig.class);
    }

    private static void applyParam(AlpharsixEngineConfig cfg, String key, double val) {
        MicroAlpharsixConfig m = cfg.getMicro();
        BarAlpharsixConfig b = cfg.getBar();
        switch (key.trim()) {
            case "micro.trendEnterAtrRatio" -> m.setTrendEnterAtrRatio(val);
            case "micro.trendEnterEr30s" -> m.setTrendEnterEr30s(val);
            case "micro.trendEnterVolPct" -> m.setTrendEnterVolPct(val);
            case "micro.chopEnterAtrRatio" -> m.setChopEnterAtrRatio(val);
            case "micro.chopEnterEr30sMax" -> m.setChopEnterEr30sMax(val);
            case "micro.chopEnterFlipRateMin" -> m.setChopEnterFlipRateMin(val);
            case "bar.trendEnterAtrRatio" -> b.setTrendEnterAtrRatio(val);
            case "bar.trendEnterEr10" -> b.setTrendEnterEr10(val);
            case "bar.trendConfirmAdxStrong" -> b.setTrendConfirmAdxStrong(val);
            case "bar.chopEnterAtrRatio" -> b.setChopEnterAtrRatio(val);
            case "bar.chopEnterChopMin" -> b.setChopEnterChopMin(val);
            case "bar.rangeEnterAtrRatioMax" -> b.setRangeEnterAtrRatioMax(val);
            default -> throw new IllegalArgumentException("不支持的敏感性扫描参数: " + key);
        }
    }

    private static Path resolveRunDashDir(Path outputDir, String runId) {
        if (runId == null || runId.isBlank() || "active".equalsIgnoreCase(runId.trim())) {
            return outputDir.resolve("dashboard_data");
        }
        String clean = runId.trim();
        if (!clean.matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalArgumentException("非法的 runId: " + runId);
        }
        return outputDir.resolve("runs").resolve(clean).resolve("dashboard_data");
    }

    private static Map<String, String> loadFlattenedConfig(Path cfgFile) {
        if (!Files.exists(cfgFile)) return Map.of();
        try {
            Map<String, Object> raw = JSON.readValue(cfgFile.toFile(), new TypeReference<>() {});
            Map<String, String> flat = new TreeMap<>();
            flatten("", raw, flat);
            return flat;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static void flatten(String prefix, Object obj, Map<String, String> out) {
        if (obj instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String key = prefix.isEmpty() ? String.valueOf(e.getKey()) : prefix + "." + e.getKey();
                flatten(key, e.getValue(), out);
            }
        } else {
            out.put(prefix, String.valueOf(obj));
        }
    }

    private static void extractSymbolsFromManifest(Map<String, Object> manifest, Set<String> out) {
        if (manifest.get("symbols") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m && m.get("symbol") != null) {
                    out.add(String.valueOf(m.get("symbol")));
                }
            }
        }
    }

    private static Map<String, Object> readMetricsSafe(Path file) {
        if (!Files.exists(file)) return Map.of();
        try {
            return JSON.readValue(file.toFile(), new TypeReference<>() {});
        } catch (Exception ex) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static double num(Object o) {
        return o instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : 0.0;
    }

    private static double round2(double v) { return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0; }
    private static double round3(double v) { return Double.isFinite(v) ? Math.round(v * 1000.0) / 1000.0 : 0.0; }
    private static double round4(double v) { return Double.isFinite(v) ? Math.round(v * 10000.0) / 10000.0 : 0.0; }

    private static void writeAtomic(Path path, String content) throws IOException {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Path tmp = path.getParent().resolve("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
