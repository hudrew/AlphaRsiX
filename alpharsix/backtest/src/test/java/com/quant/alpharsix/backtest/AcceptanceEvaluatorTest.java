package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.InstrumentSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class AcceptanceEvaluatorTest {
    private static final InstrumentSpec SPEC = new InstrumentSpec(
            "EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
            "EUR", "USD", List.of("EUR", "USD"), 0.0001, 100_000.0, 1.0, 7.0, 2.5, 0.3, 0.6);

    @ParameterizedTest
    @CsvSource({
            "3, 2, 1, -1, true",
            "-1, -1, -2, -2, false",
            "1, 1, 2, 2, false",
            "1, 1, 5, -1, false",
            "3, -1, -1, 3, false"
    })
    void m5GateRequiresBothGroupsAndStrictImprovementOnBothMetrics(
            double alignedFirst, double alignedSecond, double conflictFirst, double conflictSecond, boolean expected
    ) {
        CompactEvalSeries series = new CompactEvalSeries(16);
        addSignal(series, MarketDirection.BULLISH, alignedFirst);
        addSignal(series, MarketDirection.BULLISH, alignedSecond);
        addSignal(series, MarketDirection.BEARISH, conflictFirst);
        addSignal(series, MarketDirection.BEARISH, conflictSecond);

        var gate = h1ConfluenceGate(series);
        assertEquals(expected, gate.passed(), gate.actual());
    }

    @Test
    void m5GateRejectsMissingConflictSamples() {
        CompactEvalSeries series = new CompactEvalSeries(16);
        addSignal(series, MarketDirection.BULLISH, 3.0);
        var gate = h1ConfluenceGate(series);
        assertFalse(gate.passed(), gate.actual());
    }

    @Test
    void doesNotRequireH1ToOutperformItsOwnDirection() {
        var result = AcceptanceEvaluator.evaluate(new CompactEvalSeries(16), Timeframe.H1, "OOS", SPEC);
        assertFalse(result.gates().stream().anyMatch(check -> check.name().startsWith("L2-4")));
    }

    private static AcceptanceEvaluator.GateCheck h1ConfluenceGate(CompactEvalSeries series) {
        return AcceptanceEvaluator.evaluate(series, Timeframe.M5, "OOS", SPEC)
                .gates().stream().filter(check -> check.name().startsWith("L2-4")).findFirst().orElseThrow();
    }

    private static void addSignal(CompactEvalSeries series, MarketDirection h1Direction, double forwardReturn) {
        Timeframe timeframe = Timeframe.M5;
        int horizon = timeframe.evalHorizonUnits();
        for (int offset = 0; offset <= horizon; offset++) {
            double mid = offset == horizon ? 100.0 + forwardReturn : 100.0;
            boolean signal = offset == 0;
            series.add(1_700_000_000_000L + series.size() * timeframe.durationMs(),
                    mid, mid, mid, 1.0, 1.0,
                    signal ? MarketAlpharsix.HIGH_VOL_TREND : MarketAlpharsix.LOW_VOL_RANGE,
                    signal ? MarketDirection.BULLISH : MarketDirection.NEUTRAL,
                    0.5, h1Direction, false, null);
        }
    }
}
