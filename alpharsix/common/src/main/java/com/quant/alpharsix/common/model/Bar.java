package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.Timeframe;

public record Bar(
        String sourceId,
        String symbol,
        Timeframe timeframe,
        long openTimeUtcMs,
        long closeTimeUtcMs,
        double open,
        double high,
        double low,
        double close,
        long tickCount,
        boolean closed
) {
    public double range() {
        return high - low;
    }

    public double body() {
        return Math.abs(close - open);
    }

    public double trueRange(double prevClose) {
        if (Double.isNaN(prevClose) || prevClose <= 0.0) {
            return high - low;
        }
        double hl = high - low;
        double hc = Math.abs(high - prevClose);
        double lc = Math.abs(low - prevClose);
        return Math.max(hl, Math.max(hc, lc));
    }
}
