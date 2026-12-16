package com.quant.alpharsix.engine.fsm;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.AlpharsixClassifier;
import com.quant.alpharsix.engine.config.BarAlpharsixConfig;
import com.quant.alpharsix.engine.feature.BarFeatureSnapshot;

/**
 * Low-lag, bidirectional-hysteresis FSM for L2/L3 Bar timeframes (M5, M10, M15, M30, H1, H4, D1).
 * Supports both high-volatility breakouts and smooth bulldozer trends, while NEVER letting HALT erase structure.
 */
public final class BarAlpharsixStateMachine implements AlpharsixClassifier<BarFeatureSnapshot> {
    private final BarAlpharsixConfig cfg;
    private long lastConfirmedTransitionBarIndex = -1000L;

    public BarAlpharsixStateMachine(BarAlpharsixConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public String classifierId() {
        return "RULE_FSM_BAR_V1_8";
    }

    @Override
    public TimeframeAlpharsixState classify(BarFeatureSnapshot f, TimeframeAlpharsixState prev) {
        long nowMs = f.utcTimestampMs();
        if (!f.warmupComplete()) {
            long since = prev != null ? prev.alpharsixSinceUtcMs() : nowMs;
            return buildState(f, MarketAlpharsix.LOW_VOL_RANGE, MarketDirection.NEUTRAL, 0.25, since, "BAR_WARMUP");
        }

        MarketAlpharsix prevAlpharsix = (prev != null && prev.warmupComplete()) ? prev.alpharsix() : null;
        long sinceMs = (prev != null && prev.warmupComplete()) ? prev.alpharsixSinceUtcMs() : nowMs;

        // Hold through N subsequent closed bars; N=0 disables the lock.
        if (prevAlpharsix != null && cfg.getMinDwellBars() > 0
                && f.closedBarIndex() - lastConfirmedTransitionBarIndex <= cfg.getMinDwellBars()) {
            MarketDirection dir = computeDirectionFor(prevAlpharsix, f, prev.direction());
            return buildState(f, prevAlpharsix, dir, computeConfidence(prevAlpharsix, f), sinceMs, "BAR_MIN_DWELL_HOLD");
        }

        // Hysteresis hold
        if (prevAlpharsix == MarketAlpharsix.HIGH_VOL_TREND) {
            boolean holdTrend = (f.atrRatio() > cfg.getTrendHoldAtrRatio() || f.volPercentile() > cfg.getTrendHoldVolPct())
                    && f.er10() > cfg.getTrendHoldEr10()
                    && f.adx14() > cfg.getTrendHoldAdxMin();
            if (holdTrend) {
                MarketDirection dir = computeDirectionFor(MarketAlpharsix.HIGH_VOL_TREND, f, prev.direction());
                return buildState(f, MarketAlpharsix.HIGH_VOL_TREND, dir, computeConfidence(MarketAlpharsix.HIGH_VOL_TREND, f), sinceMs, "BAR_HOLD_TREND");
            }
        } else if (prevAlpharsix == MarketAlpharsix.HIGH_VOL_CHOP) {
            boolean holdChop = (f.atrRatio() > cfg.getChopHoldAtrRatio() || f.volPercentile() > cfg.getChopHoldVolPct())
                    && (f.choppiness14() > cfg.getChopHoldChopMin() || f.er10() < cfg.getChopHoldEr10Max());
            if (holdChop) {
                MarketDirection dir = computeChopReversionDirection(f);
                return buildState(f, MarketAlpharsix.HIGH_VOL_CHOP, dir, computeConfidence(MarketAlpharsix.HIGH_VOL_CHOP, f), sinceMs, "BAR_HOLD_CHOP");
            }
        } else if (prevAlpharsix == MarketAlpharsix.LOW_VOL_RANGE) {
            boolean holdRange = (f.atrRatio() < cfg.getRangeHoldAtrRatioMax() || f.volPercentile() < cfg.getRangeHoldVolPctMax())
                    && f.adx14() < cfg.getRangeHoldAdxMax()
                    && f.er10() < cfg.getRangeHoldEr10Max();
            if (holdRange) {
                return buildState(f, MarketAlpharsix.LOW_VOL_RANGE, MarketDirection.NEUTRAL, computeConfidence(MarketAlpharsix.LOW_VOL_RANGE, f), sinceMs, "BAR_HOLD_RANGE");
            }
        }

        // Entry evaluation
        TimeframeAlpharsixState next = classifyEntry(f, prevAlpharsix, sinceMs);
        if (f.barConfirmed() && prevAlpharsix != next.alpharsix()) {
            lastConfirmedTransitionBarIndex = f.closedBarIndex();
        }
        return next;
    }

    private TimeframeAlpharsixState classifyEntry(BarFeatureSnapshot f, MarketAlpharsix prevAlpharsix, long prevSince) {
        long nowMs = f.utcTimestampMs();

        // 1. HIGH_VOL_TREND (High-Vol Breakout OR Smooth Bulldozer) + Low-Lag ADX/dADX + Donchian(10) outer confirmation
        boolean highVolBreakout = (f.atrRatio() > cfg.getTrendEnterAtrRatio() || f.volPercentile() > cfg.getTrendEnterVolPct())
                && f.er10() > cfg.getTrendEnterEr10()
                && f.choppiness14() < cfg.getTrendEnterChopMax();
        boolean bulldozerTrend = f.atrRatio() > cfg.getBulldozerEnterAtrRatio()
                && f.er10() > cfg.getBulldozerEnterEr10()
                && f.choppiness14() < cfg.getBulldozerEnterChopMax();
        boolean adxConfirm = f.adx14() > cfg.getTrendConfirmAdxStrong()
                || (f.adx14() > cfg.getTrendConfirmAdxAccel() && f.deltaAdx() > 0.0);

        boolean bullConfirm = f.plusDi() >= f.minusDi() && f.pos10() > cfg.getTrendDonchianUpper();
        boolean bearConfirm = f.minusDi() > f.plusDi() && f.pos10() < cfg.getTrendDonchianLower();

        if ((highVolBreakout || bulldozerTrend) && adxConfirm && (bullConfirm || bearConfirm)) {
            MarketDirection dir = bullConfirm ? MarketDirection.BULLISH : MarketDirection.BEARISH;
            long since = (prevAlpharsix == MarketAlpharsix.HIGH_VOL_TREND) ? prevSince : nowMs;
            String reason = highVolBreakout ? "BAR_ENTER_TREND_BREAKOUT" : "BAR_ENTER_TREND_BULLDOZER";
            return buildState(f, MarketAlpharsix.HIGH_VOL_TREND, dir, computeConfidence(MarketAlpharsix.HIGH_VOL_TREND, f), since, reason);
        }

        // 2. HIGH_VOL_CHOP
        boolean highVolChop = (f.atrRatio() > cfg.getChopEnterAtrRatio() || f.volPercentile() > cfg.getChopEnterVolPct())
                && (f.choppiness14() > cfg.getChopEnterChopMin()
                || (f.er10() < cfg.getChopEnterEr10Max() && f.wickRatio3() > cfg.getChopEnterWickRatioMin()));
        if (highVolChop) {
            MarketDirection dir = computeChopReversionDirection(f);
            long since = (prevAlpharsix == MarketAlpharsix.HIGH_VOL_CHOP) ? prevSince : nowMs;
            return buildState(f, MarketAlpharsix.HIGH_VOL_CHOP, dir, computeConfidence(MarketAlpharsix.HIGH_VOL_CHOP, f), since, "BAR_ENTER_CHOP");
        }

        // 3. LOW_VOL_RANGE
        if ((f.atrRatio() < cfg.getRangeEnterAtrRatioMax() || f.volPercentile() < cfg.getRangeEnterVolPctMax())
                && f.adx14() < cfg.getRangeEnterAdxMax()
                && f.er10() < cfg.getRangeEnterEr10Max()) {
            long since = (prevAlpharsix == MarketAlpharsix.LOW_VOL_RANGE) ? prevSince : nowMs;
            return buildState(f, MarketAlpharsix.LOW_VOL_RANGE, MarketDirection.NEUTRAL, computeConfidence(MarketAlpharsix.LOW_VOL_RANGE, f), since, "BAR_ENTER_RANGE");
        }

        // 4. Fallback: NORMAL_MOMENTUM
        MarketDirection normalDir = computeNormalDirection(f);
        long since = (prevAlpharsix == MarketAlpharsix.NORMAL_MOMENTUM) ? prevSince : nowMs;
        return buildState(f, MarketAlpharsix.NORMAL_MOMENTUM, normalDir, computeConfidence(MarketAlpharsix.NORMAL_MOMENTUM, f), since, "BAR_ENTER_NORMAL");
    }

    private MarketDirection computeDirectionFor(MarketAlpharsix alpharsix, BarFeatureSnapshot f, MarketDirection fallback) {
        return switch (alpharsix) {
            case HIGH_VOL_TREND -> {
                if (f.plusDi() > f.minusDi()) yield MarketDirection.BULLISH;
                if (f.minusDi() > f.plusDi()) yield MarketDirection.BEARISH;
                yield fallback;
            }
            case HIGH_VOL_CHOP -> computeChopReversionDirection(f);
            case NORMAL_MOMENTUM -> computeNormalDirection(f);
            case LOW_VOL_RANGE, HALT -> MarketDirection.NEUTRAL;
        };
    }

    private MarketDirection computeChopReversionDirection(BarFeatureSnapshot f) {
        if (f.pos10() > cfg.getChopPos10Upper()) {
            return MarketDirection.BEARISH;
        }
        if (f.pos10() < cfg.getChopPos10Lower()) {
            return MarketDirection.BULLISH;
        }
        return MarketDirection.NEUTRAL;
    }

    private MarketDirection computeNormalDirection(BarFeatureSnapshot f) {
        double diff = f.plusDi() - f.minusDi();
        if (Math.abs(diff) > cfg.getNormalDiDiffMin()) {
            return diff > 0.0 ? MarketDirection.BULLISH : MarketDirection.BEARISH;
        }
        return MarketDirection.NEUTRAL;
    }

    private double computeConfidence(MarketAlpharsix alpharsix, BarFeatureSnapshot f) {
        double raw = switch (alpharsix) {
            case HIGH_VOL_TREND -> {
                double adxScore = Math.min(1.0, f.adx14() / 45.0);
                double erScore = Math.min(1.0, f.er10() / 0.75);
                double chopScore = Math.max(0.0, 1.0 - f.choppiness14() / 70.0);
                yield 0.35 * adxScore + 0.35 * erScore + 0.30 * chopScore;
            }
            case HIGH_VOL_CHOP -> {
                double volScore = Math.min(1.0, Math.max(f.atrRatio() / 1.8, f.volPercentile()));
                double chopScore = Math.min(1.0, Math.max(f.choppiness14() / 75.0, f.wickRatio3()));
                yield 0.45 * volScore + 0.55 * chopScore;
            }
            case LOW_VOL_RANGE -> Math.max(0.4, Math.min(0.95, 1.0 - 0.5 * f.atrRatio() - 0.015 * f.adx14()));
            case NORMAL_MOMENTUM -> 0.50 + 0.25 * Math.min(1.0, f.er10());
            case HALT -> 1.0;
        };
        return Math.max(0.05, Math.min(0.99, raw));
    }

    private TimeframeAlpharsixState buildState(
            BarFeatureSnapshot f,
            MarketAlpharsix alpharsix,
            MarketDirection dir,
            double confidence,
            long alpharsixSinceUtcMs,
            String reasonCode
    ) {
        return new TimeframeAlpharsixState(
                f.timeframe(),
                alpharsix,
                dir,
                alpharsix.defaultBias(),
                confidence,
                f.warmupComplete(),
                f.barConfirmed(),
                alpharsixSinceUtcMs,
                f.atrRatio(),
                f.volPercentile(),
                f.er10(),
                f.pos10(),
                f.adx14(),
                f.choppiness14(),
                f.wickRatio3(),
                reasonCode
        );
    }
}
