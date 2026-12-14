package com.quant.alpharsix.engine.detector;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.MultiTimeframeAlpharsixDetector;
import com.quant.alpharsix.engine.buffer.MultiTimeframeBarAggregator;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Default strictly causal 8-timeframe alpharsix detection engine.
 * Single tick stream drives:
 * - MultiTimeframeBarAggregator (M1, M5, M10, M15, M30, H1, H4, D1)
 * - L1 MicroAlpharsixDetector (MICRO)
 * - L2/L3 BarAlpharsixDetectors (M5 ~ D1)
 * - Layered HALT isolation (preempts MICRO; overlays executionHaltActive badge on M5~D1 without erasing structure)
 * - Multi-timeframe alignment scoring (-100 ~ +100) and Chinese summary badge
 */
public final class DefaultMultiTimeframeEngine implements MultiTimeframeAlpharsixDetector {
    private final InstrumentSpec spec;
    private final AlpharsixEngineConfig.ResolvedEngineConfig resolvedConfig;
    private final MultiTimeframeBarAggregator aggregator;
    private final MicroAlpharsixDetector microDetector;
    private final Map<Timeframe, BarAlpharsixDetector> barDetectors = new EnumMap<>(Timeframe.class);

    private Consumer<Bar> closedBarListener;

    private long lastTickUtcMs = Long.MIN_VALUE;
    private double latestMid = Double.NaN;
    private double latestSpreadPips = 0.0;
    private String latestSourceId = "MT5_CSV";
    private long marketGapCount = 0L;

    public DefaultMultiTimeframeEngine(InstrumentSpec spec, AlpharsixEngineConfig config) {
        this.spec = spec;
        this.resolvedConfig = (config == null ? AlpharsixEngineConfig.defaults() : config).resolveFor(spec);
        this.aggregator = new MultiTimeframeBarAggregator(spec.symbol(), resolvedConfig.dailyRolloverMode());
        this.microDetector = new MicroAlpharsixDetector(spec, resolvedConfig.micro());
        for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
            barDetectors.put(tf, new BarAlpharsixDetector(spec, tf, resolvedConfig.bar()));
        }
    }

    public void setClosedBarListener(Consumer<Bar> closedBarListener) {
        this.closedBarListener = closedBarListener;
    }

    @Override
    public InstrumentSpec instrumentSpec() {
        return spec;
    }

    @Override
    public void seedHistoricalBar(Bar historicalBar) {
        aggregator.validateSeedBar(historicalBar);
        Timeframe tf = historicalBar.timeframe();
        if (tf == Timeframe.M1) {
            microDetector.seedM1Bar(historicalBar);
        } else if (barDetectors.containsKey(tf)) {
            barDetectors.get(tf).onClosedBar(historicalBar, 0.0, false);
        }
    }

    @Override
    public void updateNewsBlackout(long utcTimestampMs, boolean active, String eventName) {
        microDetector.updateNewsBlackout(active, eventName);
    }

    @Override
    public void resetShortWindows(long utcNowMs, String reason) {
        aggregator.discardUnclosedM1();
        microDetector.resetShortWindows(utcNowMs, resolvedConfig.reopenGuardSec());
    }

    @Override
    public List<AlpharsixEvent> onTick(NormalizedTick tick) {
        long ts = tick.utcTimestampMs();
        this.latestMid = tick.mid();
        this.latestSpreadPips = tick.spreadPips();
        this.latestSourceId = tick.sourceId();

        // Market gap detection (> 300s) -> resetShortWindows (preserves 60m baseline & M5~D1 bars)
        if (lastTickUtcMs != Long.MIN_VALUE) {
            long gapSec = (ts - lastTickUtcMs) / 1000L;
            if (gapSec > resolvedConfig.marketGapResetSec()) {
                marketGapCount++;
                resetShortWindows(ts, "MARKET_GAP_" + gapSec + "S");
            }
        }
        lastTickUtcMs = ts;

        List<AlpharsixEvent> events = null;

        // 1. Causal bar aggregation across all 8 bar timeframes
        List<Bar> closedBars = aggregator.onTick(tick);
        boolean execHaltActive = microDetector.currentState().alpharsix() == MarketAlpharsix.HALT;

        for (Bar closed : closedBars) {
            if (closed.timeframe() == Timeframe.M1) {
                microDetector.onClosedM1Bar(closed);
            } else {
                BarAlpharsixDetector bd = barDetectors.get(closed.timeframe());
                if (bd != null) {
                    AlpharsixEvent barEvent = bd.onClosedBar(closed, tick.spreadPips(), execHaltActive);
                    if (barEvent != null) {
                        if (events == null) events = new ArrayList<>(4);
                        events.add(barEvent);
                    }
                }
            }
            // Notify listener strictly AFTER detector updates so currentState(tf) reflects this closed bar (zero 1-bar lag)
            if (closedBarListener != null) {
                closedBarListener.accept(closed);
            }
        }

        // 2. L1 MICRO detection with H1 ATR(20) floor & live provisional M1 TR
        BarAlpharsixDetector h1Detector = barDetectors.get(Timeframe.H1);
        double h1Atr20 = h1Detector.currentAtr20();
        boolean h1WarmedUp = h1Detector.isWarmedUp();
        double provisionalM1Tr = aggregator.currentProvisionalM1TrueRange(microDetector.prevClosedM1Close());

        AlpharsixEvent microEvent = microDetector.onTick(tick, provisionalM1Tr, h1Atr20, h1WarmedUp);
        if (microEvent != null) {
            if (events == null) events = new ArrayList<>(2);
            events.add(microEvent);
        }

        return events == null ? List.of() : events;
    }

    @Override
    public TimeframeAlpharsixState currentState(Timeframe timeframe) {
        if (timeframe == Timeframe.MICRO) {
            return microDetector.currentState();
        }
        BarAlpharsixDetector bd = barDetectors.get(timeframe);
        if (bd == null) {
            throw new IllegalArgumentException("Unsupported alpharsix timeframe: " + timeframe);
        }
        return bd.currentState();
    }

    @Override
    public MultiTimeframeSnapshot currentSnapshot() {
        Map<Timeframe, TimeframeAlpharsixState> states = new EnumMap<>(Timeframe.class);
        TimeframeAlpharsixState microState = microDetector.currentState();
        states.put(Timeframe.MICRO, microState);
        for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
            BarAlpharsixDetector bd = barDetectors.get(tf);
            states.put(tf, bd.currentState());
        }

        boolean executionHaltActive = microState.alpharsix() == MarketAlpharsix.HALT;
        String haltReason = executionHaltActive ? microState.reasonCode() : null;

        int microAlign = weightedAlignment(
                states.get(Timeframe.MICRO), 0.45,
                states.get(Timeframe.M5), 0.35,
                states.get(Timeframe.M10), 0.20
        );
        int intradayAlign = weightedAlignment(
                states.get(Timeframe.M15), 0.30,
                states.get(Timeframe.M30), 0.30,
                states.get(Timeframe.H1), 0.40
        );
        int macroAlign = weightedAlignment(
                states.get(Timeframe.H4), 0.55,
                states.get(Timeframe.D1), 0.45
        );
        int overallAlign = (int) Math.round(0.25 * microAlign + 0.40 * intradayAlign + 0.35 * macroAlign);
        String badge = buildSummaryBadge(executionHaltActive, microState, microAlign, intradayAlign, macroAlign);

        return new MultiTimeframeSnapshot(
                spec.symbol(),
                lastTickUtcMs == Long.MIN_VALUE ? 0L : lastTickUtcMs,
                latestMid,
                latestSpreadPips,
                executionHaltActive,
                haltReason,
                states,
                microAlign,
                intradayAlign,
                macroAlign,
                overallAlign,
                badge
        );
    }

    /**
     * Provisional snapshot (including non-mutating intraday preview for unclosed M5~D1 bars).
     */
    public MultiTimeframeSnapshot provisionalSnapshot() {
        Map<Timeframe, TimeframeAlpharsixState> states = new EnumMap<>(Timeframe.class);
        TimeframeAlpharsixState microState = microDetector.currentState();
        states.put(Timeframe.MICRO, microState);
        long nowMs = lastTickUtcMs == Long.MIN_VALUE ? 0L : lastTickUtcMs;
        for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
            BarAlpharsixDetector bd = barDetectors.get(tf);
            Bar prov = aggregator.currentProvisionalBar(tf, latestSourceId);
            states.put(tf, bd.previewProvisional(prov, nowMs));
        }
        boolean executionHaltActive = microState.alpharsix() == MarketAlpharsix.HALT;
        String haltReason = executionHaltActive ? microState.reasonCode() : null;
        int microAlign = weightedAlignment(states.get(Timeframe.MICRO), 0.45, states.get(Timeframe.M5), 0.35, states.get(Timeframe.M10), 0.20);
        int intradayAlign = weightedAlignment(states.get(Timeframe.M15), 0.30, states.get(Timeframe.M30), 0.30, states.get(Timeframe.H1), 0.40);
        int macroAlign = weightedAlignment(states.get(Timeframe.H4), 0.55, states.get(Timeframe.D1), 0.45);
        int overallAlign = (int) Math.round(0.25 * microAlign + 0.40 * intradayAlign + 0.35 * macroAlign);
        String badge = buildSummaryBadge(executionHaltActive, microState, microAlign, intradayAlign, macroAlign);

        return new MultiTimeframeSnapshot(
                spec.symbol(), nowMs, latestMid, latestSpreadPips,
                executionHaltActive, haltReason, states,
                microAlign, intradayAlign, macroAlign, overallAlign, badge
        );
    }

    public double currentMicroAtrBase() {
        BarAlpharsixDetector h1 = barDetectors.get(Timeframe.H1);
        return microDetector.currentAtrBase(h1.currentAtr20(), h1.isWarmedUp());
    }

    public double currentBarAtr20(Timeframe tf) {
        BarAlpharsixDetector bd = barDetectors.get(tf);
        return bd != null ? bd.currentAtr20() : Double.NaN;
    }

    public long marketGapCount() {
        return marketGapCount;
    }

    public MultiTimeframeBarAggregator aggregator() {
        return aggregator;
    }

    private static int signedScore(TimeframeAlpharsixState st) {
        if (st == null || !st.warmupComplete()) {
            return 0;
        }
        int dirSign = st.direction().sign();
        return switch (st.alpharsix()) {
            case HIGH_VOL_TREND -> 100 * dirSign;
            case NORMAL_MOMENTUM -> 50 * dirSign;
            case HIGH_VOL_CHOP, LOW_VOL_RANGE, HALT -> 0;
        };
    }

    private static int weightedAlignment(
            TimeframeAlpharsixState s1, double w1,
            TimeframeAlpharsixState s2, double w2
    ) {
        return (int) Math.round(signedScore(s1) * w1 + signedScore(s2) * w2);
    }

    private static int weightedAlignment(
            TimeframeAlpharsixState s1, double w1,
            TimeframeAlpharsixState s2, double w2,
            TimeframeAlpharsixState s3, double w3
    ) {
        return (int) Math.round(signedScore(s1) * w1 + signedScore(s2) * w2 + signedScore(s3) * w3);
    }

    private static String buildSummaryBadge(
            boolean executionHaltActive,
            TimeframeAlpharsixState microState,
            int microAlign,
            int intradayAlign,
            int macroAlign
    ) {
        String macroDesc = macroAlign >= 35 ? "宏观偏多" : (macroAlign <= -35 ? "宏观偏空" : "宏观震荡");
        String intradayDesc = intradayAlign >= 35 ? "日内偏多" : (intradayAlign <= -35 ? "日内偏空" : "日内震荡");
        String microDesc;
        if (executionHaltActive) {
            microDesc = "微观执行熔断(" + microState.reasonCode() + ")";
        } else if (microState.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND) {
            microDesc = microState.direction() == MarketDirection.BULLISH ? "微观向上爆发" : "微观向下爆发";
        } else if (microState.alpharsix() == MarketAlpharsix.HIGH_VOL_CHOP) {
            microDesc = "微观高波洗盘";
        } else if (microState.alpharsix() == MarketAlpharsix.LOW_VOL_RANGE) {
            microDesc = "微观低波盘整";
        } else {
            microDesc = microAlign >= 30 ? "微观温和偏多" : (microAlign <= -30 ? "微观温和偏空" : "微观常规中性");
        }
        return macroDesc + " · " + intradayDesc + " · " + microDesc;
    }
}
