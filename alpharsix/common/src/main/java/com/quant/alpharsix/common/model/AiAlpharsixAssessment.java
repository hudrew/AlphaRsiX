package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;

import java.util.List;

public record AiAlpharsixAssessment(
        String symbol,
        Timeframe timeframe,
        long utcTimestampMs,
        String provider,
        String model,
        String inputHash,
        MarketAlpharsix aiAlpharsix,
        MarketDirection aiDirection,
        double aiConfidence,
        boolean agreeWithQuant,
        boolean vetoRecommended,
        List<String> keyPatterns,
        String reasoningSummary,
        long latencyMs,
        boolean fromCache
) {
    public AiAlpharsixAssessment {
        keyPatterns = keyPatterns == null ? List.of() : List.copyOf(keyPatterns);
    }
}
