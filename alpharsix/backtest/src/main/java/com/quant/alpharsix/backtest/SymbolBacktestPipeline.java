package com.quant.alpharsix.backtest;

import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.labeler.EvaluationTimeSplit;
import com.quant.alpharsix.backtest.metrics.AlertQualityEvaluator;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.enums.DailyRolloverMode;
import com.quant.alpharsix.common.model.AiNewsImpact;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.TradingSession;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.DataQualityStats;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.IndicatorSnapshot;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.KeyLevelsSnapshot;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.OrderFlowBarSnapshot;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.AlpharsixSegment;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.model.VolumeProfileSnapshot;
import com.quant.alpharsix.common.spi.AlertNotifier;
import com.quant.alpharsix.common.spi.MarketDataFeed;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * End-to-end streaming replay pipeline for a single instrument:
 * - Zero-boxing CompactEvalSeries (SoA primitive arrays) & bounded M1 day retention (prevents OOM on 6-month ticks)
 * - Exact post-close bar state alignment (zero 1-bar lag)
 * - Running segment MFE/MAE ATR calculation
 * - Low-frequency AI triggers on BOTH gray-zone transitions AND high-TF bar closes (M15 ~ D1) + news impact
 */
public final class SymbolBacktestPipeline {
    private static final DateTimeFormatter UTC_DAY_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    private static final int MAX_RETAINED_M1_DAYS = 20;

    public record BarWithFeatures(
            Bar bar,
            MarketAlpharsix alpharsix,
            MarketDirection direction,
            double confidence,
            double atrRatio,
            double volPercentile,
            double efficiencyRatio,
            double rangePosition,
            double adx,
            double choppinessIndex,
            double extraScore,
            boolean executionHaltActive,
            String reasonCode,
            IndicatorSnapshot indicators,
            OrderFlowBarSnapshot orderFlow
    ) {}

    public record SymbolRunResult(
            InstrumentSpec spec,
            DataQualityStats dataQuality,
            List<AlpharsixEvent> events,
            Map<Timeframe, List<AlpharsixSegment>> segmentsByTf,
            Map<Timeframe, List<BarWithFeatures>> barsByTf,
            List<MultiTimeframeSnapshot> sampledMatrixSnapshots,
            MultiTimeframeSnapshot latestProvisionalSnapshot,
            List<AiAlpharsixAssessment> aiAssessments,
            List<AiNewsImpact> aiNewsImpacts,
            Map<Timeframe, AcceptanceEvaluator.TimeframeEvalResult> inSampleResults,
            Map<Timeframe, AcceptanceEvaluator.TimeframeEvalResult> oosResults,
            Map<Timeframe, Long> oosStartUtcMs,
            Map<Timeframe, IndicatorSnapshot> latestIndicators,
            Map<Timeframe, VolumeProfileSnapshot> volumeProfiles,
            Map<Timeframe, KeyLevelsSnapshot> keyLevels,
            List<AlertSignal> indicatorAlerts,
            Long evaluationCutUtcMs,
            AlertQualityEvaluator.SymbolObservations alertQualityObservations
    ) {
        public SymbolRunResult(InstrumentSpec spec, DataQualityStats dataQuality, List<AlpharsixEvent> events,
                Map<Timeframe, List<AlpharsixSegment>> segmentsByTf, Map<Timeframe, List<BarWithFeatures>> barsByTf,
                List<MultiTimeframeSnapshot> sampledMatrixSnapshots, MultiTimeframeSnapshot latestProvisionalSnapshot,
                List<AiAlpharsixAssessment> aiAssessments, List<AiNewsImpact> aiNewsImpacts,
                Map<Timeframe, AcceptanceEvaluator.TimeframeEvalResult> inSampleResults,
                Map<Timeframe, AcceptanceEvaluator.TimeframeEvalResult> oosResults, Map<Timeframe, Long> oosStartUtcMs,
                Map<Timeframe, IndicatorSnapshot> latestIndicators, Map<Timeframe, VolumeProfileSnapshot> volumeProfiles,
                Map<Timeframe, KeyLevelsSnapshot> keyLevels, List<AlertSignal> indicatorAlerts) {
            this(spec, dataQuality, events, segmentsByTf, barsByTf, sampledMatrixSnapshots, latestProvisionalSnapshot,
                    aiAssessments, aiNewsImpacts, inSampleResults, oosResults, oosStartUtcMs, latestIndicators,
                    volumeProfiles, keyLevels, indicatorAlerts, null, null);
        }
    }

    private static boolean isFreshAssessment(AiAlpharsixAssessment assessment, long decisionMs, long maxAgeMs) {
        return assessment != null && assessment.aiAlpharsix() != null
                && !"mock_fallback".equalsIgnoreCase(assessment.provider())
                && assessment.utcTimestampMs() <= decisionMs
                && decisionMs - assessment.utcTimestampMs() <= maxAgeMs;
    }

    public static SymbolRunResult run(
            EngineRunMeta runMeta,
            InstrumentSpec spec,
            AlpharsixEngineConfig engineConfig,
            MarketDataFeed feed,
            List<Bar> warmupSeedBars,
            List<CalendarEvent> symbolNewsEvents,
            HybridAiAlpharsixAdvisor aiAdvisor,
            int matrixSampleIntervalSec
    ) {
        return run(runMeta, spec, engineConfig, IndicatorConfig.defaults(), List.of(),
                feed, warmupSeedBars, symbolNewsEvents, aiAdvisor, matrixSampleIntervalSec);
    }

    public static SymbolRunResult run(
            EngineRunMeta runMeta,
            InstrumentSpec spec,
            AlpharsixEngineConfig engineConfig,
            IndicatorConfig indicatorConfig,
            List<AlertNotifier> alertNotifiers,
            MarketDataFeed feed,
            List<Bar> warmupSeedBars,
            List<CalendarEvent> symbolNewsEvents,
            HybridAiAlpharsixAdvisor aiAdvisor,
            int matrixSampleIntervalSec
    ) {
        AlpharsixEngineConfig config = engineConfig != null ? engineConfig : AlpharsixEngineConfig.defaults();
        DefaultMultiTimeframeEngine engine = new DefaultMultiTimeframeEngine(spec, config);
        TradingSession session = config.resolveFor(spec).dailyRolloverMode() == DailyRolloverMode.UTC_MIDNIGHT
                ? TradingSession.UTC_00_V2 : TradingSession.NY_17_V2;
        StreamingIndicatorEngine indicatorEngine = new StreamingIndicatorEngine(spec, indicatorConfig, alertNotifiers, session);
        if (warmupSeedBars != null) {
            for (Bar b : warmupSeedBars) {
                engine.seedHistoricalBar(b);
                indicatorEngine.seedHistoricalBar(b);
            }
        }

        List<AlpharsixEvent> allEvents = new ArrayList<>();
        Map<Timeframe, List<AlpharsixSegment>> segmentsByTf = new EnumMap<>(Timeframe.class);
        Map<Timeframe, List<BarWithFeatures>> barsByTf = new EnumMap<>(Timeframe.class);
        Map<Timeframe, CompactEvalSeries> evalSeriesByTf = new EnumMap<>(Timeframe.class);
        Map<Timeframe, OpenSegment> openSegments = new EnumMap<>(Timeframe.class);

        // Bounded M1 retention by UTC day (prevents 180k M1 BarWithFeatures objects piling up over 6 months)
        TreeMap<String, List<BarWithFeatures>> boundedM1ByDay = new TreeMap<>();
        TreeMap<String, Double> m1DayTotalRange = new TreeMap<>();

        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            segmentsByTf.put(tf, new ArrayList<>());
            evalSeriesByTf.put(tf, new CompactEvalSeries(tf == Timeframe.MICRO ? 65_536 : 4_096));
        }
        for (Timeframe tf : Timeframe.AGGREGATED_BAR_TIMEFRAMES) {
            barsByTf.put(tf, new ArrayList<>());
        }

        List<MultiTimeframeSnapshot> matrixSnapshots = new ArrayList<>();
        List<AiAlpharsixAssessment> aiAssessments = new ArrayList<>();
        List<AiNewsImpact> aiNewsImpacts = new ArrayList<>();

        if (aiAdvisor != null && symbolNewsEvents != null) {
            for (CalendarEvent ce : symbolNewsEvents) {
                aiNewsImpacts.add(aiAdvisor.evaluateNewsImpact(ce, spec));
            }
        }

        final long[] lastMicroEvalSec = {Long.MIN_VALUE};
        final long[] lastMatrixSampleSec = {Long.MIN_VALUE};
        final int[] newsCursor = {0};
        final boolean[] newsActiveState = {false};
        final long[] lastAiCallUtcMs = {Long.MIN_VALUE};
        final AiAlpharsixAssessment[] latestMicroAi = {null};
        final Map<Timeframe, AiAlpharsixAssessment> latestBarAi = new EnumMap<>(Timeframe.class);

        // Listener runs strictly AFTER detector updates (zero 1-bar lag)
        engine.setClosedBarListener(closedBar -> {
            Timeframe tf = closedBar.timeframe();
            TimeframeAlpharsixState st = (tf == Timeframe.M1)
                    ? engine.currentState(Timeframe.MICRO)
                    : engine.currentState(tf);
            boolean haltActive = engine.currentState(Timeframe.MICRO).alpharsix() == MarketAlpharsix.HALT;
            IndicatorSnapshot indSnap = indicatorEngine.onClosedBar(closedBar, st.alpharsix(), st.direction(), haltActive);
            OrderFlowBarSnapshot ofSnap = indicatorEngine.latestOrderFlow(tf);

            BarWithFeatures bwf = new BarWithFeatures(
                    closedBar,
                    st.alpharsix(),
                    st.direction(),
                    st.confidence(),
                    st.atrRatio(),
                    st.volPercentile(),
                    st.efficiencyRatio(),
                    st.rangePosition(),
                    st.adx(),
                    st.choppinessIndex(),
                    st.extraScore(),
                    haltActive,
                    st.reasonCode(),
                    indSnap,
                    ofSnap
            );

            if (tf == Timeframe.M1) {
                String dayKey = UTC_DAY_FMT.format(Instant.ofEpochMilli(closedBar.openTimeUtcMs()));
                boundedM1ByDay.computeIfAbsent(dayKey, k -> new ArrayList<>(1440)).add(bwf);
                m1DayTotalRange.merge(dayKey, closedBar.range(), Double::sum);
                if (boundedM1ByDay.size() > MAX_RETAINED_M1_DAYS) {
                    evictLowestVolatilityOldM1Day(boundedM1ByDay, m1DayTotalRange);
                }
            } else {
                barsByTf.get(tf).add(bwf);
            }

            // High-TF Bar Close AI trigger (M15/M30/H1/H4/D1 even without a alpharsix flip)
            if (aiAdvisor != null && tf.isBarLevel() && st.warmupComplete()) {
                MultiTimeframeSnapshot snap = engine.currentSnapshot();
                if (aiAdvisor.shouldTriggerForEvent(snap, tf, true)
                        && (lastAiCallUtcMs[0] == Long.MIN_VALUE
                        || closedBar.closeTimeUtcMs() - lastAiCallUtcMs[0] >= 900_000L)) {
                    List<BarWithFeatures> tfList = barsByTf.get(tf);
                    int from = Math.max(0, tfList.size() - 20);
                    List<Bar> recent = new ArrayList<>(tfList.size() - from);
                    for (int i = from; i < tfList.size(); i++) recent.add(tfList.get(i).bar());
                    AiAlpharsixAssessment assessment = aiAdvisor.assessAlpharsix(snap, tf, recent);
                    aiAssessments.add(assessment);
                    latestBarAi.put(tf, assessment);
                    lastAiCallUtcMs[0] = closedBar.closeTimeUtcMs();
                }
            }

            // Record bar-level evaluation point into primitive CompactEvalSeries
            if (tf.isBarLevel() && st.warmupComplete()) {
                double atr20 = engine.currentBarAtr20(tf);
                MarketDirection h1Dir = engine.currentState(Timeframe.H1).direction();
                AiAlpharsixAssessment barAi = latestBarAi.get(tf);
                boolean aiFresh = isFreshAssessment(barAi, closedBar.closeTimeUtcMs(), tf.durationMs());
                boolean aiVeto = aiFresh && barAi.vetoRecommended();
                MarketAlpharsix aiEff = aiFresh && st.alpharsix() != MarketAlpharsix.HALT
                        ? barAi.aiAlpharsix() : st.alpharsix();
                evalSeriesByTf.get(tf).add(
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
                        aiVeto,
                        aiEff
                );
            }
        });

        // The evaluation cut is derived from streamed source time, not from per-timeframe row counts.
        long[] evaluationSpan = {Long.MAX_VALUE, Long.MIN_VALUE};
        feed.streamTicks(tick -> {
            long ts = tick.utcTimestampMs();
            if (evaluationSpan[0] == Long.MAX_VALUE) evaluationSpan[0] = ts;
            evaluationSpan[1] = ts;

            // Update news blackout from pre-sorted symbol news list
            if (symbolNewsEvents != null && !symbolNewsEvents.isEmpty()) {
                while (newsCursor[0] < symbolNewsEvents.size()
                        && symbolNewsEvents.get(newsCursor[0]).blackoutEndUtcMs() < ts) {
                    newsCursor[0]++;
                }
                boolean inBlackout = false;
                String evName = null;
                if (newsCursor[0] < symbolNewsEvents.size()) {
                    CalendarEvent ce = symbolNewsEvents.get(newsCursor[0]);
                    if (ce.isInBlackout(ts)) {
                        inBlackout = true;
                        evName = ce.eventName();
                    }
                }
                if (inBlackout != newsActiveState[0]) {
                    newsActiveState[0] = inBlackout;
                    engine.updateNewsBlackout(ts, inBlackout, evName);
                }
            }

            List<AlpharsixEvent> tickEvents = engine.onTick(tick);

            // Update running MFE/MAE excursions for all currently open segments
            for (OpenSegment os : openSegments.values()) {
                if (os != null) {
                    os.updateExcursion(tick.mid());
                }
            }

            if (!tickEvents.isEmpty()) {
                allEvents.addAll(tickEvents);
                MultiTimeframeSnapshot snap = engine.currentSnapshot();
                for (AlpharsixEvent ev : tickEvents) {
                    double segAtr = ev.timeframe() == Timeframe.MICRO
                            ? engine.currentMicroAtrBase()
                            : engine.currentBarAtr20(ev.timeframe());
                    updateSegment(runMeta.runId(), openSegments, segmentsByTf.get(ev.timeframe()), ev,
                            Double.isFinite(segAtr) && segAtr > 0 ? segAtr : spec.pipSize());

                    // Gray-zone / macro-conflict AI review
                    if (aiAdvisor != null
                            && aiAdvisor.shouldTriggerForEvent(snap, ev.timeframe(), ev.timeframe().isBarLevel())
                            && (lastAiCallUtcMs[0] == Long.MIN_VALUE || ts - lastAiCallUtcMs[0] >= 300_000L)) {
                        List<Bar> recentBars = recentBarsFor(ev.timeframe(), boundedM1ByDay, barsByTf);
                        AiAlpharsixAssessment assessment = aiAdvisor.assessAlpharsix(snap, ev.timeframe(), recentBars);
                        aiAssessments.add(assessment);
                        lastAiCallUtcMs[0] = ts;
                        if (ev.timeframe() == Timeframe.MICRO) {
                            latestMicroAi[0] = assessment;
                        } else {
                            latestBarAi.put(ev.timeframe(), assessment);
                        }
                    }
                }
            }

            long sec = Math.floorDiv(ts, 1000L);
            if (sec > lastMicroEvalSec[0]) {
                lastMicroEvalSec[0] = sec;
                TimeframeAlpharsixState ms = engine.currentState(Timeframe.MICRO);
                if (ms.warmupComplete()) {
                    MarketDirection h1Dir = engine.currentState(Timeframe.H1).direction();
                    AiAlpharsixAssessment mAi = latestMicroAi[0];
                    boolean aiFresh = isFreshAssessment(mAi, ts, 300_000L);
                    boolean aiVeto = aiFresh && mAi.vetoRecommended();
                    MarketAlpharsix aiEff = aiFresh && ms.alpharsix() != MarketAlpharsix.HALT
                            ? mAi.aiAlpharsix() : ms.alpharsix();
                    evalSeriesByTf.get(Timeframe.MICRO).add(
                            ts, tick.mid(), tick.mid(), tick.mid(), tick.spreadPips(),
                            engine.currentMicroAtrBase(),
                            ms.alpharsix(), ms.direction(), ms.rangePosition(), h1Dir,
                            aiVeto, aiEff
                    );
                }
            }

            if (lastMatrixSampleSec[0] == Long.MIN_VALUE || sec - lastMatrixSampleSec[0] >= matrixSampleIntervalSec) {
                lastMatrixSampleSec[0] = sec;
                matrixSnapshots.add(engine.currentSnapshot().withTickProvenance(runMeta.tickProvenance()));
            }
        });

        // Flatten bounded M1 retained days into barsByTf(M1)
        List<BarWithFeatures> retainedM1 = new ArrayList<>();
        for (List<BarWithFeatures> dayList : boundedM1ByDay.values()) {
            retainedM1.addAll(dayList);
        }
        barsByTf.put(Timeframe.M1, retainedM1);

        // Close open segments at final timestamp with MFE/MAE populated
        MultiTimeframeSnapshot finalSnap = engine.currentSnapshot().withTickProvenance(runMeta.tickProvenance());
        MultiTimeframeSnapshot finalProvisionalSnap = engine.provisionalSnapshot().withTickProvenance(runMeta.tickProvenance());
        for (Map.Entry<Timeframe, OpenSegment> entry : openSegments.entrySet()) {
            OpenSegment os = entry.getValue();
            if (os != null && finalSnap.utcTimestampMs() >= os.startUtcMs) {
                segmentsByTf.get(entry.getKey()).add(os.close(runMeta.runId(), finalSnap.utcTimestampMs(), finalSnap.latestMid()));
            }
        }

        // Split IS / OOS on CompactEvalSeries and evaluate all 8 public timeframes
        Long evaluationCut = EvaluationTimeSplit.cut(evaluationSpan[0], evaluationSpan[1],
                engineConfig.getInSampleRatio());
        Map<Timeframe, AcceptanceEvaluator.TimeframeEvalResult> isResults = new EnumMap<>(Timeframe.class);
        Map<Timeframe, AcceptanceEvaluator.TimeframeEvalResult> oosResults = new EnumMap<>(Timeframe.class);
        Map<Timeframe, Long> oosStarts = new EnumMap<>(Timeframe.class);

        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            CompactEvalSeries series = evalSeriesByTf.get(tf);
            EvaluationTimeSplit.Slices slices = EvaluationTimeSplit.partition(series, tf, evaluationCut);
            CompactEvalSeries isSlice = slices.inSample();
            CompactEvalSeries oosSlice = slices.outOfSample();
            if (!oosSlice.isEmpty()) {
                oosStarts.put(tf, oosSlice.utcMs(0));
            }

            isResults.put(tf, AcceptanceEvaluator.evaluate(isSlice, tf, "IS", spec));
            oosResults.put(tf, AcceptanceEvaluator.evaluate(oosSlice, tf, "OOS", spec));
        }

        DataQualityStats dq = extractDataQuality(feed, spec);
        List<AlertSignal> alerts = indicatorEngine.emittedAlerts();
        var alertObservations = AlertQualityEvaluator.evaluateSymbol(spec, alerts, oosStarts, barsByTf,
                evalSeriesByTf.get(Timeframe.MICRO));
        return new SymbolRunResult(
                spec, dq, allEvents, segmentsByTf, barsByTf,
                matrixSnapshots, finalProvisionalSnap, aiAssessments, aiNewsImpacts, isResults, oosResults, Map.copyOf(oosStarts),
                indicatorEngine.latestAllSnapshots(),
                indicatorEngine.latestAllVolumeProfiles(),
                indicatorEngine.latestAllKeyLevels(),
                alerts, evaluationCut, alertObservations
        );
    }

    private static void evictLowestVolatilityOldM1Day(
            TreeMap<String, List<BarWithFeatures>> m1ByDay,
            TreeMap<String, Double> m1DayRange
    ) {
        // Keep the 10 most recent days untouched; evict lowest-volatility day among older days
        List<String> keys = new ArrayList<>(m1ByDay.keySet());
        if (keys.size() <= 10) return;
        List<String> older = keys.subList(0, keys.size() - 10);
        String victim = older.stream()
                .min(Comparator.comparingDouble(k -> m1DayRange.getOrDefault(k, 0.0)))
                .orElse(older.get(0));
        m1ByDay.remove(victim);
        m1DayRange.remove(victim);
    }

    private static List<Bar> recentBarsFor(
            Timeframe tf,
            TreeMap<String, List<BarWithFeatures>> boundedM1ByDay,
            Map<Timeframe, List<BarWithFeatures>> barsByTf
    ) {
        if (tf == Timeframe.MICRO) {
            if (boundedM1ByDay.isEmpty()) return List.of();
            List<BarWithFeatures> latestDay = boundedM1ByDay.lastEntry().getValue();
            int from = Math.max(0, latestDay.size() - 20);
            List<Bar> out = new ArrayList<>(latestDay.size() - from);
            for (int i = from; i < latestDay.size(); i++) out.add(latestDay.get(i).bar());
            return out;
        }
        List<BarWithFeatures> list = barsByTf.getOrDefault(tf, List.of());
        int from = Math.max(0, list.size() - 20);
        List<Bar> out = new ArrayList<>(list.size() - from);
        for (int i = from; i < list.size(); i++) out.add(list.get(i).bar());
        return out;
    }

    private static DataQualityStats extractDataQuality(MarketDataFeed feed, InstrumentSpec spec) {
        if (feed instanceof com.quant.alpharsix.backtest.loader.Mt5CsvTickFeed mt5 && mt5.dataQualityStats() != null) {
            return mt5.dataQualityStats();
        }
        if (feed instanceof com.quant.alpharsix.backtest.loader.SyntheticTickFeed syn && syn.dataQualityStats() != null) {
            return syn.dataQualityStats();
        }
        return new DataQualityStats(feed.sourceId(), spec.symbol(), 0, 0, 0, 0, 0, 0, 0, spec.pipSize() * 0.1, 0, 0, 0, 0, 0);
    }

    private static void updateSegment(
            String runId,
            Map<Timeframe, OpenSegment> openMap,
            List<AlpharsixSegment> closedList,
            AlpharsixEvent ev,
            double entryAtr
    ) {
        OpenSegment cur = openMap.get(ev.timeframe());
        if (cur != null) {
            closedList.add(cur.close(runId, ev.utcTimestampMs(), ev.midPrice()));
        }
        openMap.put(ev.timeframe(), new OpenSegment(
                ev.symbol(), ev.timeframe(), ev.newAlpharsix(), ev.direction(), ev.utcTimestampMs(), ev.midPrice(), entryAtr
        ));
    }

    private static final class OpenSegment {
        final String symbol;
        final Timeframe timeframe;
        final MarketAlpharsix alpharsix;
        final MarketDirection direction;
        final long startUtcMs;
        final double entryMid;
        final double entryAtr;
        double maxMid;
        double minMid;

        OpenSegment(String symbol, Timeframe timeframe, MarketAlpharsix alpharsix, MarketDirection direction,
                    long startUtcMs, double entryMid, double entryAtr) {
            this.symbol = symbol;
            this.timeframe = timeframe;
            this.alpharsix = alpharsix;
            this.direction = direction;
            this.startUtcMs = startUtcMs;
            this.entryMid = entryMid;
            this.entryAtr = Math.max(entryAtr, 1e-9);
            this.maxMid = entryMid;
            this.minMid = entryMid;
        }

        void updateExcursion(double mid) {
            if (mid > maxMid) maxMid = mid;
            if (mid < minMid) minMid = mid;
        }

        AlpharsixSegment close(String runId, long endUtcMs, double exitMid) {
            updateExcursion(exitMid);
            long durSec = Math.max(0L, (endUtcMs - startUtcMs) / 1000L);
            int barCnt = (int) Math.max(1L, durSec / Math.max(1L, timeframe.durationSec()));
            double mfe;
            double mae;
            if (direction == MarketDirection.BEARISH) {
                mfe = Math.max(0.0, entryMid - minMid) / entryAtr;
                mae = Math.max(0.0, maxMid - entryMid) / entryAtr;
            } else {
                mfe = Math.max(0.0, maxMid - entryMid) / entryAtr;
                mae = Math.max(0.0, entryMid - minMid) / entryAtr;
            }
            return new AlpharsixSegment(
                    runId, symbol, timeframe, alpharsix, direction, startUtcMs, endUtcMs,
                    durSec, barCnt, entryMid, exitMid,
                    Math.round(mfe * 1000.0) / 1000.0,
                    Math.round(mae * 1000.0) / 1000.0
            );
        }
    }
}
