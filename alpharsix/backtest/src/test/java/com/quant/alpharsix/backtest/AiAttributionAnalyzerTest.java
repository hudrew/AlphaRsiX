package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.metrics.AiAttributionAnalyzer;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.Bar;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AiAttributionAnalyzerTest {
    private static final Timeframe TF = Timeframe.M15;
    private static final long START = 1_700_000_000_000L;

    @Test
    void evaluatesOnlyFreshRealOosAndDoesNotReverseChopDirectionOrDiluteAgreement() {
        var bars = IntStream.range(0, 8).mapToObj(i -> {
            long ts = ts(i);
            double close = 110 - i;
            return new SymbolBacktestPipeline.BarWithFeatures(
                    new Bar("fixture", "XAUUSD", TF, ts - TF.durationMs(), ts, close, close, close, close, 1, true),
                    MarketAlpharsix.HIGH_VOL_CHOP, MarketDirection.BEARISH,
                    1, 1, 1, 1, 1, 1, 1, 1, false, "", null, null);
        }).toList();
        var assessments = List.of(call(START, "live", true), call(ts(1), "live", true),
                call(ts(1), "live", false), call(ts(1), "mOcK", true), call(ts(1), "mock_fallback", true),
                call(ts(1) + 2 * TF.durationMs(), "live", true));
        var run = new SymbolBacktestPipeline.SymbolRunResult(null, null, List.of(), Map.of(), Map.of(TF, bars),
                List.of(), null, assessments, List.of(), Map.of(), Map.of(), Map.of(TF, ts(1)),
                Map.of(), Map.of(), Map.of(), List.of());

        var report = AiAttributionAnalyzer.analyze(List.of(run));
        assertEquals(6, report.totalAssessments());
        assertEquals(2, report.evaluatedAssessments());
        assertEquals(1, report.agreeCorrectCount());
        assertEquals(1.0, report.agreeAccuracy());
        assertEquals(3400L, report.estimatedTokensUsed());
    }

    private static long ts(int i) {
        return START + (i < 2 ? i : i + 6) * TF.durationMs();
    }

    private static AiAlpharsixAssessment call(long ts, String provider, boolean agrees) {
        return new AiAlpharsixAssessment("XAUUSD", TF, ts, provider, "fixture", "",
                MarketAlpharsix.HIGH_VOL_CHOP, MarketDirection.BEARISH, 1, agrees,
                false, List.of(), "", 10, false);
    }
}
