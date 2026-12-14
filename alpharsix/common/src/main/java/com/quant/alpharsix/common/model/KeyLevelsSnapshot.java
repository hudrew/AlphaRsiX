package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.Timeframe;

import java.util.List;

/**
 * Strictly causal key levels matrix snapshot (pivots, prior ranges, round numbers,
 * confluence support/resistance zones, and high-probability liquidity sweep zones).
 */
public record KeyLevelsSnapshot(
        String symbol,
        Timeframe timeframe,
        long utcTimestampMs,
        double referencePrice,
        double bullBearPivot,
        double atrEstimate,
        List<KeyLevelItem> rawLevels,
        List<KeyLevelZone> confluenceZones,
        List<KeyLevelItem> sweepZones
) {}
