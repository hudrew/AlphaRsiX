package com.quant.alpharsix.engine.detector;

import com.quant.alpharsix.common.enums.HaltAction;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.AlpharsixClassifier;
import com.quant.alpharsix.engine.buffer.RollingMedianWindow;
import com.quant.alpharsix.engine.config.BarAlpharsixConfig;
import com.quant.alpharsix.engine.feature.AdxDmiCalc;
import com.quant.alpharsix.engine.feature.BarFeatureSnapshot;
import com.quant.alpharsix.engine.feature.ChoppinessCalc;
import com.quant.alpharsix.engine.feature.EfficiencyRatioCalc;
import com.quant.alpharsix.engine.fsm.BarAlpharsixStateMachine;

/**
 * Reusable Bar-level Alpharsix Detector for each L2/L3 timeframe (M5, M10, M15, M30, H1, H4, D1).
 * Uses primitive ring buffers for zero-allocation feature calculation.
 */
public final class BarAlpharsixDetector {
    private static final int BAR_BUF_CAP = 32;

    private final InstrumentSpec spec;
    private final Timeframe timeframe;
    private final BarAlpharsixConfig cfg;
    private final AlpharsixClassifier<BarFeatureSnapshot> classifier;

    private final double[] opens = new double[BAR_BUF_CAP];
    private final double[] highs = new double[BAR_BUF_CAP];
    private final double[] lows = new double[BAR_BUF_CAP];
    private final double[] closes = new double[BAR_BUF_CAP];
    private final double[] trs = new double[BAR_BUF_CAP];

    // Ordered scratch arrays reused across calls (no per-bar allocation)
    private final double[] ordOpens = new double[BAR_BUF_CAP + 1];
    private final double[] ordHighs = new double[BAR_BUF_CAP + 1];
    private final double[] ordLows = new double[BAR_BUF_CAP + 1];
    private final double[] ordCloses = new double[BAR_BUF_CAP + 1];
    private final double[] ordTrs = new double[BAR_BUF_CAP + 1];

    private int bufHead = 0;
    private int bufSize = 0;
    private long closedBarIndex = 0L;
    private double prevClose = Double.NaN;

    private final RollingMedianWindow trMedian20 = new RollingMedianWindow(20);
    private final RollingMedianWindow atr5PctWindow;
    private final AdxDmiCalc adxDmiCalc;

    private TimeframeAlpharsixState currentState;
    private BarFeatureSnapshot latestFeatures;

    public BarAlpharsixDetector(InstrumentSpec spec, Timeframe timeframe, BarAlpharsixConfig cfg) {
        this(spec, timeframe, cfg, new BarAlpharsixStateMachine(cfg));
    }

    public BarAlpharsixDetector(
            InstrumentSpec spec,
            Timeframe timeframe,
            BarAlpharsixConfig cfg,
            AlpharsixClassifier<BarFeatureSnapshot> classifier
    ) {
        this.spec = spec;
        this.timeframe = timeframe;
        this.cfg = cfg;
        this.classifier = classifier;
        int pctWin = timeframe.isMacro() ? cfg.getMacroVolPctWindow() : cfg.getIntradayVolPctWindow();
        this.atr5PctWindow = new RollingMedianWindow(pctWin);
        this.adxDmiCalc = new AdxDmiCalc(spec.priceEpsilon());
        this.currentState = new TimeframeAlpharsixState(
                timeframe,
                MarketAlpharsix.LOW_VOL_RANGE,
                MarketDirection.NEUTRAL,
                MarketAlpharsix.LOW_VOL_RANGE.defaultBias(),
                0.25,
                false,
                false,
                0L,
                1.0,
                0.5,
                0.0,
                0.5,
                0.0,
                50.0,
                0.0,
                "INIT_BAR_WARMUP"
        );
    }

    public synchronized AlpharsixEvent onClosedBar(Bar bar, double currentSpreadPips, boolean executionHaltActive) {
        double tr = bar.trueRange(prevClose);
        prevClose = bar.close();

        opens[bufHead] = bar.open();
        highs[bufHead] = bar.high();
        lows[bufHead] = bar.low();
        closes[bufHead] = bar.close();
        trs[bufHead] = tr;
        bufHead = (bufHead + 1) % BAR_BUF_CAP;
        if (bufSize < BAR_BUF_CAP) {
            bufSize++;
        }
        closedBarIndex++;

        trMedian20.add(tr);
        AdxDmiCalc.AdxSnapshot adxSnap = adxDmiCalc.onClosedBar(bar.high(), bar.low(), bar.close());

        int count = fillOrderedArrays(null, 0.0, ordOpens, ordHighs, ordLows, ordCloses, ordTrs);
        double atr5 = computeMeanTail(ordTrs, count, 5);
        double atr20 = computeMeanTail(ordTrs, count, 20);
        atr5PctWindow.add(atr5);

        double medTr20 = trMedian20.median();
        double atrRatio = atr5 / Math.max(medTr20, spec.priceEpsilon());
        double volPct = atr5PctWindow.size() >= 10 ? atr5PctWindow.percentileRank(atr5) : 0.5;
        double er10 = EfficiencyRatioCalc.computeBarEr(ordCloses, count, 10, spec.priceEpsilon());
        double chop14 = ChoppinessCalc.computeChoppiness14(ordHighs, ordLows, ordTrs, count, spec.priceEpsilon());
        double wick3 = ChoppinessCalc.computeWickRejectionRatio3(ordOpens, ordHighs, ordLows, ordCloses, count, spec.priceEpsilon());
        double pos10 = EfficiencyRatioCalc.computeRangePosition(ordHighs, ordLows, bar.close(), count, 10, spec.priceEpsilon());

        boolean warmupComplete = closedBarIndex >= cfg.getWarmupBars();

        BarFeatureSnapshot snap = new BarFeatureSnapshot(
                timeframe,
                bar.closeTimeUtcMs(),
                closedBarIndex,
                true,
                warmupComplete,
                bar.close(),
                atr5,
                atr20,
                medTr20,
                atrRatio,
                volPct,
                er10,
                adxSnap.adx(),
                adxSnap.deltaAdx(),
                adxSnap.plusDi(),
                adxSnap.minusDi(),
                chop14,
                wick3,
                pos10
        );
        this.latestFeatures = snap;

        TimeframeAlpharsixState prev = this.currentState;
        TimeframeAlpharsixState next = classifier.classify(snap, prev);
        this.currentState = next;

        if (warmupComplete && prev.alpharsix() != next.alpharsix()) {
            return new AlpharsixEvent(
                    bar.sourceId(),
                    bar.symbol(),
                    timeframe,
                    bar.closeTimeUtcMs(),
                    prev.alpharsix(),
                    next.alpharsix(),
                    next.direction(),
                    next.recommendedBias(),
                    executionHaltActive ? HaltAction.BLOCK_NEW_ENTRY : HaltAction.NONE,
                    next.confidence(),
                    executionHaltActive,
                    bar.close(),
                    currentSpreadPips,
                    next.atrRatio(),
                    next.volPercentile(),
                    next.efficiencyRatio(),
                    next.rangePosition(),
                    next.adx(),
                    next.choppinessIndex(),
                    next.extraScore(),
                    next.reasonCode()
            );
        }
        return null;
    }

    /**
     * Optional non-mutating intraday provisional state preview using the current unclosed bar.
     */
    public synchronized TimeframeAlpharsixState previewProvisional(Bar unclosedBar, long utcNowMs) {
        if (!cfg.isEnableIntradayProvisionalUpdate() || unclosedBar == null || closedBarIndex < cfg.getWarmupBars()) {
            return currentState;
        }
        double provTr = unclosedBar.trueRange(prevClose);
        double[] ordOpens = new double[bufSize + 1];
        double[] ordHighs = new double[bufSize + 1];
        double[] ordLows = new double[bufSize + 1];
        double[] ordCloses = new double[bufSize + 1];
        double[] ordTrs = new double[bufSize + 1];
        int count = fillOrderedArrays(unclosedBar, provTr, ordOpens, ordHighs, ordLows, ordCloses, ordTrs);
        double atr5 = computeMeanTail(ordTrs, count, 5);
        double atr20 = computeMeanTail(ordTrs, count, 20);
        double medTr20 = trMedian20.median();
        double atrRatio = atr5 / Math.max(medTr20, spec.priceEpsilon());
        double volPct = atr5PctWindow.size() >= 10 ? atr5PctWindow.percentileRank(atr5) : 0.5;
        double er10 = EfficiencyRatioCalc.computeBarEr(ordCloses, count, 10, spec.priceEpsilon());
        double chop14 = ChoppinessCalc.computeChoppiness14(ordHighs, ordLows, ordTrs, count, spec.priceEpsilon());
        double wick3 = ChoppinessCalc.computeWickRejectionRatio3(ordOpens, ordHighs, ordLows, ordCloses, count, spec.priceEpsilon());
        double pos10 = EfficiencyRatioCalc.computeRangePosition(ordHighs, ordLows, unclosedBar.close(), count, 10, spec.priceEpsilon());
        AdxDmiCalc.AdxSnapshot adxSnap = adxDmiCalc.previewProvisional(unclosedBar.high(), unclosedBar.low(), unclosedBar.close());

        BarFeatureSnapshot snap = new BarFeatureSnapshot(
                timeframe,
                utcNowMs,
                closedBarIndex,
                false,
                true,
                unclosedBar.close(),
                atr5,
                atr20,
                medTr20,
                atrRatio,
                volPct,
                er10,
                adxSnap.adx(),
                adxSnap.deltaAdx(),
                adxSnap.plusDi(),
                adxSnap.minusDi(),
                chop14,
                wick3,
                pos10
        );
        return classifier.classify(snap, currentState);
    }

    private int fillOrderedArrays(Bar provisional, double provisionalTr,
                                  double[] ordOpens, double[] ordHighs, double[] ordLows,
                                  double[] ordCloses, double[] ordTrs) {
        int start = (bufHead - bufSize + BAR_BUF_CAP) % BAR_BUF_CAP;
        for (int i = 0; i < bufSize; i++) {
            int idx = (start + i) % BAR_BUF_CAP;
            ordOpens[i] = opens[idx];
            ordHighs[i] = highs[idx];
            ordLows[i] = lows[idx];
            ordCloses[i] = closes[idx];
            ordTrs[i] = trs[idx];
        }
        int count = bufSize;
        if (provisional != null) {
            ordOpens[count] = provisional.open();
            ordHighs[count] = provisional.high();
            ordLows[count] = provisional.low();
            ordCloses[count] = provisional.close();
            ordTrs[count] = provisionalTr;
            count++;
        }
        return count;
    }

    private static double computeMeanTail(double[] arr, int count, int period) {
        if (count == 0) {
            return 0.0;
        }
        int take = Math.min(period, count);
        double sum = 0.0;
        for (int i = count - take; i < count; i++) {
            sum += arr[i];
        }
        return sum / take;
    }

    public boolean isWarmedUp() {
        return closedBarIndex >= cfg.getWarmupBars();
    }

    public double currentAtr20() {
        return latestFeatures != null ? latestFeatures.atr20() : Double.NaN;
    }

    public double currentAtr5() {
        return latestFeatures != null ? latestFeatures.atr5() : Double.NaN;
    }

    public long closedBarCount() {
        return closedBarIndex;
    }

    public TimeframeAlpharsixState currentState() {
        return currentState;
    }

    public BarFeatureSnapshot latestFeatures() {
        return latestFeatures;
    }
}
