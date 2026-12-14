package com.quant.alpharsix.common.model;

public record DataQualityStats(
        String sourceId,
        String symbol,
        long totalRowsRead,
        long validTicksEmitted,
        long forwardFilledSides,
        long droppedInvalidPriceRows,
        long droppedOutOfOrderRows,
        long sameMillisecondTicks,
        long marketGapsDetected,
        double inferredRawTickSize,
        long firstTickUtcMs,
        long lastTickUtcMs,
        double minSpreadPips,
        double maxSpreadPips,
        double meanSpreadPips
) {}
