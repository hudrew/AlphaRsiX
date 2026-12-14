package com.quant.alpharsix.engine.feature;

import com.quant.alpharsix.common.enums.Timeframe;

/**
 * Immutable feature snapshot for L2/L3 Bar-level alpharsix classification (M5 ~ D1).
 */
public record BarFeatureSnapshot(
        Timeframe timeframe,
        long utcTimestampMs,
        long closedBarIndex,
        boolean barConfirmed,
        boolean warmupComplete,
        double closePrice,
        double atr5,
        double atr20,
        double medianTr20,
        double atrRatio,
        double volPercentile,
        double er10,
        double adx14,
        double deltaAdx,
        double plusDi,
        double minusDi,
        double choppiness14,
        double wickRatio3,
        double pos10
) {}
