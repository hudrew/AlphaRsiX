package com.quant.alpharsix.engine.feature;

import com.quant.alpharsix.engine.buffer.SecondGridSampler;

/**
 * Wrapper delegating to SecondGridSampler's local-first Z_tick with a long-history fallback.
 */
public final class TickRateZScoreCalc {
    private TickRateZScoreCalc() {}

    public static double compute(SecondGridSampler sampler) {
        return sampler.computeTickRateZScore();
    }
}
