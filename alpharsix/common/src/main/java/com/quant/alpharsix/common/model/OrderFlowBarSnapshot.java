package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.Timeframe;

/**
 * Strictly causal per-bar approximate order flow (buy/sell delta, session CVD)
 * and capital-bomb anomaly detection snapshot.
 * sourceMode: EXCHANGE_VOL | TICK_PROXY | BAR_PROXY | L2_EXCHANGE (reserved for future live L2).
 */
public record OrderFlowBarSnapshot(
        String symbol,
        Timeframe timeframe,
        long utcTimestampMs,
        String sourceMode,
        double buyVolume,
        double sellVolume,
        double barDelta,
        double cvd,
        double buyRatio,
        String bombDirection,
        double bombIntensity,
        String bombReason
) {
    public boolean hasBomb() {
        return bombDirection != null && !"NONE".equals(bombDirection);
    }
}
