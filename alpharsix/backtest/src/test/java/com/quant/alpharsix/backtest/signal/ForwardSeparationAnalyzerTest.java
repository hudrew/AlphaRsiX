package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static com.quant.alpharsix.common.enums.MarketAlpharsix.*;
import static org.junit.jupiter.api.Assertions.*;

class ForwardSeparationAnalyzerTest {
    @Test
    void bothPopulatedHighVolBucketsMustClearNormalAndRange() {
        var means = new EnumMap<MarketAlpharsix, Double>(Map.of(
                HIGH_VOL_TREND, 4.0, HIGH_VOL_CHOP, 1.0, NORMAL_MOMENTUM, 3.0, LOW_VOL_RANGE, 2.0));
        var buckets = new EnumMap<MarketAlpharsix, List<Double>>(MarketAlpharsix.class);
        means.forEach((key, mean) -> buckets.put(key, List.of(mean)));
        assertFalse(ForwardSeparationAnalyzer.orderedVolatility(means, buckets));
        buckets.put(HIGH_VOL_CHOP, List.of());
        assertTrue(ForwardSeparationAnalyzer.orderedVolatility(means, buckets));
        buckets.put(NORMAL_MOMENTUM, List.of());
        buckets.put(HIGH_VOL_CHOP, List.of(1.0));
        assertFalse(ForwardSeparationAnalyzer.orderedVolatility(means, buckets));
    }
}
