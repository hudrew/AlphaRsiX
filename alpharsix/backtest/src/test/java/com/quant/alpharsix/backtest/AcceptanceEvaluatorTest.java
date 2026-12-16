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

    @Test
    void rejectsZeroDetectedTrendEpisodes() {
        var series = new CompactEvalSeries(16);
        for (int i = 0; i < 8; i++) {
            series.add(1_700_000_000_000L + i * Timeframe.M5.durationMs(), 100, 100, 100, 0, 1,
                    MarketAlpharsix.LOW_VOL_RANGE, MarketDirection.NEUTRAL, 0.5,
                    MarketDirection.NEUTRAL, false, null);
        }
        var report = AcceptanceEvaluator.evaluate(series, Timeframe.M5, "OOS", SPEC);
        assertFalse(report.gates().stream().filter(g -> g.name().startsWith("L2-2")).findFirst().orElseThrow().passed());
    }

    @Test
    void microBaselineUsesClockAndProbeSeparatesVetoFromRewrite() {
        var series = new CompactEvalSeries(16);
        long t = 1_700_000_000_000L;
        for (int i = 0; i < 10; i++) {
            series.add(t + i * 60_000L, 100 + i, 100 + i, 100 + i, 0, 1,
                    MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH, 0.9,
                    MarketDirection.NEUTRAL, i == 0, MarketAlpharsix.HIGH_VOL_CHOP);
            series.setTruth(i, MarketAlpharsix.HIGH_VOL_TREND, true);
        }
        var baseline = com.quant.alpharsix.backtest.signal.UnconditionalBaseline.evaluate(series, Timeframe.MICRO, SPEC);
        assertEquals(2, baseline.unconditionalNormal().trades());
        var probe = com.quant.alpharsix.backtest.signal.StandardHorizonSignalProbe.evaluate(series, Timeframe.MICRO, SPEC, true);
        assertEquals(2, probe.fixedNormal().trades());
        assertEquals(0.0, probe.fixedNormal().winRate());
    }

    @Test
    void wrongTrendDirectionIsNotADirectionalTruePositive() {
        var series = new CompactEvalSeries(16);
        addSignal(series, MarketDirection.BULLISH, 3.0);
        addSignal(series, MarketDirection.BULLISH, -3.0);
        var result = AcceptanceEvaluator.evaluate(series, Timeframe.M5, "OOS", SPEC);
        assertEquals(1.0, result.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND));
        assertEquals(2, result.directionalTrendPredictions());
        assertEquals(1, result.directionalTrendHits());
        assertEquals(.5, result.directionalTrendPrecision());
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
