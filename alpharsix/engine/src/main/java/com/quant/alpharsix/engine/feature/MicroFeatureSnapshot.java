package com.quant.alpharsix.engine.feature;

/**
 * Immutable feature snapshot for L1 MICRO alpharsix classification.
 */
public record MicroFeatureSnapshot(
        long utcTimestampMs,
        boolean warmupComplete,
        boolean reopenGuardActive,
        boolean newsBlackoutActive,
        String newsEventName,
        double midPrice,
        double spreadPips,
        double spreadRatio,
        double maxAbsoluteSpreadPips,
        double atrBase,
        double atrRatio,
        double microRatio,
        double volPercentile,
        double er30s,
        double er5m,
        double deltaMid30s,
        double pullback30s,
        double pos15m,
        double pos3m,
        double flipRate120s,
        double tickRateZ,
        double bocpdProb
) {}
