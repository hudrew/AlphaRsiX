package com.quant.alpharsix.engine.detector;

import com.quant.alpharsix.common.enums.HaltAction;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.AlpharsixClassifier;
import com.quant.alpharsix.engine.buffer.SecondGridSampler;
import com.quant.alpharsix.engine.config.MicroAlpharsixConfig;
import com.quant.alpharsix.engine.feature.BocpdDetector;
import com.quant.alpharsix.engine.feature.MicroFeatureSnapshot;
import com.quant.alpharsix.engine.feature.SpreadRatioCalc;
import com.quant.alpharsix.engine.feature.TickRateZScoreCalc;
import com.quant.alpharsix.engine.feature.VolatilityRatioCalc;
import com.quant.alpharsix.engine.fsm.MicroAlpharsixStateMachine;

import java.util.function.DoubleConsumer;

/**
 * L1 Micro Alpharsix Detector (S30 ~ M5) driven strictly causally by every NormalizedTick.
 */
public final class MicroAlpharsixDetector {
    private final InstrumentSpec spec;
    private final MicroAlpharsixConfig cfg;
    private final SecondGridSampler sampler;
    private final VolatilityRatioCalc volCalc;
    private final BocpdDetector bocpd;
    private final AlpharsixClassifier<MicroFeatureSnapshot> classifier;

    private long firstTickUtcMs = Long.MIN_VALUE;
    private long reopenGuardUntilUtcMs = Long.MIN_VALUE;
    private boolean newsBlackoutActive = false;
    private String newsEventName = null;

    private TimeframeAlpharsixState currentState;
    private MicroFeatureSnapshot latestFeatures;
    private double currentNormReturnScale = 1e-6;
    private final DoubleConsumer bocpdUpdater;

    public MicroAlpharsixDetector(InstrumentSpec spec, MicroAlpharsixConfig cfg) {
        this(spec, cfg, new MicroAlpharsixStateMachine(cfg));
    }

    public MicroAlpharsixDetector(
            InstrumentSpec spec,
            MicroAlpharsixConfig cfg,
            AlpharsixClassifier<MicroFeatureSnapshot> classifier
    ) {
        this.spec = spec;
        this.cfg = cfg;
        this.sampler = new SecondGridSampler();
        this.volCalc = new VolatilityRatioCalc(spec.priceEpsilon(), cfg.getH1AtrFloorAlpha());
        this.bocpd = new BocpdDetector(
                cfg.getBocpdMu0(),
                cfg.getBocpdKappa0(),
                cfg.getBocpdAlpha0(),
                cfg.getBocpdBeta0(),
                cfg.getBocpdHazardLambda(),
                cfg.getBocpdMaxRunLength()
        );
        this.bocpdUpdater = logRet -> this.bocpd.update(logRet / this.currentNormReturnScale);
        this.classifier = classifier;
        this.currentState = new TimeframeAlpharsixState(
                Timeframe.MICRO,
                MarketAlpharsix.HALT,
                MarketDirection.NEUTRAL,
                MarketAlpharsix.HALT.defaultBias(),
                1.0,
                false,
                true,
                0L,
                1.0,
                0.5,
                0.0,
                0.5,
                Double.NaN,
                Double.NaN,
                0.0,
                "INIT_WARMUP"
        );
    }

    public void seedM1Bar(Bar closedM1) {
        volCalc.onClosedM1Bar(closedM1.high(), closedM1.low(), closedM1.close());
    }

    public void onClosedM1Bar(Bar closedM1) {
        volCalc.onClosedM1Bar(closedM1.high(), closedM1.low(), closedM1.close());
    }

    public void updateNewsBlackout(boolean active, String eventName) {
        this.newsBlackoutActive = active;
        this.newsEventName = active ? eventName : null;
    }

    public void resetShortWindows(long utcNowMs, int reopenGuardSec) {
        sampler.resetShortWindows();
        bocpd.reset();
        if (classifier instanceof MicroAlpharsixStateMachine fsm) {
            fsm.resetDebounce();
        }
        reopenGuardUntilUtcMs = utcNowMs + reopenGuardSec * 1000L;
    }

    public double prevClosedM1Close() {
        return volCalc.prevClosedM1Close();
    }

    public AlpharsixEvent onTick(
            NormalizedTick tick,
            double provisionalM1Tr,
            double h1Atr20,
            boolean h1WarmedUp
    ) {
        long ts = tick.utcTimestampMs();
        if (firstTickUtcMs == Long.MIN_VALUE) {
            firstTickUtcMs = ts;
        }

        double atrBase = volCalc.computeAtrBase(h1Atr20, h1WarmedUp);
        double midRef = Math.max(tick.mid(), spec.priceEpsilon());
        // 5s ATR-normalized log-return scale: atrBase / (mid * sqrt(12)) since 12 x 5s = 1m
        this.currentNormReturnScale = Math.max((atrBase / midRef) / Math.sqrt(12.0), 1e-6);

        sampler.onTick(ts, tick.mid(), tick.spreadPrice(), bocpdUpdater);

        double liveAtr5 = volCalc.computeLiveAtrM1_5(provisionalM1Tr);
        double atrRatio = liveAtr5 / atrBase;
        double range30s = sampler.computeRangeSec(30);
        double microRatio = volCalc.computeMicroRatio(range30s, sampler.medianRange30sOver30m(), atrBase);
        double volPct = volCalc.computeVolPercentile(liveAtr5);
        double er30s = sampler.computeEfficiencyRatio(30, spec.priceEpsilon());
        double er5m = sampler.computeEfficiencyRatio(300, spec.priceEpsilon());
        double delta30s = sampler.computeDeltaMid(30);
        double pb30s = sampler.computePullback30s(spec.priceEpsilon());
        double pos15m = sampler.computeRangePosition(900, spec.priceEpsilon());
        double pos3m = sampler.computeRangePosition(180, spec.priceEpsilon());
        double flip120s = sampler.computeSignFlipRate120s(spec.priceEpsilon());
        double tickZ = TickRateZScoreCalc.compute(sampler);
        double spreadRatio = SpreadRatioCalc.compute(tick.spreadPrice(), sampler, spec.priceEpsilon());
        double bocpdProb = bocpd.latestChangepointProb();

        boolean timeWarmup = (ts - firstTickUtcMs) >= cfg.getWarmupMinutes() * 60_000L
                || volCalc.closedM1BarsCount() >= cfg.getWarmupM1Bars();
        boolean warmupComplete = timeWarmup && volCalc.closedM1BarsCount() >= cfg.getWarmupM1Bars();
        boolean reopenGuardActive = ts < reopenGuardUntilUtcMs;

        MicroFeatureSnapshot snap = new MicroFeatureSnapshot(
                ts,
                warmupComplete,
                reopenGuardActive,
                newsBlackoutActive,
                newsEventName,
                tick.mid(),
                tick.spreadPips(),
                spreadRatio,
                spec.maxAbsoluteSpreadPips(),
                atrBase,
                atrRatio,
                microRatio,
                volPct,
                er30s,
                er5m,
                delta30s,
                pb30s,
                pos15m,
                pos3m,
                flip120s,
                tickZ,
                bocpdProb
        );
        this.latestFeatures = snap;

        TimeframeAlpharsixState prev = this.currentState;
        TimeframeAlpharsixState next = classifier.classify(snap, prev);
        this.currentState = next;

        if (prev.alpharsix() != next.alpharsix()) {
            HaltAction haltAction = next.alpharsix() == MarketAlpharsix.HALT ? HaltAction.BLOCK_NEW_ENTRY : HaltAction.NONE;
            return new AlpharsixEvent(
                    tick.sourceId(),
                    tick.symbol(),
                    Timeframe.MICRO,
                    ts,
                    prev.alpharsix(),
                    next.alpharsix(),
                    next.direction(),
                    next.recommendedBias(),
                    haltAction,
                    next.confidence(),
                    next.alpharsix() == MarketAlpharsix.HALT,
                    tick.mid(),
                    tick.spreadPips(),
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

    public TimeframeAlpharsixState currentState() {
        return currentState;
    }

    public MicroFeatureSnapshot latestFeatures() {
        return latestFeatures;
    }

    public double currentAtrBase(double h1Atr20, boolean h1WarmedUp) {
        return volCalc.computeAtrBase(h1Atr20, h1WarmedUp);
    }
}
