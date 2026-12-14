package com.quant.alpharsix.common.model;

public record NormalizedTick(
        String sourceId,
        String symbol,
        long utcTimestampMs,
        double bid,
        double ask,
        double mid,
        double spreadPrice,
        double spreadPips,
        double rawTickSize,
        double lastPrice,
        double tradeVolume
) {
    public static NormalizedTick of(
            String sourceId,
            InstrumentSpec spec,
            long utcTimestampMs,
            double bid,
            double ask,
            double rawTickSize
    ) {
        double mid = (bid + ask) * 0.5;
        double spreadPrice = ask - bid;
        double spreadPips = spreadPrice / spec.pipSize();
        return new NormalizedTick(
                sourceId,
                spec.symbol(),
                utcTimestampMs,
                bid,
                ask,
                mid,
                spreadPrice,
                spreadPips,
                rawTickSize,
                0.0,
                0.0
        );
    }
}
