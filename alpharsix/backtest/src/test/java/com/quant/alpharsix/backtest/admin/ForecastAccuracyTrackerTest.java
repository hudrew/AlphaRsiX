package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.admin.ForecastAccuracyTracker.Forecast;
import com.quant.alpharsix.backtest.admin.ForecastAccuracyTracker.Issuance;
import com.quant.alpharsix.backtest.admin.ForecastAccuracyTracker.ObservedBar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ForecastAccuracyTrackerTest {
    private static final long AS_OF = 1_800_000;
    private static final long HORIZON = 180_000;
    @TempDir Path output;

    @Test
    void overCapacityBatchLeavesExistingLedgerUntouched() throws Exception {
        var ledger = new ForecastAccuracyTracker(output);
        var prediction = forecast(AS_OF, .7, 1.0);
        var initial = IntStream.range(0, 19_999).mapToObj(n -> new Issuance(prediction, "existing-" + n)).toList();
        assertEquals(19_999, ledger.recordBatch(initial));
        Path path = output.resolve("forecast_ledger.jsonl");
        var bytes = Files.readAllBytes(path);
        assertThrows(IOException.class, () -> ledger.recordBatch(List.of(
                new Issuance(prediction, "would-fit"), new Issuance(prediction, "over-capacity"))));
        assertArrayEquals(bytes, Files.readAllBytes(path));
        assertEquals(1, ledger.recordBatch(List.of(new Issuance(prediction, "would-fit"))));
    }

    @Test
    void batchPreservesFirstIssuanceAndProducesTheSameLedgerAsIndividualWrites(@TempDir Path serial) throws Exception {
        var batch = List.of(new Issuance(forecast(AS_OF, .7, 1.0), "event-a"),
                new Issuance(forecast(AS_OF, .8, 1.0), "event-a"),
                new Issuance(forecast(AS_OF, .8, 1.0), "event-b"));
        var ledger = new ForecastAccuracyTracker(output);
        assertEquals(0, ledger.recordBatch(List.of()));
        assertFalse(Files.exists(output.resolve("forecast_ledger.jsonl")));
        assertEquals(2, ledger.recordBatch(batch));
        var oneAtATime = new ForecastAccuracyTracker(serial);
        for (var issuance : batch) oneAtATime.record(issuance.forecast(), issuance.scopeKey());
        var original = Files.readAllBytes(output.resolve("forecast_ledger.jsonl"));
        assertArrayEquals(Files.readAllBytes(serial.resolve("forecast_ledger.jsonl")), original);
        assertEquals(0, ledger.recordBatch(batch));
        assertArrayEquals(original, Files.readAllBytes(output.resolve("forecast_ledger.jsonl")));
        assertEquals(2, ledger.settle(AS_OF + HORIZON, ignored -> bars()));
        assertEquals(0, ledger.settle(AS_OF + HORIZON, ignored -> fail("Settled twice")));
    }

    @Test
    void preservesFirstIssuedSnapshotAndSettlesExactlyOnceAfterMaturity() throws Exception {
        var tracker = new ForecastAccuracyTracker(output);
        assertTrue(tracker.record(forecast(AS_OF, .7, 1.0), "EU-2026-12-16"));
        var initialBytes = Files.readAllBytes(output.resolve("forecast_ledger.jsonl"));
        var reopened = new ForecastAccuracyTracker(output);
        assertFalse(reopened.record(new Forecast("XAUUSD", AS_OF + 1000, HORIZON - 1000,
                101, 2.0, 1.0, .1, "BULL", .8, .1, .1, 101.0, 98.0,
                "MT5_REAL", "US", "NFP", "AI"), "EU-2026-12-16"));
        assertArrayEquals(initialBytes, Files.readAllBytes(output.resolve("forecast_ledger.jsonl")));

        var calls = new AtomicInteger();
        assertEquals(0, reopened.settle(AS_OF + HORIZON - 1, f -> {
            calls.incrementAndGet();
            return bars();
        }));
        assertEquals(0, calls.get());
        assertEquals(1, reopened.summary().overall().pending());
        assertNull(reopened.summary().overall().brierScore());

        assertEquals(1, reopened.settle(AS_OF + HORIZON, f -> {
            assertEquals(AS_OF, f.createdAtUtcMs());
            return bars();
        }));
        assertEquals(0, tracker.settle(AS_OF + HORIZON + 60_000, f -> fail("No repeat lookup")));
        var summary = tracker.summary();
        assertEquals(1, summary.overall().observed());
        assertEquals(1, summary.overall().costVerified());
        assertEquals(1.0, summary.overall().directionHitRate());
        assertEquals(.14, summary.overall().brierScore(), 1e-12);
        assertEquals(1, summary.bySymbol().get("XAUUSD").forecasts());
        assertEquals(1, summary.bySession().get("EU").forecasts());
        assertEquals(1, summary.byEventType().get("NFP").forecasts());
        assertEquals(1, summary.byModelSource().get("QUANT").forecasts());
        var bin = summary.overall().reliability().get("BULL").getFirst();
        assertEquals(7, bin.bin());
        assertEquals(.7, bin.meanProbability());
        assertEquals(1.0, bin.observedFrequency());
        assertEquals(1, summary.overall().levelBreakouts());
        assertEquals(0, summary.overall().levelReversals());
    }

    @Test
    void rejectsGapsSyntheticAndConflictingBarsButIgnoresOutOfWindow() throws Exception {
        var tracker = new ForecastAccuracyTracker(output);
        assertTrue(tracker.record(forecast(AS_OF, .7, 1.0)));
        var bars = bars();
        assertEquals(0, tracker.settle(AS_OF + HORIZON, f -> List.of(bars.getFirst(), bars.getLast())));
        assertEquals(0, tracker.settle(AS_OF + HORIZON, f -> List.of(bars.getFirst(),
                new ObservedBar(AS_OF + 120_000, 104, 102, 103, false), bars.getLast())));
        assertEquals(0, tracker.settle(AS_OF + HORIZON, f -> List.of(bars.getFirst(),
                new ObservedBar(AS_OF + 60_000, 104, 102, 103, true), bars.get(1), bars.getLast())));
        assertEquals(1, tracker.summary().overall().pending());
        assertEquals(1, tracker.settle(AS_OF + HORIZON + 60_000, f -> List.of(
                new ObservedBar(AS_OF, 1_000, 1, 5, false), bars.getLast(),
                bars.get(1), bars.getFirst(), new ObservedBar(AS_OF + 240_000, 1_000, 1, 5, false))));
        assertEquals(1.0, tracker.summary().overall().directionHitRate());
    }

    @Test
    void leavesMissingCostsUnverifiedAndDoesNotCountFinalBarTouchAsFailure() throws Exception {
        var tracker = new ForecastAccuracyTracker(output);
        assertTrue(tracker.record(forecast(AS_OF + 5000, .7, null)));
        var bars = bars();
        assertEquals(1, tracker.settle(AS_OF + HORIZON + 5000, f -> List.of(bars.getFirst(),
                new ObservedBar(AS_OF + 120_000, 104, 102, 103, true),
                new ObservedBar(AS_OF + 180_000, 104, 100, 103, true))));
        var metrics = tracker.summary().overall();
        assertEquals(1, metrics.observed());
        assertEquals(1, metrics.costUnverified());
        assertNull(metrics.directionHitRate());
        assertNull(metrics.brierScore());
        assertEquals(1, metrics.levelTouched());
        assertEquals(1, metrics.levelInconclusive());
        assertEquals(0, metrics.levelBreakouts());
    }

    @Test
    void spreadAndSlippageTogetherCanMakeGrossMoveChop() throws Exception {
        var tracker = new ForecastAccuracyTracker(output);
        assertTrue(tracker.record(forecast(AS_OF, .7, 100.0)));
        assertEquals(1, tracker.settle(AS_OF + HORIZON, f -> bars()));
        assertEquals(0.0, tracker.summary().overall().directionHitRate());
        assertEquals(1.34, tracker.summary().overall().brierScore(), 1e-12);
    }

    private static Forecast forecast(long at, double bull, Double spread) {
        return new Forecast("XAUUSD", at, HORIZON, 100, spread, 1.0, .1,
                "BULLISH", bull, .2, .8 - bull, 101.0, 98.0, "MT5_REAL", "EU", "NFP", "QUANT");
    }

    private static List<ObservedBar> bars() {
        return List.of(new ObservedBar(AS_OF + 60_000, 102, 100, 101.5, true),
                new ObservedBar(AS_OF + 120_000, 104, 102, 103, true),
                new ObservedBar(AS_OF + 180_000, 106, 103, 105, true));
    }
}
