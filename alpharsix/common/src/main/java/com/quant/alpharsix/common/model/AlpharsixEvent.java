package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.HaltAction;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.StrategyBias;
import com.quant.alpharsix.common.enums.Timeframe;

public record AlpharsixEvent(
        String sourceId,
        String symbol,
        Timeframe timeframe,
        long utcTimestampMs,
        MarketAlpharsix previousAlpharsix,
        MarketAlpharsix newAlpharsix,
        MarketDirection direction,
        StrategyBias strategyBias,
        HaltAction haltAction,
        double confidence,
        boolean executionHaltActive,
        double midPrice,
        double spreadPips,
        double atrRatio,
        double volPercentile,
        double efficiencyRatio,
        double rangePosition,
        double adx,
        double choppinessIndex,
        double extraScore,
        String reasonCode
) {}
