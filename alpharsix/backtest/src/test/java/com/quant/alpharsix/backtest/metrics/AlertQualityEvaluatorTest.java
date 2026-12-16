package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.common.enums.*;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.InstrumentSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AlertQualityEvaluatorTest {
    private static final InstrumentSpec SPEC = new InstrumentSpec("XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL, "XAU", "USD",
            List.of(), 0.1, 100, 1, 0, 10, 1, 1);
    private static final long START = 60_000L;

    @Test
    void microUsesFullQuoteTimelineAndGrossGainBecomesNetLoss() {
        var results = evaluate(false);
        assertEquals(1, results.observations().size());
        assertEquals(-0.2, results.observations().getFirst().netForwardAtr(), 0.0001);
    }

    @Test
    void microExcludesGapsBeforeMaturity() {
        assertTrue(evaluate(true).observations().isEmpty());
    }

    @Test
    void gradeRequiresTwentyEligibleObservations() {
        var fixture = new SymbolBacktestPipeline.SymbolRunResult(SPEC, null, List.of(), Map.of(), Map.of(),
                List.of(), null, List.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), List.of());
        var hit = new AlertQualityEvaluator.Observation("TEST", "test", true, 0.4, 0.5, 0.1);
        var report19 = AlertQualityEvaluator.evaluate(List.of(fixture), v ->
                new AlertQualityEvaluator.SymbolObservations("XAUUSD", java.util.Collections.nCopies(19, hit)));
        var report20 = AlertQualityEvaluator.evaluate(List.of(fixture), v ->
                new AlertQualityEvaluator.SymbolObservations("XAUUSD", java.util.Collections.nCopies(20, hit)));
        assertEquals("N/A", report19.byAlertType().getFirst().qualityGrade());
        assertEquals("A", report20.byAlertType().getFirst().qualityGrade());
    }

    private static AlertQualityEvaluator.SymbolObservations evaluate(boolean addGap) {
        CompactEvalSeries source = new CompactEvalSeries(64);
        for (int k = 0; k <= 30; k++) {
            if (addGap && k >= 8 && k <= 15) continue;
            double mid = k == 30 ? 100.2 : 100.0;
            source.add(START + k * 10_000L, mid, mid, mid, 2.0, 1.0,
                    MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.BULLISH, .5,
                    MarketDirection.BULLISH, false, null);
        }
        AlertSignal signal = new AlertSignal("id", "XAUUSD", Timeframe.MICRO, START, "TEST", "test",
                "L1", MarketDirection.BULLISH, 100, MarketAlpharsix.NORMAL_MOMENTUM, true, "", "");
        return AlertQualityEvaluator.evaluateSymbol(SPEC, List.of(signal), Map.of(Timeframe.MICRO, START),
                Map.of(), source);
    }
}
