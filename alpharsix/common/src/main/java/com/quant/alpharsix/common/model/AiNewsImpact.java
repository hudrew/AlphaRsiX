package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.MarketDirection;

public record AiNewsImpact(
        String eventId,
        String symbol,
        String severity,
        int recommendedBlackoutBeforeSec,
        int recommendedBlackoutAfterSec,
        MarketDirection macroBias,
        String impactSummary
) {}
