package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.Timeframe;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

public record MultiTimeframeSnapshot(
        String symbol,
        long utcTimestampMs,
        double latestMid,
        double spreadPips,
        boolean executionHaltActive,
        String haltReason,
        Map<Timeframe, TimeframeAlpharsixState> states,
        int microAlignmentScore,
        int intradayAlignmentScore,
        int macroAlignmentScore,
        int overallAlignmentScore,
        String summaryBadge
) {
    public MultiTimeframeSnapshot {
        if (states == null || states.isEmpty()) {
            states = Collections.emptyMap();
        } else {
            EnumMap<Timeframe, TimeframeAlpharsixState> copy = new EnumMap<>(Timeframe.class);
            copy.putAll(states);
            states = Collections.unmodifiableMap(copy);
        }
    }
}
