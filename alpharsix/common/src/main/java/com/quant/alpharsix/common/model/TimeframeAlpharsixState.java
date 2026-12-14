package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.StrategyBias;
import com.quant.alpharsix.common.enums.Timeframe;

public record TimeframeAlpharsixState(
        Timeframe timeframe,
        MarketAlpharsix alpharsix,
        MarketDirection direction,
        StrategyBias recommendedBias,
        double confidence,
        boolean warmupComplete,
        boolean barConfirmed,
        long alpharsixSinceUtcMs,
        double atrRatio,
        double volPercentile,
        double efficiencyRatio,
        double rangePosition,
        double adx,
        double choppinessIndex,
        double extraScore,
        String reasonCode
) {}
