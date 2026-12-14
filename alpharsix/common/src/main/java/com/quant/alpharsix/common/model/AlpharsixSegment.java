package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;

public record AlpharsixSegment(
        String runId,
        String symbol,
        Timeframe timeframe,
        MarketAlpharsix alpharsix,
        MarketDirection direction,
        long startUtcMs,
        long endUtcMs,
        long durationSec,
        int barCount,
        double entryMid,
        double exitMid,
        double mfeAtr,
        double maeAtr
) {}
