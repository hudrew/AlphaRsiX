package com.quant.alpharsix.engine.fsm;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.AlpharsixClassifier;
import com.quant.alpharsix.engine.config.MicroAlpharsixConfig;
import com.quant.alpharsix.engine.feature.MicroFeatureSnapshot;

/**
 * 4-level priority hysteresis FSM for L1 MICRO alpharsix detection.
 * Priority: 1. HALT preemption + 15s exit debounce -> 2. 60s min dwell -> 3. Hysteresis hold -> 4. Entry rules.
 */
public final class MicroAlpharsixStateMachine implements AlpharsixClassifier<MicroFeatureSnapshot> {
    private final MicroAlpharsixConfig cfg;
    private long cleanSinceUtcMs = Long.MIN_VALUE;

    public MicroAlpharsixStateMachine(MicroAlpharsixConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public String classifierId() {
        return "RULE_FSM_MICRO_V1_8";
    }

    public void resetDebounce() {
        cleanSinceUtcMs = Long.MIN_VALUE;
    }

    @Override
    public TimeframeAlpharsixState classify(MicroFeatureSnapshot f, TimeframeAlpharsixState prev) {
        long nowMs = f.utcTimestampMs();
        MarketAlpharsix prevAlpharsix = prev != null ? prev.alpharsix() : MarketAlpharsix.HALT;
        long sinceMs = prev != null ? prev.alpharsixSinceUtcMs() : nowMs;

        // Priority 1: Hard HALT preemption
        String haltReason = detectHaltCondition(f);
        if (haltReason != null) {
            cleanSinceUtcMs = Long.MIN_VALUE;
            long regSince = (prevAlpharsix == MarketAlpharsix.HALT && prev != null) ? sinceMs : nowMs;
            return buildState(f, MarketAlpharsix.HALT, MarketDirection.NEUTRAL, 1.0, regSince, haltReason);
        }

        // If currently in HALT, enforce exit debounce (all clear + spreadRatio < 1.8 + spreadPips <= 0.85 * max for 15s)
        if (prevAlpharsix == MarketAlpharsix.HALT) {
            boolean spreadSafeToExit = f.spreadRatio() < cfg.getSpreadRatioHaltExit()
                    && f.spreadPips() <= cfg.getMaxSpreadExitFactor() * f.maxAbsoluteSpreadPips();
            if (!spreadSafeToExit) {
                cleanSinceUtcMs = Long.MIN_VALUE;
                return buildState(f, MarketAlpharsix.HALT, MarketDirection.NEUTRAL, 1.0, sinceMs, "HALT_SPREAD_RECOVERY");
            }
            if (cleanSinceUtcMs == Long.MIN_VALUE) {
                cleanSinceUtcMs = nowMs;
            }
            long cleanElapsedMs = nowMs - cleanSinceUtcMs;
            if (cleanElapsedMs < cfg.getHaltExitDebounceSec() * 1000L) {
                return buildState(f, MarketAlpharsix.HALT, MarketDirection.NEUTRAL, 1.0, sinceMs, "HALT_EXIT_DEBOUNCE");
            }
            // Exit HALT -> fall through to entry classification
            cleanSinceUtcMs = Long.MIN_VALUE;
            return classifyEntry(f, nowMs, prev);
        }

        // Priority 2: Minimum dwell lock (60s for non-HALT states)
        long dwellMs = nowMs - sinceMs;
        if (dwellMs < cfg.getMinDwellSec() * 1000L) {
            MarketDirection dir = computeDirectionFor(prevAlpharsix, f, prev != null ? prev.direction() : MarketDirection.NEUTRAL);
            double conf = computeConfidence(prevAlpharsix, f);
            return buildState(f, prevAlpharsix, dir, conf, sinceMs, "MIN_DWELL_HOLD");
        }

        // Priority 3: Hysteresis hold rules
        if (prevAlpharsix == MarketAlpharsix.HIGH_VOL_TREND) {
            boolean holdTrend = (f.atrRatio() > cfg.getTrendHoldAtrRatio()
                    || f.microRatio() > cfg.getTrendHoldMicroRatio()
                    || f.volPercentile() > cfg.getTrendHoldVolPct())
                    && f.er30s() > cfg.getTrendHoldEr30s()
                    && f.pullback30s() < cfg.getTrendHoldPullbackMax();
            if (holdTrend) {
                MarketDirection dir = computeDirectionFor(MarketAlpharsix.HIGH_VOL_TREND, f, prev.direction());
                return buildState(f, MarketAlpharsix.HIGH_VOL_TREND, dir, computeConfidence(MarketAlpharsix.HIGH_VOL_TREND, f), sinceMs, "HYSTERESIS_HOLD_TREND");
            }
        } else if (prevAlpharsix == MarketAlpharsix.HIGH_VOL_CHOP) {
            boolean holdChop = (f.atrRatio() > cfg.getChopHoldAtrRatio()
                    || f.microRatio() > cfg.getChopHoldMicroRatio())
                    && (f.er30s() < cfg.getChopHoldEr30sMax()
                    || f.flipRate120s() > cfg.getChopHoldFlipRateMin());
            if (holdChop) {
                MarketDirection dir = computeChopReversionDirection(f);
                return buildState(f, MarketAlpharsix.HIGH_VOL_CHOP, dir, computeConfidence(MarketAlpharsix.HIGH_VOL_CHOP, f), sinceMs, "HYSTERESIS_HOLD_CHOP");
            }
        } else if (prevAlpharsix == MarketAlpharsix.LOW_VOL_RANGE) {
            boolean holdRange = (f.atrRatio() < cfg.getRangeHoldAtrRatioMax()
                    || f.volPercentile() < cfg.getRangeHoldVolPctMax())
                    && f.er5m() < cfg.getRangeHoldEr5mMax()
                    && f.microRatio() < cfg.getRangeHoldMicroRatioMax();
            if (holdRange) {
                return buildState(f, MarketAlpharsix.LOW_VOL_RANGE, MarketDirection.NEUTRAL, computeConfidence(MarketAlpharsix.LOW_VOL_RANGE, f), sinceMs, "HYSTERESIS_HOLD_RANGE");
            }
        }

        // Priority 4: Strict entry classification
        return classifyEntry(f, nowMs, prev);
    }

    private String detectHaltCondition(MicroFeatureSnapshot f) {
        if (f.reopenGuardActive()) {
            return "HALT_REOPEN_GUARD";
        }
        if (!f.warmupComplete()) {
            return "HALT_WARMUP";
        }
        if (f.newsBlackoutActive()) {
            return "HALT_NEWS_BLACKOUT";
        }
        if (f.spreadPips() > f.maxAbsoluteSpreadPips()) {
            return "HALT_SPREAD_ABS";
        }
        if (f.spreadRatio() > cfg.getSpreadRatioHaltEnter()) {
            return "HALT_SPREAD_RATIO";
        }
        return null;
    }

    private TimeframeAlpharsixState classifyEntry(MicroFeatureSnapshot f, long nowMs, TimeframeAlpharsixState prev) {
        MarketAlpharsix prevAlpharsix = prev != null ? prev.alpharsix() : null;
        long prevSince = prev != null ? prev.alpharsixSinceUtcMs() : nowMs;

        // 1. HIGH_VOL_TREND entry (with Pullback Guard PB_30s < 0.25 and 15m outer channel breakout confirmation)
        boolean volEnergyTrend = f.atrRatio() > cfg.getTrendEnterAtrRatio()
                || f.microRatio() > cfg.getTrendEnterMicroRatio()
                || f.bocpdProb() > cfg.getTrendEnterBocpdProb()
                || f.volPercentile() > cfg.getTrendEnterVolPct();
        boolean bullBreakout = f.deltaMid30s() > 0.0 && f.pos15m() > cfg.getTrendEnterPos15mUpper();
        boolean bearBreakout = f.deltaMid30s() < 0.0 && f.pos15m() < cfg.getTrendEnterPos15mLower();

        if (volEnergyTrend
                && f.er30s() > cfg.getTrendEnterEr30s()
                && f.er5m() > cfg.getTrendEnterEr5m()
                && f.tickRateZ() > cfg.getTrendEnterTickZ()
                && f.pullback30s() < cfg.getTrendEnterPullbackMax()
                && (bullBreakout || bearBreakout)) {
            MarketDirection dir = bullBreakout ? MarketDirection.BULLISH : MarketDirection.BEARISH;
            long since = (prevAlpharsix == MarketAlpharsix.HIGH_VOL_TREND) ? prevSince : nowMs;
            return buildState(f, MarketAlpharsix.HIGH_VOL_TREND, dir, computeConfidence(MarketAlpharsix.HIGH_VOL_TREND, f), since, "ENTER_HIGH_VOL_TREND");
        }

        // 2. HIGH_VOL_CHOP entry (with 2m sign-flip rate F_120s and Pos_3m reversion direction)
        boolean volEnergyChop = f.atrRatio() > cfg.getChopEnterAtrRatio()
                || f.microRatio() > cfg.getChopEnterMicroRatio()
                || f.volPercentile() > cfg.getChopEnterVolPct();
        boolean choppyBehavior = f.er30s() < cfg.getChopEnterEr30sMax()
                || (f.flipRate120s() > cfg.getChopEnterFlipRateMin() && f.er5m() < cfg.getChopEnterEr5mMax());

        if (volEnergyChop && choppyBehavior) {
            MarketDirection dir = computeChopReversionDirection(f);
            long since = (prevAlpharsix == MarketAlpharsix.HIGH_VOL_CHOP) ? prevSince : nowMs;
            return buildState(f, MarketAlpharsix.HIGH_VOL_CHOP, dir, computeConfidence(MarketAlpharsix.HIGH_VOL_CHOP, f), since, "ENTER_HIGH_VOL_CHOP");
        }

        // 3. LOW_VOL_RANGE entry
        if ((f.atrRatio() < cfg.getRangeEnterAtrRatioMax() || f.volPercentile() < cfg.getRangeEnterVolPctMax())
                && f.microRatio() < cfg.getRangeEnterMicroRatioMax()
                && f.er5m() < cfg.getRangeEnterEr5mMax()) {
            long since = (prevAlpharsix == MarketAlpharsix.LOW_VOL_RANGE) ? prevSince : nowMs;
            return buildState(f, MarketAlpharsix.LOW_VOL_RANGE, MarketDirection.NEUTRAL, computeConfidence(MarketAlpharsix.LOW_VOL_RANGE, f), since, "ENTER_LOW_VOL_RANGE");
        }

        // 4. Fallback: NORMAL_MOMENTUM
        MarketDirection normalDir = f.er30s() > 0.35
                ? MarketDirection.fromSign(f.deltaMid30s())
                : MarketDirection.NEUTRAL;
        long since = (prevAlpharsix == MarketAlpharsix.NORMAL_MOMENTUM) ? prevSince : nowMs;
        return buildState(f, MarketAlpharsix.NORMAL_MOMENTUM, normalDir, computeConfidence(MarketAlpharsix.NORMAL_MOMENTUM, f), since, "ENTER_NORMAL_MOMENTUM");
    }

    private MarketDirection computeDirectionFor(MarketAlpharsix alpharsix, MicroFeatureSnapshot f, MarketDirection fallback) {
        return switch (alpharsix) {
            case HIGH_VOL_TREND -> {
                MarketDirection d = MarketDirection.fromSign(f.deltaMid30s());
                yield d == MarketDirection.NEUTRAL ? fallback : d;
            }
            case HIGH_VOL_CHOP -> computeChopReversionDirection(f);
            case NORMAL_MOMENTUM -> f.er30s() > 0.35 ? MarketDirection.fromSign(f.deltaMid30s()) : MarketDirection.NEUTRAL;
            case LOW_VOL_RANGE, HALT -> MarketDirection.NEUTRAL;
        };
    }

    /**
     * CHOP reversion direction strictly from Pos_3m (> 0.75 => BEARISH reversion, < 0.25 => BULLISH reversion, else NEUTRAL).
     */
    private MarketDirection computeChopReversionDirection(MicroFeatureSnapshot f) {
        if (f.pos3m() > cfg.getChopPos3mUpper()) {
            return MarketDirection.BEARISH;
        }
        if (f.pos3m() < cfg.getChopPos3mLower()) {
            return MarketDirection.BULLISH;
        }
        return MarketDirection.NEUTRAL;
    }

    private double computeConfidence(MarketAlpharsix alpharsix, MicroFeatureSnapshot f) {
        double raw = switch (alpharsix) {
            case HIGH_VOL_TREND -> {
                double volScore = Math.min(1.0, Math.max(f.atrRatio() / 2.2, f.volPercentile()));
                double erScore = Math.min(1.0, f.er30s() / 0.85);
                double pbScore = Math.max(0.0, 1.0 - f.pullback30s());
                yield 0.35 * volScore + 0.40 * erScore + 0.25 * pbScore;
            }
            case HIGH_VOL_CHOP -> {
                double volScore = Math.min(1.0, Math.max(f.atrRatio() / 2.0, f.volPercentile()));
                double chopScore = Math.max(1.0 - f.er30s(), f.flipRate120s());
                yield 0.45 * volScore + 0.55 * Math.min(1.0, chopScore);
            }
            case LOW_VOL_RANGE -> Math.max(0.4, Math.min(0.95, 1.0 - 0.5 * f.atrRatio() - 0.3 * f.er5m()));
            case NORMAL_MOMENTUM -> 0.55 + 0.25 * Math.min(1.0, f.er30s());
            case HALT -> 1.0;
        };
        return Math.max(0.05, Math.min(0.99, raw));
    }

    private TimeframeAlpharsixState buildState(
            MicroFeatureSnapshot f,
            MarketAlpharsix alpharsix,
            MarketDirection dir,
            double confidence,
            long alpharsixSinceUtcMs,
            String reasonCode
    ) {
        // Expose Pos_3m when in CHOP, else Pos_15m
        double pos = (alpharsix == MarketAlpharsix.HIGH_VOL_CHOP) ? f.pos3m() : f.pos15m();
        return new TimeframeAlpharsixState(
                Timeframe.MICRO,
                alpharsix,
                dir,
                alpharsix.defaultBias(),
                confidence,
                f.warmupComplete(),
                true,
                alpharsixSinceUtcMs,
                f.atrRatio(),
                f.volPercentile(),
                f.er30s(),
                pos,
                Double.NaN,
                Double.NaN,
                f.bocpdProb(),
                reasonCode
        );
    }
}
