package com.quant.alpharsix.engine.feature;

import com.quant.alpharsix.engine.buffer.SecondGridSampler;

/**
 * Spread anomaly ratio: R_spread = spreadPrice(t) / max(Median_60m(spreadPrice), priceEpsilon).
 */
public final class SpreadRatioCalc {
    private SpreadRatioCalc() {}

    public static double compute(double currentSpreadPrice, SecondGridSampler sampler, double priceEpsilon) {
        double med = sampler.medianSpread60m();
        if (sampler.spreadSampleCount() < 10 || med <= 0.0) {
            return 1.0;
        }
        return currentSpreadPrice / Math.max(med, priceEpsilon);
    }
}
