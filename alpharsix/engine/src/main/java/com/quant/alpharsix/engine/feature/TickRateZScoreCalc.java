package com.quant.alpharsix.engine.feature;

import com.quant.alpharsix.engine.buffer.SecondGridSampler;

/**
 * Wrapper delegating to SecondGridSampler's dual-baseline Z_tick = min(Z_30m, Z_24h).
 */
public final class TickRateZScoreCalc {
    private TickRateZScoreCalc() {}

    public static double compute(SecondGridSampler sampler) {
        return sampler.computeTickRateZScore();
    }
}
