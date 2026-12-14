package com.quant.alpharsix.engine;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mandatory CI Hard Guardrail (AGENTS.md 2.1 & Doc Section 9.2):
 * 8-Timeframe Prefix Invariance Test (Zero Future Leakage).
 * Running [0..T] vs [0..T+N] (N >= 5000) must produce bit-for-bit identical
 * MultiTimeframeSnapshots (all 8 timeframes) and AlpharsixEvents on [0..T].
 */
class PrefixInvarianceTest {

    private static InstrumentSpec xauSpec() {
        return new InstrumentSpec(
                "XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL,
                "XAU", "USD", List.of("USD"),
                0.10, 100.0, 1.0, 7.0, 8.0, 3.0, 6.0
        );
    }

    @Test
    void allEightTimeframesMustBeBitForBitPrefixInvariant() {
        InstrumentSpec spec = xauSpec();
        AlpharsixEngineConfig cfg = AlpharsixEngineConfig.defaults();

        long baseUtcMs = 1_767_571_200_000L; // 2026-01-05T00:00:00Z
        List<Bar> seedBars = buildHistoricalSeedBars(spec.symbol(), baseUtcMs);

        int prefixLen = 12_000;
        int suffixLen = 6_000; // N >= 5000 strictly required
        List<NormalizedTick> allTicks = generateSyntheticTicks(spec, baseUtcMs, prefixLen + suffixLen);

        // Run A: strictly [0..T)
        DefaultMultiTimeframeEngine engineA = new DefaultMultiTimeframeEngine(spec, cfg);
        seedBars.forEach(engineA::seedHistoricalBar);
        List<MultiTimeframeSnapshot> snapsA = new ArrayList<>();
        List<AlpharsixEvent> eventsA = new ArrayList<>();
        for (int i = 0; i < prefixLen; i++) {
            List<AlpharsixEvent> evs = engineA.onTick(allTicks.get(i));
            eventsA.addAll(evs);
            if (i % 50 == 0 || i == prefixLen - 1) {
                snapsA.add(engineA.currentSnapshot());
            }
        }

        // Run B: [0..T+N)
        DefaultMultiTimeframeEngine engineB = new DefaultMultiTimeframeEngine(spec, cfg);
        seedBars.forEach(engineB::seedHistoricalBar);
        List<MultiTimeframeSnapshot> snapsB = new ArrayList<>();
        List<AlpharsixEvent> eventsB = new ArrayList<>();
        for (int i = 0; i < prefixLen + suffixLen; i++) {
            List<AlpharsixEvent> evs = engineB.onTick(allTicks.get(i));
            if (i < prefixLen) {
                eventsB.addAll(evs);
                if (i % 50 == 0 || i == prefixLen - 1) {
                    snapsB.add(engineB.currentSnapshot());
                }
            }
        }

        assertEquals(eventsA.size(), eventsB.size(), "Event count on [0..T) must match exactly");
        for (int i = 0; i < eventsA.size(); i++) {
            assertEventsBitEqual(eventsA.get(i), eventsB.get(i), i);
        }

        assertEquals(snapsA.size(), snapsB.size(), "Snapshot count on [0..T) must match exactly");
        for (int i = 0; i < snapsA.size(); i++) {
            assertSnapshotsBitEqual(snapsA.get(i), snapsB.get(i), i);
        }

        // Sanity check that warmup completed and all 8 public timeframes are present
        MultiTimeframeSnapshot last = snapsA.get(snapsA.size() - 1);
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            assertNotNull(last.states().get(tf), "Missing timeframe " + tf);
        }
        assertTrue(last.states().get(Timeframe.MICRO).warmupComplete(), "MICRO should complete warmup");
        assertTrue(last.states().get(Timeframe.M5).warmupComplete(), "M5 should complete warmup");
        assertTrue(last.states().get(Timeframe.H4).warmupComplete(), "H4 seeded warmup should be complete");
        assertTrue(last.states().get(Timeframe.D1).warmupComplete(), "D1 seeded warmup should be complete");
    }

    private static List<Bar> buildHistoricalSeedBars(String symbol, long firstTickUtcMs) {
        List<Bar> bars = new ArrayList<>();
        Random rnd = new Random(101L);
        for (Timeframe tf : List.of(Timeframe.M15, Timeframe.M30, Timeframe.H1, Timeframe.H4, Timeframe.D1)) {
            long dur = tf.durationMs();
            double price = 2620.0;
            for (int i = 25; i >= 1; i--) {
                long closeMs = firstTickUtcMs - (i - 1) * dur;
                long openMs = closeMs - dur;
                double delta = (rnd.nextDouble() - 0.48) * 4.0;
                double open = price;
                double close = open + delta;
                double hi = Math.max(open, close) + rnd.nextDouble() * 2.0;
                double lo = Math.min(open, close) - rnd.nextDouble() * 2.0;
                bars.add(new Bar("SEED", symbol, tf, openMs, closeMs, open, hi, lo, close, 100L, true));
                price = close;
            }
        }
        return bars;
    }

    private static List<NormalizedTick> generateSyntheticTicks(InstrumentSpec spec, long startMs, int count) {
        List<NormalizedTick> ticks = new ArrayList<>(count);
        Random rnd = new Random(2026L);
        double mid = 2650.0;
        long ts = startMs;
        for (int i = 0; i < count; i++) {
            // Mix quiet, trend, chop, and occasional spread spike
            int phase = (i / 1500) % 4;
            double drift = switch (phase) {
                case 0 -> 0.0;
                case 1 -> 0.04; // bullish breakout
                case 2 -> (i % 6 < 3 ? 0.12 : -0.12); // chop
                default -> -0.035; // bearish trend
            };
            double noise = (rnd.nextDouble() - 0.5) * (phase == 0 ? 0.06 : 0.28);
            mid = Math.max(100.0, mid + drift + noise);
            double spread = (i % 2500 >= 2480 && i % 2500 < 2495) ? 1.10 : 0.20;
            ticks.add(NormalizedTick.of("MT5_CSV", spec, ts, mid - spread * 0.5, mid + spread * 0.5, 0.01));
            ts += 1000L; // 1 tick/sec -> 12,000s = 200 minutes (covers M1..M30 natural warmup + H1..D1 seeded)
        }
        return ticks;
    }

    private static void assertSnapshotsBitEqual(MultiTimeframeSnapshot a, MultiTimeframeSnapshot b, int idx) {
        assertEquals(a.symbol(), b.symbol(), "symbol mismatch @" + idx);
        assertEquals(a.utcTimestampMs(), b.utcTimestampMs(), "ts mismatch @" + idx);
        assertDoubleBits(a.latestMid(), b.latestMid(), "mid @" + idx);
        assertDoubleBits(a.spreadPips(), b.spreadPips(), "spreadPips @" + idx);
        assertEquals(a.executionHaltActive(), b.executionHaltActive(), "halt @" + idx);
        assertEquals(a.haltReason(), b.haltReason(), "haltReason @" + idx);
        assertEquals(a.microAlignmentScore(), b.microAlignmentScore(), "microAlign @" + idx);
        assertEquals(a.intradayAlignmentScore(), b.intradayAlignmentScore(), "intradayAlign @" + idx);
        assertEquals(a.macroAlignmentScore(), b.macroAlignmentScore(), "macroAlign @" + idx);
        assertEquals(a.overallAlignmentScore(), b.overallAlignmentScore(), "overallAlign @" + idx);
        assertEquals(a.summaryBadge(), b.summaryBadge(), "badge @" + idx);

        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            TimeframeAlpharsixState sa = a.states().get(tf);
            TimeframeAlpharsixState sb = b.states().get(tf);
            assertNotNull(sa);
            assertNotNull(sb);
            assertEquals(sa.alpharsix(), sb.alpharsix(), tf + " alpharsix @" + idx);
            assertEquals(sa.direction(), sb.direction(), tf + " direction @" + idx);
            assertEquals(sa.recommendedBias(), sb.recommendedBias(), tf + " bias @" + idx);
            assertEquals(sa.warmupComplete(), sb.warmupComplete(), tf + " warmup @" + idx);
            assertEquals(sa.barConfirmed(), sb.barConfirmed(), tf + " confirmed @" + idx);
            assertEquals(sa.alpharsixSinceUtcMs(), sb.alpharsixSinceUtcMs(), tf + " since @" + idx);
            assertEquals(sa.reasonCode(), sb.reasonCode(), tf + " reason @" + idx);
            assertDoubleBits(sa.confidence(), sb.confidence(), tf + " conf @" + idx);
            assertDoubleBits(sa.atrRatio(), sb.atrRatio(), tf + " atrRatio @" + idx);
            assertDoubleBits(sa.volPercentile(), sb.volPercentile(), tf + " volPct @" + idx);
            assertDoubleBits(sa.efficiencyRatio(), sb.efficiencyRatio(), tf + " er @" + idx);
            assertDoubleBits(sa.rangePosition(), sb.rangePosition(), tf + " pos @" + idx);
            assertDoubleBits(sa.adx(), sb.adx(), tf + " adx @" + idx);
            assertDoubleBits(sa.choppinessIndex(), sb.choppinessIndex(), tf + " chop @" + idx);
            assertDoubleBits(sa.extraScore(), sb.extraScore(), tf + " extra @" + idx);
        }
    }

    private static void assertEventsBitEqual(AlpharsixEvent a, AlpharsixEvent b, int idx) {
        assertEquals(a.timeframe(), b.timeframe(), "ev tf @" + idx);
        assertEquals(a.utcTimestampMs(), b.utcTimestampMs(), "ev ts @" + idx);
        assertEquals(a.previousAlpharsix(), b.previousAlpharsix(), "ev prev @" + idx);
        assertEquals(a.newAlpharsix(), b.newAlpharsix(), "ev new @" + idx);
        assertEquals(a.direction(), b.direction(), "ev dir @" + idx);
        assertEquals(a.reasonCode(), b.reasonCode(), "ev reason @" + idx);
        assertDoubleBits(a.confidence(), b.confidence(), "ev conf @" + idx);
        assertDoubleBits(a.atrRatio(), b.atrRatio(), "ev atr @" + idx);
    }

    private static void assertDoubleBits(double a, double b, String msg) {
        if (Double.isNaN(a) && Double.isNaN(b)) {
            return;
        }
        assertEquals(Double.doubleToRawLongBits(a), Double.doubleToRawLongBits(b), msg + ": " + a + " vs " + b);
    }
}
