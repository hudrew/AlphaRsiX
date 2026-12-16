package com.quant.alpharsix.engine;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.DailyRolloverMode;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.engine.buffer.MultiTimeframeBarAggregator;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MarketGapAndAggregatorTest {

    private static InstrumentSpec xauSpec() {
        return new InstrumentSpec(
                "XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL,
                "XAU", "USD", List.of("USD"),
                0.10, 100.0, 1.0, 7.0, 8.0, 3.0, 6.0
        );
    }

    @Test
    void seedHistoricalBarRejectsFutureCloseTime() {
        InstrumentSpec spec = xauSpec();
        DefaultMultiTimeframeEngine engine = new DefaultMultiTimeframeEngine(spec, AlpharsixEngineConfig.defaults());
        long t0 = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();
        // Close time is strictly AFTER first tick -> must throw!
        Bar futureBar = new Bar("SEED", "XAUUSD", Timeframe.H1, t0 - 1_800_000L, t0 + 1_800_000L,
                2650.0, 2655.0, 2648.0, 2652.0, 100, true);
        engine.seedHistoricalBar(futureBar);

        assertThrows(IllegalStateException.class, () ->
                engine.onTick(NormalizedTick.of("MT5_CSV", spec, t0, 2650.0, 2650.2, 0.01)));
    }

    @Test
    void aggregatorSkipsEmptyClosedHoursAndAlignsNyCloseD1() {
        InstrumentSpec spec = xauSpec();
        MultiTimeframeBarAggregator agg = new MultiTimeframeBarAggregator("XAUUSD", DailyRolloverMode.NY_CLOSE);

        // Winter (EST = UTC-5): NY 17:00 = UTC 22:00
        long tBeforeRoll = Instant.parse("2026-01-05T21:59:30Z").toEpochMilli();
        long tAfterRoll = Instant.parse("2026-01-05T22:00:10Z").toEpochMilli();
        // Big weekend gap -> 48 hours later
        long tAfterWeekend = Instant.parse("2026-01-07T22:05:00Z").toEpochMilli();

        List<Bar> c1 = agg.onTick(NormalizedTick.of("MT5", spec, tBeforeRoll, 2650.0, 2650.2, 0.01));
        assertTrue(c1.isEmpty());

        List<Bar> c2 = agg.onTick(NormalizedTick.of("MT5", spec, tAfterRoll, 2651.0, 2651.2, 0.01));
        assertTrue(c2.stream().anyMatch(b -> b.timeframe() == Timeframe.D1), "D1 must close at UTC 22:00 EST NY close");

        List<Bar> c3 = agg.onTick(NormalizedTick.of("MT5", spec, tAfterWeekend, 2660.0, 2660.2, 0.01));
        long m1Count = c3.stream().filter(b -> b.timeframe() == Timeframe.M1).count();
        assertEquals(1L, m1Count, "Empty market-closed minutes must be skipped (never emit flat TR=0 bars)");
    }

    @Test
    void marketGapOver300sTriggersReopenGuardAndPreservesBarHistory() {
        InstrumentSpec spec = xauSpec();
        DefaultMultiTimeframeEngine engine = new DefaultMultiTimeframeEngine(spec, AlpharsixEngineConfig.defaults());
        List<Bar> closedBars = new ArrayList<>();
        engine.setClosedBarListener(closedBars::add);

        long ts = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();
        // Run 65 minutes of ticks (1 tick/sec) to complete MICRO warmup
        double mid = 2650.0;
        for (int i = 0; i < 65 * 60; i++) {
            mid += ((i % 2 == 0) ? 0.05 : -0.048);
            engine.onTick(NormalizedTick.of("MT5", spec, ts, mid - 0.10, mid + 0.10, 0.01));
            ts += 1000L;
        }
        assertTrue(engine.currentState(Timeframe.MICRO).warmupComplete());
        long m5ClosedBefore = closedBars.stream().filter(b -> b.timeframe() == Timeframe.M5).count();
        assertTrue(m5ClosedBefore >= 12);

        // Simulate 10-minute (>300s) market gap
        ts += 600_000L;
        engine.onTick(NormalizedTick.of("MT5", spec, ts, mid - 0.10, mid + 0.10, 0.01));

        assertEquals(1L, engine.marketGapCount());
        assertEquals(MarketAlpharsix.HALT, engine.currentState(Timeframe.MICRO).alpharsix());
        assertEquals("HALT_REOPEN_GUARD", engine.currentState(Timeframe.MICRO).reasonCode());
        // Preserve the long baseline, but require a new complete short grid before permitting MICRO.
        assertFalse(engine.currentState(Timeframe.MICRO).warmupComplete());
    }

    @Test
    void closedBarListenerReceivesPostCloseUpdatedStateZeroLag() {
        InstrumentSpec spec = xauSpec();
        DefaultMultiTimeframeEngine engine = new DefaultMultiTimeframeEngine(spec, AlpharsixEngineConfig.defaults());
        long baseMs = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();
        // Seed 19 M5 bars so the 20th closed M5 bar flips warmupComplete from false -> true!
        double p = 2650.0;
        for (int i = 19; i >= 1; i--) {
            long closeMs = baseMs - (long) (i - 1) * 300_000L;
            engine.seedHistoricalBar(new Bar("SEED", "XAUUSD", Timeframe.M5, closeMs - 300_000L, closeMs,
                    p, p + 1.0, p - 0.5, p + 0.5, 50, true));
            p += 0.5;
        }
        assertFalse(engine.currentState(Timeframe.M5).warmupComplete(), "Before 20th M5 bar, warmup must be false");

        boolean[] sawWarmedUpInListener = {false};
        engine.setClosedBarListener(bar -> {
            if (bar.timeframe() == Timeframe.M5) {
                sawWarmedUpInListener[0] = engine.currentState(Timeframe.M5).warmupComplete();
            }
        });
        // Tick inside M5 bucket 0, then tick inside M5 bucket 1 to close the 20th M5 bar
        engine.onTick(NormalizedTick.of("MT5", spec, baseMs + 10_000L, p, p + 0.2, 0.01));
        engine.onTick(NormalizedTick.of("MT5", spec, baseMs + 305_000L, p + 0.8, p + 1.0, 0.01));

        assertTrue(sawWarmedUpInListener[0], "closedBarListener MUST see post-close updated warmupComplete=true with zero 1-bar lag");
    }

    @Test
    void m1AndM5CallbacksObserveBlackoutOnTheSameBoundaryTick() {
        var spec = xauSpec();
        var engine = new DefaultMultiTimeframeEngine(spec, AlpharsixEngineConfig.defaults());
        long base = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();
        long boundary = base + 65 * 60_000L;
        for (long now = base; now < boundary; now += 1_000L) {
            double bid = 2650 + ((now - base) / 1_000 % 13) * .02;
            engine.onTick(NormalizedTick.of("FIXTURE", spec, now, bid, bid + .2, .01));
        }
        assertNotEquals(MarketAlpharsix.HALT, engine.currentState(Timeframe.MICRO).alpharsix());
        var callbackTimeframes = new ArrayList<Timeframe>();
        engine.setClosedBarListener(bar -> {
            if (bar.timeframe() == Timeframe.M1 || bar.timeframe() == Timeframe.M5) {
                var micro = engine.currentState(Timeframe.MICRO);
                assertEquals(MarketAlpharsix.HALT, micro.alpharsix());
                assertTrue(micro.reasonCode().startsWith("HALT_NEWS"), micro.reasonCode());
                callbackTimeframes.add(bar.timeframe());
            }
        });
        engine.updateNewsBlackout(boundary, true, "fixture release");
        engine.onTick(NormalizedTick.of("FIXTURE", spec, boundary, 2650.1, 2650.3, .01));
        assertEquals(List.of(Timeframe.M1, Timeframe.M5), callbackTimeframes);
    }
}
