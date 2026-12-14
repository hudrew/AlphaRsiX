package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.Timeframe;

/**
 * Strictly causal technical indicator snapshot computed at a closed (or provisional) bar.
 */
public record IndicatorSnapshot(
        String symbol,
        Timeframe timeframe,
        long utcTimestampMs,
        double closePrice,
        double volume,
        double volumeRatio,
        double ema9,
        double ema21,
        double ema55,
        double ema200,
        String emaAlignment,
        double macdLine,
        double macdSignal,
        double macdHist,
        double rsi14,
        double kdjK,
        double kdjD,
        double kdjJ,
        double bollUpper,
        double bollMid,
        double bollLower,
        double bollWidthPct,
        boolean bollSqueeze,
        double vwap,
        double pocPrice,
        double vahPrice,
        double valPrice,
        boolean warmedUp
) {}
