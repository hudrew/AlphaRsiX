package com.quant.alpharsix.backtest.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.quant.alpharsix.ai.rag.HistoricalPatternMemoryStore;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.backtest.metrics.AiAttributionAnalyzer;
import com.quant.alpharsix.backtest.metrics.AlertQualityEvaluator;
import com.quant.alpharsix.backtest.metrics.CrossSymbolAnalyticsCalculator;
import com.quant.alpharsix.backtest.metrics.EmpiricalRagBuilder;
import com.quant.alpharsix.backtest.metrics.SessionSlicer;
import com.quant.alpharsix.backtest.signal.StandardHorizonSignalProbe;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.IndicatorSnapshot;
import com.quant.alpharsix.common.model.KeyLevelItem;
import com.quant.alpharsix.common.model.KeyLevelZone;
import com.quant.alpharsix.common.model.KeyLevelsSnapshot;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.OrderFlowBarSnapshot;
import com.quant.alpharsix.common.model.AlpharsixSegment;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.model.VolumeProfileBin;
import com.quant.alpharsix.common.model.VolumeProfileSnapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Exports standardized JSON data slices for the offline interactive alpharsix-dashboard (Section 8.2):
 * - dashboard_data/manifest.json
 * - dashboard_data/matrix_snapshots.json
 * - dashboard_data/<SYMBOL>/<TF>_bars_<slice>.json (date-sliced for MICRO/M1, full for M5~D1)
 * - dashboard_data/<SYMBOL>/ai_assessments.json
 * - dashboard_data/<SYMBOL>/metrics_summary.json
 */
public final class DashboardDataExporter {
    private static final DateTimeFormatter UTC_DATE_FMT =
            com.quant.alpharsix.common.util.UtcFormatters.UTC_DAY;
    private static final ObjectMapper EXPORT_MAPPER =
            com.quant.alpharsix.ai.util.JsonYamlMappers.json().copy()
                    .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);

    private DashboardDataExporter() {}

    public static void exportAll(
            Path dashboardDataDir,
            EngineRunMeta runMeta,
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            String aiMode
    ) throws IOException {
        Files.createDirectories(dashboardDataDir);
        ObjectMapper mapper = EXPORT_MAPPER;

        List<Map<String, Object>> symbolManifestList = new ArrayList<>();
        Map<Long, Map<String, Object>> alignedTimeline = new TreeMap<>();
        Map<String, Object> latestBySymbol = new LinkedHashMap<>();
        Map<String, Object> radarBySymbol = new LinkedHashMap<>();
        Map<String, Object> keyLevelsBySymbol = new LinkedHashMap<>();
        List<AlertSignal> allAlerts = new ArrayList<>();

        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            String sym = res.spec().symbol();
            Path symDir = dashboardDataDir.resolve(sym);
            Files.createDirectories(symDir);

            // 1. Export M1(MICRO) date-sliced JSONs (preventing huge 180k-bar single JSON lag)
            List<SymbolBacktestPipeline.BarWithFeatures> m1Bars = res.barsByTf().getOrDefault(Timeframe.M1, List.of());
            var dailyBars = res.barsByTf().getOrDefault(Timeframe.D1, List.of());
            Map<String, List<SymbolBacktestPipeline.BarWithFeatures>> m1ByDay = new TreeMap<>();
            for (SymbolBacktestPipeline.BarWithFeatures b : m1Bars) {
                String day = UTC_DATE_FMT.format(Instant.ofEpochMilli(b.bar().openTimeUtcMs()));
                m1ByDay.computeIfAbsent(day, k -> new ArrayList<>()).add(b);
            }
            List<String> selectedDays = selectMicroDays(m1ByDay);
            for (String day : selectedDays) {
                List<SymbolBacktestPipeline.BarWithFeatures> dayBars = m1ByDay.get(day);
                long dayStart = dayBars.get(0).bar().openTimeUtcMs();
                long dayEnd = dayBars.get(dayBars.size() - 1).bar().closeTimeUtcMs();
                List<AlpharsixSegment> segs = filterSegments(res.segmentsByTf().get(Timeframe.MICRO), dayStart, dayEnd);
                List<AiAlpharsixAssessment> dayAi = filterAi(res.aiAssessments(), Timeframe.MICRO, dayStart, dayEnd);
                Map<String, Object> payload = buildChartPayload(
                        sym, "MICRO", day, dayBars, segs, dayAi, res.segmentsByTf(), ChartReferenceLevels.wilderAtr14(dayBars), dailyBars, m1Bars,
                        res.volumeProfiles() != null ? res.volumeProfiles().get(Timeframe.MICRO) : null,
                        res.keyLevels() != null ? res.keyLevels().get(Timeframe.MICRO) : null);
                payload.put("runId", runMeta.runId());
                mapper.writeValue(symDir.resolve("MICRO_bars_" + day + ".json").toFile(), payload);
            }

            // 2. Export M5 ~ D1 full bar JSONs
            for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
                List<SymbolBacktestPipeline.BarWithFeatures> tfBars = res.barsByTf().getOrDefault(tf, List.of());
                List<AlpharsixSegment> segs = res.segmentsByTf().getOrDefault(tf, List.of());
                List<AiAlpharsixAssessment> tfAi = res.aiAssessments().stream()
                        .filter(a -> a.timeframe() == tf)
                        .toList();
                Map<String, Object> payload = buildChartPayload(
                        sym, tf.name(), "all", tfBars, segs, tfAi, res.segmentsByTf(), ChartReferenceLevels.wilderAtr14(tfBars), dailyBars, m1Bars,
                        res.volumeProfiles() != null ? res.volumeProfiles().get(tf) : null,
                        res.keyLevels() != null ? res.keyLevels().get(tf) : null);
                payload.put("runId", runMeta.runId());
                mapper.writeValue(symDir.resolve(tf.name() + "_bars_all.json").toFile(), payload);
            }

            // 3. Export AI assessments
            mapper.writeValue(symDir.resolve("ai_assessments.json").toFile(), res.aiAssessments());

            // 4. Export metrics_summary.json
            Map<String, Object> metricsSummary = buildMetricsSummary(res, runMeta);
            mapper.writeValue(symDir.resolve("metrics_summary.json").toFile(), metricsSummary);

            // 5. Collect matrix timeline snapshots (bucketed to 5-minute grid for clean multi-symbol alignment)
            for (MultiTimeframeSnapshot snap : res.sampledMatrixSnapshots()) {
                long bucketTs = (snap.utcTimestampMs() / 300_000L) * 300_000L;
                Map<String, Object> frame = alignedTimeline.computeIfAbsent(bucketTs, ts -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("utcMs", ts);
                    m.put("utcIso", Instant.ofEpochMilli(ts).toString());
                    m.put("symbols", new LinkedHashMap<String, Object>());
                    return m;
                });
                @SuppressWarnings("unchecked")
                Map<String, Object> symMap = (Map<String, Object>) frame.get("symbols");
                symMap.put(sym, serializeSnapshot(snap));
            }

            if (res.latestProvisionalSnapshot() != null) {
                latestBySymbol.put(sym, serializeSnapshot(res.latestProvisionalSnapshot()));
            }

            // 6. Collect latest indicator radar & live alerts
            Map<String, Object> tfRadar = new LinkedHashMap<>();
            if (res.latestIndicators() != null) {
                for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
                    IndicatorSnapshot ind = res.latestIndicators().get(tf);
                    if (ind == null) continue;
                    TimeframeAlpharsixState regSt = res.latestProvisionalSnapshot() != null
                            ? res.latestProvisionalSnapshot().states().get(tf) : null;
                    var cell = serializeRadarCell(ind, regSt);
                    addCausalFlow(cell, res, tf);
                    tfRadar.put(tf.name(), cell);
                }
            }
            radarBySymbol.put(sym, tfRadar);
            if (res.keyLevels() != null) {
                KeyLevelsSnapshot primaryKl = res.keyLevels().getOrDefault(
                        Timeframe.H1, res.keyLevels().getOrDefault(Timeframe.M15, res.keyLevels().get(Timeframe.MICRO)));
                if (primaryKl != null) {
                    keyLevelsBySymbol.put(sym, serializeKeyLevels(primaryKl));
                }
            }
            if (res.indicatorAlerts() != null) {
                allAlerts.addAll(res.indicatorAlerts());
            }

            // Manifest entry
            AcceptanceEvaluator.TimeframeEvalResult microOos = res.oosResults().get(Timeframe.MICRO);
            AcceptanceEvaluator.TimeframeEvalResult h1Oos = res.oosResults().get(Timeframe.H1);
            Map<String, Object> symMeta = new LinkedHashMap<>();
            symMeta.put("symbol", sym);
            symMeta.put("productionEvidence", ProductionEvidenceGate.assess(runMeta, res.dataQuality()));
            symMeta.put("assetClass", res.spec().assetClass().name());
            symMeta.put("profile", res.spec().profile().name());
            symMeta.put("pipSize", res.spec().pipSize());
            symMeta.put("microSlices", selectedDays);
            symMeta.put("totalEvents", res.events().size());
            symMeta.put("aiAssessmentsCount", res.aiAssessments().size());
            symMeta.put("microPass", microOos != null && microOos.allGatesPassed());
            symMeta.put("h1Pass", h1Oos != null && h1Oos.allGatesPassed());
            symbolManifestList.add(symMeta);
        }

        // Carry forward each symbol's latest snapshot across frames so minor feed offsets never leave blank cells
        List<Map<String, Object>> allFrames = new ArrayList<>(alignedTimeline.values());
        Map<String, Object> lastSeenBySym = new LinkedHashMap<>();
        for (Map<String, Object> frame : allFrames) {
            @SuppressWarnings("unchecked")
            Map<String, Object> symMap = (Map<String, Object>) frame.get("symbols");
            for (Map.Entry<String, Object> e : symMap.entrySet()) {
                lastSeenBySym.put(e.getKey(), e.getValue());
            }
            for (Map.Entry<String, Object> prev : lastSeenBySym.entrySet()) {
                symMap.putIfAbsent(prev.getKey(), prev.getValue());
            }
        }

        // Write matrix_snapshots.json (cap at 360 frames evenly sampled for snappy UI scrubbing)
        List<Map<String, Object>> compactFrames = downsampleFrames(allFrames, 360);
        Map<String, Object> matrixPayload = new LinkedHashMap<>();
        matrixPayload.put("runId", runMeta.runId());
        matrixPayload.put("tickProvenance", runMeta.tickProvenance().name());
        matrixPayload.put("microDegradedReason", runMeta.tickProvenance().microDegradedReason());
        matrixPayload.put("updatedAtUtcMs", System.currentTimeMillis());
        matrixPayload.put("frameCount", compactFrames.size());
        matrixPayload.put("latestBySymbol", latestBySymbol);
        matrixPayload.put("frames", compactFrames);
        mapper.writeValue(dashboardDataDir.resolve("matrix_snapshots.json").toFile(), matrixPayload);

        // Write indicators_radar.json
        Map<String, Object> radarPayload = new LinkedHashMap<>();
        radarPayload.put("runId", runMeta.runId());
        radarPayload.put("updatedAtUtcMs", System.currentTimeMillis());
        radarPayload.put("symbols", radarBySymbol);
        radarPayload.put("keyLevelsBySymbol", keyLevelsBySymbol);
        mapper.writeValue(dashboardDataDir.resolve("indicators_radar.json").toFile(), radarPayload);

        // Write alerts_live.json (newest first, capped to latest 250 alerts)
        allAlerts.sort(Comparator.comparingLong(AlertSignal::utcTimestampMs).reversed());
        List<AlertSignal> recentAlerts = allAlerts.size() > 250 ? allAlerts.subList(0, 250) : allAlerts;
        long highCount = recentAlerts.stream().filter(a -> "HIGH".equals(a.severity())).count();
        Map<String, Object> alertsPayload = new LinkedHashMap<>();
        alertsPayload.put("runId", runMeta.runId());
        alertsPayload.put("updatedAtUtcMs", System.currentTimeMillis());
        alertsPayload.put("totalCount", recentAlerts.size());
        alertsPayload.put("highCount", highCount);
        alertsPayload.put("alerts", recentAlerts);
        mapper.writeValue(dashboardDataDir.resolve("alerts_live.json").toFile(), alertsPayload);

        // Write alert_quality.json (F2: Post-hoc OOS evaluation of alert rules & alpharsix filter lift)
        AlertQualityEvaluator.AlertQualityReport alertQuality = AlertQualityEvaluator.evaluate(results);
        Map<String, Object> alertQualityPayload = new LinkedHashMap<>();
        alertQualityPayload.put("runId", runMeta.runId());
        alertQualityPayload.put("updatedAtUtcMs", System.currentTimeMillis());
        alertQualityPayload.put("splitType", "OOS");
        alertQualityPayload.put("report", alertQuality);
        mapper.writeValue(dashboardDataDir.resolve("alert_quality.json").toFile(), alertQualityPayload);

        // Write cross_symbol_analytics.json (F3: Currency Strength, Correlation Matrix & Opportunity Radar)
        CrossSymbolAnalyticsCalculator.CrossSymbolAnalyticsReport crossAnalytics =
                CrossSymbolAnalyticsCalculator.compute(results);
        Map<String, Object> crossPayload = new LinkedHashMap<>();
        crossPayload.put("runId", runMeta.runId());
        crossPayload.put("updatedAtUtcMs", System.currentTimeMillis());
        crossPayload.put("analytics", crossAnalytics);
        mapper.writeValue(dashboardDataDir.resolve("cross_symbol_analytics.json").toFile(), crossPayload);

        // Write ai_attribution.json & build zero-leakage In-Sample empirical RAG archetypes (F5)
        AiAttributionAnalyzer.AiAttributionReport aiAttr = AiAttributionAnalyzer.analyze(results);
        Map<String, Object> aiAttrPayload = new LinkedHashMap<>();
        aiAttrPayload.put("runId", runMeta.runId());
        aiAttrPayload.put("updatedAtUtcMs", System.currentTimeMillis());
        aiAttrPayload.put("attribution", aiAttr);
        mapper.writeValue(dashboardDataDir.resolve("ai_attribution.json").toFile(), aiAttrPayload);

        List<HistoricalPatternMemoryStore.PatternArchetype> empRag = EmpiricalRagBuilder.buildFromInSample(results);
        if (!empRag.isEmpty()) {
            Path parentOut = dashboardDataDir.getParent();
            if (parentOut != null) {
                HistoricalPatternMemoryStore.saveEmpiricalToJson(parentOut.resolve("rag_archetypes_is.json"), empRag);
            }
            HistoricalPatternMemoryStore.saveEmpiricalToJson(dashboardDataDir.resolve("rag_archetypes_is.json"), empRag);
        }

        // Write manifest.json
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("runId", runMeta.runId());
        manifest.put("tickProvenance", runMeta.tickProvenance().name());
        manifest.put("microDegradedReason", runMeta.tickProvenance().microDegradedReason());
        manifest.put("engineVersion", runMeta.engineVersion());
        manifest.put("configHash", runMeta.configHash());
        manifest.put("createdAtUtcMs", runMeta.createdAtUtcMs());
        manifest.put("updatedAtUtcMs", System.currentTimeMillis());
        manifest.put("aiMode", aiMode);
        manifest.put("alertCount", recentAlerts.size());
        manifest.put("timeframes", Timeframe.PUBLIC_TIMEFRAMES.stream().map(Enum::name).toList());
        manifest.put("symbols", symbolManifestList);
        mapper.writerWithDefaultPrettyPrinter().writeValue(dashboardDataDir.resolve("manifest.json").toFile(), manifest);

        // Persist config_snapshot.json for Dual-Run A/B Config Diff (F4)
        if (runMeta.configJson() != null && !runMeta.configJson().isBlank()) {
            Files.writeString(dashboardDataDir.resolve("config_snapshot.json"), runMeta.configJson());
        }
    }

    /**
     * Select up to 10 most recent trading days + Top-5 highest volatility days for M1/MICRO slices.
     */
    private static List<String> selectMicroDays(Map<String, List<SymbolBacktestPipeline.BarWithFeatures>> m1ByDay) {
        if (m1ByDay.size() <= 15) {
            return new ArrayList<>(m1ByDay.keySet());
        }
        List<String> allDays = new ArrayList<>(m1ByDay.keySet());
        List<String> selected = new ArrayList<>(allDays.subList(Math.max(0, allDays.size() - 10), allDays.size()));
        List<String> topVol = m1ByDay.entrySet().stream()
                .sorted(Comparator.comparingDouble((Map.Entry<String, List<SymbolBacktestPipeline.BarWithFeatures>> e) ->
                        e.getValue().stream().mapToDouble(b -> b.bar().range()).sum()).reversed())
                .limit(5)
                .map(Map.Entry::getKey)
                .toList();
        for (String d : topVol) {
            if (!selected.contains(d)) selected.add(d);
        }
        selected.sort(String::compareTo);
        return selected;
    }

    static Map<String, Object> buildChartPayload(
            String symbol,
            String tfName,
            String sliceName,
            List<SymbolBacktestPipeline.BarWithFeatures> bars,
            List<AlpharsixSegment> segments,
            List<AiAlpharsixAssessment> aiNotes,
            Map<Timeframe, List<AlpharsixSegment>> allSegments,
            Map<Long, Double> atr14,
            List<SymbolBacktestPipeline.BarWithFeatures> dailyBars,
            List<SymbolBacktestPipeline.BarWithFeatures> minuteBars,
            VolumeProfileSnapshot vpSnap,
            KeyLevelsSnapshot klSnap
    ) {
        List<Map<String, Object>> barRows = new ArrayList<>(bars.size());
        for (SymbolBacktestPipeline.BarWithFeatures b : bars) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("t", b.bar().openTimeUtcMs());
            row.put("ct", b.bar().closeTimeUtcMs());
            row.put("closed", b.bar().closed());
            row.put("o", b.bar().open());
            row.put("h", b.bar().high());
            row.put("l", b.bar().low());
            row.put("c", b.bar().close());
            row.put("alpharsix", b.alpharsix().name());
            row.put("dir", b.direction().name());
            row.put("conf", round3(b.confidence()));
            row.put("atrRatio", round3(b.atrRatio()));
            row.put("atr14", atr14.get(b.bar().openTimeUtcMs()));
            row.put("volPct", round3(b.volPercentile()));
            row.put("er", round3(b.efficiencyRatio()));
            row.put("pos", round3(b.rangePosition()));
            row.put("adx", Double.isNaN(b.adx()) ? null : round2(b.adx()));
            row.put("chop", Double.isNaN(b.choppinessIndex()) ? null : round2(b.choppinessIndex()));
            row.put("extra", round3(b.extraScore()));
            row.put("halt", b.executionHaltActive());
            IndicatorSnapshot ind = b.indicators();
            if (ind != null) {
                row.put("vol", round2(ind.volume()));
                row.put("volRatio", round2(ind.volumeRatio()));
                row.put("ema9", round5(ind.ema9()));
                row.put("ema21", round5(ind.ema21()));
                row.put("ema55", round5(ind.ema55()));
                row.put("ema200", round5(ind.ema200()));
                row.put("macd", round5(ind.macdLine()));
                row.put("macdSig", round5(ind.macdSignal()));
                row.put("macdHist", round5(ind.macdHist()));
                row.put("rsi", round2(ind.rsi14()));
                row.put("kdjK", round2(ind.kdjK()));
                row.put("kdjD", round2(ind.kdjD()));
                row.put("kdjJ", round2(ind.kdjJ()));
                row.put("bollUp", round5(ind.bollUpper()));
                row.put("bollMid", round5(ind.bollMid()));
                row.put("bollLow", round5(ind.bollLower()));
                row.put("vwap", round5(ind.vwap()));
            }
            OrderFlowBarSnapshot of = b.orderFlow();
            if (of != null) {
                row.put("ofDelta", round2(of.barDelta()));
                row.put("ofCvd", round2(of.cvd()));
                row.put("ofBuyRatio", round3(of.buyRatio()));
                row.put("ofMode", of.sourceMode());
                if (of.hasBomb()) {
                    row.put("bombDir", of.bombDirection());
                    row.put("bombInt", round2(of.bombIntensity()));
                    row.put("bombReason", of.bombReason());
                }
            }
            barRows.add(row);
        }

        // Higher-timeframe top ribbon segments (M15, H1, H4)
        Map<String, Object> ribbon = new LinkedHashMap<>();
        long rangeStart = bars.isEmpty() ? 0L : bars.get(0).bar().openTimeUtcMs();
        long rangeEnd = bars.isEmpty() ? Long.MAX_VALUE : bars.get(bars.size() - 1).bar().closeTimeUtcMs();
        for (Timeframe htf : List.of(Timeframe.M15, Timeframe.H1, Timeframe.H4)) {
            ribbon.put(htf.name(), filterSegments(allSegments.get(htf), rangeStart, rangeEnd));
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("symbol", symbol);
        payload.put("timeframe", tfName);
        payload.put("slice", sliceName);
        payload.put("bars", barRows);
        payload.put("segments", segments);
        payload.put("higherTfRibbon", ribbon);
        payload.put("aiAssessments", aiNotes);
        payload.put("volumeProfile", serializeVolumeProfile(vpSnap));
        payload.put("keyLevels", serializeKeyLevels(klSnap));
        var referenceLevels = ChartReferenceLevels.snapshot(bars, dailyBars, minuteBars);
        payload.put("referenceLevels", referenceLevels);
        payload.put("chartCalendar", "UTC_00_V2".equals(referenceLevels.tradingSession())
                ? "UTC_24H" : referenceLevels.tradingSession());
        payload.put("atr14Meta", ChartReferenceLevels.atr14Metadata());
        // No authenticated, source-scoped closure schedule is supplied by this exporter.
        // Never infer closedDateKeys from price gaps or the freshness heuristic.
        return payload;
    }

    private static Map<String, Object> serializeKeyLevels(KeyLevelsSnapshot kl) {
        if (kl == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("symbol", kl.symbol());
        m.put("timeframe", kl.timeframe().name());
        m.put("utcMs", kl.utcTimestampMs());
        m.put("referencePrice", round5(kl.referencePrice()));
        m.put("bullBearPivot", round5(kl.bullBearPivot()));
        m.put("atrEstimate", round5(kl.atrEstimate()));

        List<Map<String, Object>> zones = new ArrayList<>();
        if (kl.confluenceZones() != null) {
            for (KeyLevelZone z : kl.confluenceZones()) {
                Map<String, Object> zm = new LinkedHashMap<>();
                zm.put("lowPrice", round5(z.lowPrice()));
                zm.put("highPrice", round5(z.highPrice()));
                zm.put("centerPrice", round5(z.centerPrice()));
                zm.put("role", z.role());
                zm.put("strength", z.strength());
                zm.put("liquiditySweep", z.liquiditySweep());
                zm.put("summary", z.summary());
                zm.put("factors", z.factors());
                zones.add(zm);
            }
        }
        m.put("confluenceZones", zones);

        List<Map<String, Object>> sweeps = new ArrayList<>();
        if (kl.sweepZones() != null) {
            for (KeyLevelItem it : kl.sweepZones()) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("code", it.code());
                sm.put("label", it.label());
                sm.put("price", round5(it.price()));
                sm.put("role", it.role());
                sm.put("weight", it.weight());
                sweeps.add(sm);
            }
        }
        m.put("sweepZones", sweeps);

        List<Map<String, Object>> raw = new ArrayList<>();
        if (kl.rawLevels() != null) {
            for (KeyLevelItem it : kl.rawLevels()) {
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("code", it.code());
                rm.put("label", it.label());
                rm.put("category", it.category());
                rm.put("price", round5(it.price()));
                rm.put("role", it.role());
                rm.put("weight", it.weight());
                raw.add(rm);
            }
        }
        m.put("rawLevels", raw);
        return m;
    }

    private static Map<String, Object> serializeVolumeProfile(VolumeProfileSnapshot vp) {
        if (vp == null || vp.bins() == null || vp.bins().isEmpty()) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pocPrice", round5(vp.pocPrice()));
        m.put("vahPrice", round5(vp.vahPrice()));
        m.put("valPrice", round5(vp.valPrice()));
        m.put("totalVolume", round2(vp.totalVolume()));
        m.put("volumeSource", vp.volumeSource());
        List<Map<String, Object>> bins = new ArrayList<>(vp.bins().size());
        for (VolumeProfileBin b : vp.bins()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("low", round5(b.priceLow()));
            row.put("high", round5(b.priceHigh()));
            row.put("mid", round5(b.priceMid()));
            row.put("total", round2(b.totalVolume()));
            row.put("buy", round2(b.buyVolume()));
            row.put("sell", round2(b.sellVolume()));
            bins.add(row);
        }
        m.put("bins", bins);
        return m;
    }

    private static void addCausalFlow(Map<String, Object> cell, SymbolBacktestPipeline.SymbolRunResult res, Timeframe tf) {
        var snapshot = res.latestProvisionalSnapshot();
        if (snapshot == null || res.barsByTf() == null) return;
        var bars = res.barsByTf().getOrDefault(tf == Timeframe.MICRO ? Timeframe.M1 : tf, List.of());
        for (int i = bars.size() - 1; i >= 0; i--) {
            var bar = bars.get(i);
            if (bar.bar().closeTimeUtcMs() > snapshot.utcTimestampMs()) continue;
            var flow = bar.orderFlow();
            if (flow != null && flow.utcTimestampMs() > 0 && flow.utcTimestampMs() <= snapshot.utcTimestampMs()
                    && Double.isFinite(flow.buyRatio()) && flow.buyRatio() >= 0 && flow.buyRatio() <= 1
                    && (flow.buyVolume() > 0 || flow.sellVolume() > 0)) {
                cell.put("flowUtcMs", flow.utcTimestampMs());
                cell.put("flowBuyRatio", round3(flow.buyRatio()));
                cell.put("flowSourceMode", flow.sourceMode());
            }
            return;
        }
    }

    private static Map<String, Object> serializeRadarCell(IndicatorSnapshot ind, TimeframeAlpharsixState regSt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("utcMs", ind.utcTimestampMs());
        m.put("close", round5(ind.closePrice()));
        m.put("volumeRatio", round2(ind.volumeRatio()));
        m.put("ema9", round5(ind.ema9()));
        m.put("ema21", round5(ind.ema21()));
        m.put("ema55", round5(ind.ema55()));
        m.put("ema200", round5(ind.ema200()));
        m.put("emaAlignment", ind.emaAlignment());
        m.put("macdLine", round5(ind.macdLine()));
        m.put("macdSignal", round5(ind.macdSignal()));
        m.put("macdHist", round5(ind.macdHist()));
        m.put("rsi14", round2(ind.rsi14()));
        m.put("kdjK", round2(ind.kdjK()));
        m.put("kdjD", round2(ind.kdjD()));
        m.put("kdjJ", round2(ind.kdjJ()));
        m.put("bollUpper", round5(ind.bollUpper()));
        m.put("bollMid", round5(ind.bollMid()));
        m.put("bollLower", round5(ind.bollLower()));
        m.put("bollWidthPct", round3(ind.bollWidthPct()));
        m.put("bollSqueeze", ind.bollSqueeze());
        m.put("vwap", round5(ind.vwap()));
        m.put("pocPrice", round5(ind.pocPrice()));
        m.put("vahPrice", round5(ind.vahPrice()));
        m.put("valPrice", round5(ind.valPrice()));
        m.put("warmedUp", ind.warmedUp());
        if (regSt != null) {
            m.put("alpharsix", regSt.alpharsix().name());
            m.put("dir", regSt.direction().name());
        }
        return m;
    }

    private static Map<String, Object> buildMetricsSummary(SymbolBacktestPipeline.SymbolRunResult res, EngineRunMeta runMeta) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("symbol", res.spec().symbol());
        root.put("profile", res.spec().profile().name());
        root.put("dataQuality", res.dataQuality());
        root.put("evaluationCutUtcMs", res.evaluationCutUtcMs());
        root.put("evaluationSplitPolicy", "SHARED_UTC_PURGE_EMBARGO");
        root.put("productionEvidence", ProductionEvidenceGate.assess(runMeta, res.dataQuality()));

        Map<String, Object> oosMap = new LinkedHashMap<>();
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            AcceptanceEvaluator.TimeframeEvalResult r = res.oosResults().get(tf);
            if (r == null) continue;
            Map<String, Object> tfObj = new LinkedHashMap<>();
            tfObj.put("sampleCount", r.sampleCount());
            tfObj.put("diagnosticOnly", r.diagnosticOnly());
            tfObj.put("allGatesPassed", r.allGatesPassed());
            tfObj.put("gates", r.gates());
            tfObj.put("confusionLabels", List.of("HIGH_VOL_TREND", "HIGH_VOL_CHOP", "NORMAL_MOMENTUM", "LOW_VOL_RANGE", "HALT"));
            tfObj.put("confusionMatrix", r.confusionMatrix().rawMatrix());
            tfObj.put("trendPrecision", round4(r.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND)));
            tfObj.put("directionalTrendPrecision", r.directionalTrendPredictions() == 0
                    ? null : round4(r.directionalTrendPrecision()));
            tfObj.put("directionalTrendHits", r.directionalTrendHits());
            tfObj.put("directionalTrendPredictions", r.directionalTrendPredictions());
            tfObj.put("chopPrecision", round4(r.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_CHOP)));
            tfObj.put("aiTrendPrecision", round4(r.aiConfusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND)));
            tfObj.put("aiChopPrecision", round4(r.aiConfusionMatrix().precision(MarketAlpharsix.HIGH_VOL_CHOP)));
            tfObj.put("trendOppFalseRate", round4(r.confusionMatrix().trendOppositeFalseAlarmRate()));
            tfObj.put("chopOppFalseRate", round4(r.confusionMatrix().chopOppositeFalseAlarmRate()));
            tfObj.put("trendEpisodes", r.trendEpisodes());
            tfObj.put("chopEpisodes", r.chopEpisodes());
            tfObj.put("flipRate", round3(r.flipRate()));
            tfObj.put("separation", r.separation());
            tfObj.put("haltToxicity", r.haltToxicity());
            tfObj.put("quantSignalProbe", serializeProbe(r.quantSignalProbe()));
            tfObj.put("aiSignalProbe", serializeProbe(r.aiSignalProbe()));
            tfObj.put("baseline", r.baseline());
            oosMap.put(tf.name(), tfObj);
        }
        root.put("oos", oosMap);
        return root;
    }

    private static Map<String, Object> serializeProbe(StandardHorizonSignalProbe.SignalProbeResult p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fixedZero", p.fixedZero());
        m.put("fixedNormal", p.fixedNormal());
        m.put("fixedStress", p.fixedStress());
        m.put("barrierNormal", p.barrierNormal());
        Map<String, Object> sess = new LinkedHashMap<>();
        for (Map.Entry<SessionSlicer.UtcSession, StandardHorizonSignalProbe.SlippageTierStats> e : p.sessionNormalStats().entrySet()) {
            sess.put(e.getKey().name(), e.getValue());
        }
        m.put("sessions", sess);
        return m;
    }

    private static Map<String, Object> serializeSnapshot(MultiTimeframeSnapshot snap) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("utcMs", snap.utcTimestampMs());
        m.put("utcIso", snap.utcTimestampMs() > 0 ? Instant.ofEpochMilli(snap.utcTimestampMs()).toString() : "");
        m.put("mid", snap.latestMid());
        m.put("spreadPips", round2(snap.spreadPips()));
        m.put("executionHaltActive", snap.executionHaltActive());
        m.put("haltReason", snap.haltReason());
        m.put("microAlignmentScore", snap.microAlignmentScore());
        m.put("intradayAlignmentScore", snap.intradayAlignmentScore());
        m.put("macroAlignmentScore", snap.macroAlignmentScore());
        m.put("overallAlignmentScore", snap.overallAlignmentScore());
        m.put("summaryBadge", snap.summaryBadge());
        m.put("tickProvenance", snap.tickProvenance().name());
        m.put("microDegradedReason", snap.tickProvenance().microDegradedReason());

        Map<String, Object> states = new LinkedHashMap<>();
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            TimeframeAlpharsixState s = snap.states().get(tf);
            if (s == null) continue;
            Map<String, Object> st = new LinkedHashMap<>();
            st.put("alpharsix", s.alpharsix().name());
            st.put("dir", s.direction().name());
            st.put("conf", round2(s.confidence()));
            st.put("warmup", s.warmupComplete());
            st.put("barConfirmed", s.barConfirmed());
            st.put("sinceMs", s.alpharsixSinceUtcMs());
            st.put("atrRatio", round2(s.atrRatio()));
            st.put("volPct", round2(s.volPercentile()));
            st.put("er", round2(s.efficiencyRatio()));
            st.put("pos", round2(s.rangePosition()));
            st.put("adx", Double.isNaN(s.adx()) ? null : round2(s.adx()));
            st.put("chop", Double.isNaN(s.choppinessIndex()) ? null : round2(s.choppinessIndex()));
            st.put("extra", round2(s.extraScore()));
            st.put("reason", s.reasonCode());
            states.put(tf.name(), st);
        }
        m.put("states", states);
        return m;
    }

    private static List<AlpharsixSegment> filterSegments(List<AlpharsixSegment> all, long startMs, long endMs) {
        if (all == null || all.isEmpty()) return List.of();
        return all.stream()
                .filter(s -> s.endUtcMs() >= startMs && s.startUtcMs() <= endMs)
                .toList();
    }

    private static List<AiAlpharsixAssessment> filterAi(List<AiAlpharsixAssessment> all, Timeframe tf, long startMs, long endMs) {
        if (all == null || all.isEmpty()) return List.of();
        return all.stream()
                .filter(a -> a.timeframe() == tf && a.utcTimestampMs() >= startMs && a.utcTimestampMs() <= endMs)
                .toList();
    }

    private static List<Map<String, Object>> downsampleFrames(List<Map<String, Object>> frames, int maxCount) {
        if (frames.size() <= maxCount) return frames;
        List<Map<String, Object>> out = new ArrayList<>(maxCount);
        double step = (double) (frames.size() - 1) / (maxCount - 1);
        for (int i = 0; i < maxCount; i++) {
            out.add(frames.get((int) Math.round(i * step)));
        }
        return out;
    }

    private static double round2(double v) { return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0; }
    private static double round3(double v) { return Double.isFinite(v) ? Math.round(v * 1000.0) / 1000.0 : 0.0; }
    private static double round4(double v) { return Double.isFinite(v) ? Math.round(v * 10000.0) / 10000.0 : 0.0; }
    private static double round5(double v) { return Double.isFinite(v) ? Math.round(v * 100000.0) / 100000.0 : 0.0; }
}
