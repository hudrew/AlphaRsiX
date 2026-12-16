package com.quant.alpharsix.backtest.labeler;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EvaluationTimeSplitTest {
    @Test
    void commonUtcCutDoesNotDependOnSamplingDensityAndExcludesExactIsBoundary() {
        long start = 2_000_000_000L;
        long cut = EvaluationTimeSplit.cut(start, start + 3_600_000L, .5);
        var micro = EvaluationTimeSplit.partition(series(cut - 181_000, cut - 180_000,
                cut + 179_999, cut + 180_000, cut + 180_001), Timeframe.MICRO, cut);
        var m5 = EvaluationTimeSplit.partition(series(cut - 900_001, cut - 900_000, cut,
                cut + 899_999, cut + 900_000), Timeframe.M5, cut);
        assertEquals(start + 1_800_000L, cut);
        assertEquals(1, micro.inSample().size());
        assertEquals(2, micro.outOfSample().size());
        assertEquals(cut + 180_000, micro.outOfSample().utcMs(0));
        assertEquals(1, m5.inSample().size());
        assertEquals(1, m5.outOfSample().size());
        assertEquals(cut + 900_000, m5.outOfSample().utcMs(0));
    }

    @Test
    void shortDailyHistoryAndMissingSpanDoNotFallBackToRowSplit() {
        long cut = 2_000_000_000L;
        var daily = EvaluationTimeSplit.partition(series(cut - 86_400_000, cut, cut + 86_400_000),
                Timeframe.D1, cut);
        assertTrue(daily.inSample().isEmpty());
        assertTrue(daily.outOfSample().isEmpty());
        assertNull(EvaluationTimeSplit.cut(Long.MAX_VALUE, Long.MIN_VALUE, .66));
        assertTrue(EvaluationTimeSplit.partition(series(cut), Timeframe.H1, null).outOfSample().isEmpty());
    }

    private static CompactEvalSeries series(long... times) {
        CompactEvalSeries series = new CompactEvalSeries(8);
        for (long time : times) {
            series.add(time, 100, 101, 99, 1, 1, MarketAlpharsix.NORMAL_MOMENTUM,
                    MarketDirection.NEUTRAL, .5, MarketDirection.NEUTRAL, false, null);
        }
        return series;
    }
}
