package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import org.junit.jupiter.api.Test;
import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.labeler.MicroGroundTruthLabeler;
import com.quant.alpharsix.backtest.labeler.BarGroundTruthLabeler;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;

import static com.quant.alpharsix.common.enums.MarketDirection.*;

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
    @Test
    void overlappingMicroWindowsCannotSupplyIndependentSamplesAcrossGroups() {
        var s = new CompactEvalSeries(256);
        long t = 1_700_000_000_000L;
        for (int i = 0; i <= 400; i++) {
            var pred = i % 2 == 0 ? HIGH_VOL_TREND : HIGH_VOL_CHOP;
            add(s, t + i * 1000L, 101.0 + i * 0.05, pred, BULLISH);
        }
        MicroGroundTruthLabeler.label(s, .001);
        var result = ForwardSeparationAnalyzer.analyze(s, Timeframe.MICRO, .001);
        assertEquals(221, result.returnInference().n());
        assertEquals(2, result.returnInference().nEff()); // [0,180], [181,361]
        assertEquals(1, result.returnInference().effectiveA());
        assertEquals(1, result.returnInference().effectiveB());
        assertFalse(result.returnInference().sufficient());
        assertEquals(1.0, result.deltaTcPValue());
        assertEquals(BULLISH, s.truthDirection(0));
    }

    @Test
    void barTrendDirectionIsObjectiveAndCarriesAcrossSlice() {
        var s = new CompactEvalSeries(32);
        long t = 1_700_000_000_000L;
        var tf = Timeframe.M5;
        for (int i = 0; i <= tf.evalHorizonUnits(); i++) {
            add(s, t + i * tf.durationMs(), 105.0 - 2 * i, HIGH_VOL_TREND, BULLISH);
        }
        BarGroundTruthLabeler.label(s, tf, .001);
        assertEquals(HIGH_VOL_TREND, s.truthAlpharsix(0));
        assertEquals(BEARISH, s.truthDirection(0));
        assertEquals(BEARISH, s.slice(0, 1).truthDirection(0));
        assertEquals(NEUTRAL, s.truthDirection(1));
    }

    private static void add(CompactEvalSeries s, long ts, double price, MarketAlpharsix regime, MarketDirection dir) {
        s.add(ts, price, price, price, 1.0, 1.0, regime, dir, .8, NEUTRAL, false, regime);
    }
}
