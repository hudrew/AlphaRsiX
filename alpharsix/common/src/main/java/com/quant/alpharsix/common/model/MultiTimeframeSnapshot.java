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
        String summaryBadge, TickProvenance tickProvenance
) {
    public MultiTimeframeSnapshot(String symbol, long time, double mid, double spread, boolean halt,
                                  String reason, Map<Timeframe, TimeframeAlpharsixState> states,
                                  int micro, int intraday, int macro, int overall, String badge) {
        this(symbol, time, mid, spread, halt, reason, states, micro, intraday, macro, overall, badge, TickProvenance.UNKNOWN);
    }

    public MultiTimeframeSnapshot withTickProvenance(TickProvenance provenance) {
        if (tickProvenance == provenance) return this;
        return new MultiTimeframeSnapshot(symbol, utcTimestampMs, latestMid, spreadPips, executionHaltActive,
                haltReason, states, microAlignmentScore, intradayAlignmentScore, macroAlignmentScore,
                overallAlignmentScore, summaryBadge, provenance);
    }

    public MultiTimeframeSnapshot {
        if (tickProvenance == null) tickProvenance = TickProvenance.UNKNOWN;
        if (states == null || states.isEmpty()) {
            states = Collections.emptyMap();
        } else {
            EnumMap<Timeframe, TimeframeAlpharsixState> copy = new EnumMap<>(Timeframe.class);
            copy.putAll(states);
            states = Collections.unmodifiableMap(copy);
        }
    }
}
