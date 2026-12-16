package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.common.enums.*;
import com.quant.alpharsix.common.model.InstrumentSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HaltToxicityAnalyzerTest {
    static final InstrumentSpec SPEC = new InstrumentSpec("XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL, "XAU", "USD",
            List.of(), 0.1, 100, 1, 0, 10, 1, 1);

    @Test
    void eventCannotCaptureItselfAndFutureSpreadsCannotRewriteEarlierEvents() {
        CompactEvalSeries series = new CompactEvalSeries(32);
        for (int i = 0; i < 12; i++) add(series, i * 1000L, 1, false);
        add(series, 12_000, 10, true);
        var prefix = HaltToxicityAnalyzer.analyze(series, SPEC);
        assertEquals(1, prefix.totalToxicMoments());
        assertEquals(0, prefix.capturedToxicMoments());

        add(series, 13_000, 15, false);
        for (int i = 14; i < 45; i++) add(series, i * 1000L, 900, false);
        var extended = HaltToxicityAnalyzer.analyze(series, SPEC);
        assertEquals(33, extended.totalToxicMoments());
        assertEquals(1, extended.capturedToxicMoments());
    }

    @Test
    void expiredBaselineCannotAuthorizeSpreadToxicityAtReopen() {
        CompactEvalSeries series = new CompactEvalSeries(32);
        add(series, 1000, 100, true);
        add(series, 3_602_000, 10, true);
        assertEquals(0, HaltToxicityAnalyzer.analyze(series, SPEC).totalToxicMoments());
        add(series, 3_603_000, 11, false);
        add(series, 3_603_000, 25, false);
        assertEquals(1, HaltToxicityAnalyzer.analyze(series, SPEC).totalToxicMoments(),
                "duplicate timestamps may count only once");
        assertEquals(1, HaltToxicityAnalyzer.analyze(series, SPEC).capturedToxicMoments());
    }

    private static void add(CompactEvalSeries series, long time, double spread, boolean halt) {
        series.add(time, 100, 100, 100, spread, 1,
                halt ? MarketAlpharsix.HALT : MarketAlpharsix.NORMAL_MOMENTUM,
                MarketDirection.NEUTRAL, 0, MarketDirection.NEUTRAL, false, null);
    }
}
