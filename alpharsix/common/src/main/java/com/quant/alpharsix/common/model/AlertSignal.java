package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;

/**
 * Real-time technical indicator alert event enriched with the concurrent MarketAlpharsix context.
 */
public record AlertSignal(
        String alertId,
        String symbol,
        Timeframe timeframe,
        long utcTimestampMs,
        String alertType,
        String category,
        String severity,
        MarketDirection direction,
        double triggerPrice,
        MarketAlpharsix alpharsixContext,
        boolean alpharsixAligned,
        String title,
        String message
) {}
