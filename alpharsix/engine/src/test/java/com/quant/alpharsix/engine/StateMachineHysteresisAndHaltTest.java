package com.quant.alpharsix.engine;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.engine.config.BarAlpharsixConfig;
import com.quant.alpharsix.engine.config.MicroAlpharsixConfig;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.engine.detector.MicroAlpharsixDetector;
import com.quant.alpharsix.engine.feature.BocpdDetector;
import com.quant.alpharsix.engine.feature.BarFeatureSnapshot;
import com.quant.alpharsix.engine.feature.MicroFeatureSnapshot;
import com.quant.alpharsix.engine.fsm.BarAlpharsixStateMachine;
import com.quant.alpharsix.engine.fsm.MicroAlpharsixStateMachine;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StateMachineHysteresisAndHaltTest {

    @Test
    void microFsmHaltPreemptionDebounceMinDwellAndChopReversionDirection() {
        MicroAlpharsixConfig cfg = new MicroAlpharsixConfig();
        MicroAlpharsixStateMachine fsm = new MicroAlpharsixStateMachine(cfg);

        long t0 = 1_767_571_200_000L;
        // 1. Warmup -> HALT
        TimeframeAlpharsixState s = fsm.classify(microSnap(t0, false, false, false, 2.0, 1.0, 1.0, 0.5, 0.3, 0.2, 0.1, 0.1, 0.5, 0.5, 0.2, 0.5, 0.1), null);
        assertEquals(MarketAlpharsix.HALT, s.alpharsix());

        // 2. Warmup completes, spread clean -> stays HALT for 15s exit debounce
        s = fsm.classify(microSnap(t0 + 1_000L, true, false, false, 2.0, 1.1, 1.0, 0.5, 0.3, 0.2, 0.1, 0.1, 0.5, 0.5, 0.2, 0.5, 0.1), s);
        assertEquals(MarketAlpharsix.HALT, s.alpharsix());
        assertEquals("HALT_EXIT_DEBOUNCE", s.reasonCode());

        // 3. After 15s clean -> enters HIGH_VOL_TREND when all trend guards pass (PB_30s < 0.25, Pos_15m > 0.80)
        s = fsm.classify(microSnap(t0 + 16_000L, true, false, false, 2.0, 1.1, 1.8, 0.9, 0.65, 0.45, 0.5, 0.10, 0.92, 0.88, 0.2, 1.5, 0.3), s);
        assertEquals(MarketAlpharsix.HIGH_VOL_TREND, s.alpharsix());
        assertEquals(MarketDirection.BULLISH, s.direction());

        // 4. Within 60s min dwell -> stays HIGH_VOL_TREND even if features cool down
        s = fsm.classify(microSnap(t0 + 40_000L, true, false, false, 2.0, 1.0, 0.6, 0.15, 0.15, 0.15, 0.1, 0.3, 0.5, 0.5, 0.2, 0.0, 0.05), s);
        assertEquals(MarketAlpharsix.HIGH_VOL_TREND, s.alpharsix());
        assertEquals("MIN_DWELL_HOLD", s.reasonCode());

        // 5. After 60s dwell -> hysteresis hold keeps trend at R_ATR=1.30, ER_30s=0.40, PB_30s=0.35
        s = fsm.classify(microSnap(t0 + 80_000L, true, false, false, 2.0, 1.0, 1.30, 0.78, 0.40, 0.30, 0.2, 0.35, 0.70, 0.65, 0.2, 0.2, 0.1), s);
        assertEquals(MarketAlpharsix.HIGH_VOL_TREND, s.alpharsix());
        assertEquals("HYSTERESIS_HOLD_TREND", s.reasonCode());

        // 6. Drop out of trend into HIGH_VOL_CHOP -> direction strictly from Pos_3m (> 0.75 => BEARISH reversion)
        s = fsm.classify(microSnap(t0 + 90_000L, true, false, false, 2.0, 1.0, 1.60, 0.85, 0.18, 0.20, 0.01, 0.5, 0.5, 0.85, 0.65, 1.2, 0.2), s);
        assertEquals(MarketAlpharsix.HIGH_VOL_CHOP, s.alpharsix());
        assertEquals(MarketDirection.BEARISH, s.direction());

        // 7. Spread spike immediately preempts even during min dwell!
        s = fsm.classify(microSnap(t0 + 92_000L, true, false, false, 9.5, 3.2, 1.60, 0.85, 0.18, 0.20, 0.01, 0.5, 0.5, 0.85, 0.65, 1.2, 0.2), s);
        assertEquals(MarketAlpharsix.HALT, s.alpharsix());
        assertEquals("HALT_SPREAD_ABS", s.reasonCode());
    }

    @Test
    void pullbackGuardRejectsOverextendedTopTrendEntry() {
        MicroAlpharsixConfig cfg = new MicroAlpharsixConfig();
        MicroAlpharsixStateMachine fsm = new MicroAlpharsixStateMachine(cfg);
        long t0 = 1_767_571_200_000L;

        TimeframeAlpharsixState prev = new TimeframeAlpharsixState(
                Timeframe.MICRO, MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.NEUTRAL,
                MarketAlpharsix.NORMAL_MOMENTUM.defaultBias(), 0.6, true, true, t0 - 120_000L,
                1.0, 0.5, 0.3, 0.5, Double.NaN, Double.NaN, 0.1, "NORMAL"
        );
        // PB_30s = 0.40 >= 0.25 -> must NOT enter HIGH_VOL_TREND
        TimeframeAlpharsixState next = fsm.classify(
                microSnap(t0, true, false, false, 2.0, 1.0, 1.9, 0.92, 0.60, 0.45, 0.8, 0.40, 0.90, 0.80, 0.1, 1.8, 0.4),
                prev
        );
        assertNotEquals(MarketAlpharsix.HIGH_VOL_TREND, next.alpharsix());
    }

    @Test
    void barFsmLowLagBulldozerTrendAndLayeredHaltIsolation() {
        BarAlpharsixConfig barCfg = new BarAlpharsixConfig();
        BarAlpharsixStateMachine barFsm = new BarAlpharsixStateMachine(barCfg);

        // Low-lag ADX=22 with deltaAdx=+1.5, smooth bulldozer ER=0.65, CHOP=30, Pos10=0.92 -> HIGH_VOL_TREND BULLISH
        BarFeatureSnapshot snap = new BarFeatureSnapshot(
                Timeframe.M15, 1_767_571_200_000L, 25L, true, true,
                1.1050, 0.0012, 0.0011, 0.0011, 1.09, 0.72, 0.65,
                22.0, 1.5, 28.0, 12.0, 30.0, 0.20, 0.92
        );
        TimeframeAlpharsixState st = barFsm.classify(snap, null);
        assertEquals(MarketAlpharsix.HIGH_VOL_TREND, st.alpharsix());
        assertEquals(MarketDirection.BULLISH, st.direction());
        assertEquals("BAR_ENTER_TREND_BULLDOZER", st.reasonCode());

        // Layered HALT isolation test in full DefaultMultiTimeframeEngine
        InstrumentSpec eurSpec = new InstrumentSpec(
                "EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", List.of("EUR", "USD"),
                0.0001, 100_000.0, 1.0, 7.0, 2.5, 0.3, 0.6
        );
        DefaultMultiTimeframeEngine engine = new DefaultMultiTimeframeEngine(eurSpec, AlpharsixEngineConfig.defaults());
        long startMs = 1_767_571_200_000L;
        // Seed 25 strong bullish H1 bars so H1 enters a warmed-up structural state
        double p = 1.0800;
        for (int i = 25; i >= 1; i--) {
            long closeMs = startMs - (i - 1) * 3_600_000L;
            double open = p;
            double close = open + 0.0015;
            engine.seedHistoricalBar(new Bar("SEED", "EURUSD", Timeframe.H1, closeMs - 3_600_000L, closeMs,
                    open, close + 0.0002, open - 0.0001, close, 500, true));
            p = close;
        }
        MarketAlpharsix h1BeforeNews = engine.currentState(Timeframe.H1).alpharsix();
        assertNotEquals(MarketAlpharsix.HALT, h1BeforeNews);

        // Trigger news blackout -> MICRO enters HALT, snapshot.executionHaltActive=true, but H1 structure is preserved!
        engine.updateNewsBlackout(startMs, true, "US_CPI");
        engine.onTick(NormalizedTick.of("MT5_CSV", eurSpec, startMs, p - 0.00005, p + 0.00005, 0.00001));
        MultiTimeframeSnapshot snapshot = engine.currentSnapshot();
        assertTrue(snapshot.executionHaltActive());
        assertEquals(MarketAlpharsix.HALT, snapshot.states().get(Timeframe.MICRO).alpharsix());
        assertEquals(h1BeforeNews, snapshot.states().get(Timeframe.H1).alpharsix(), "HALT must NOT erase H1 structure");
    }

    @Test
    void confirmedBarDwellCoversTheNextCompleteBar() {
        var cfg = new BarAlpharsixConfig();
        var fsm = new BarAlpharsixStateMachine(cfg);
        long t = 1_767_571_200_000L;
        var trend = new BarFeatureSnapshot(Timeframe.M15, t, 25, true, true,
                1.105, .0012, .0011, .0011, 1.09, .72, .65, 22, 1.5, 28, 12, 30, .20, .92);
        var state = fsm.classify(trend, null);
        var cool = new BarFeatureSnapshot(Timeframe.M15, t + 900_000, 26, true, true,
                1.105, .001, .001, .0011, .81, .15, .15, 16, 0, 15, 15, 50, .20, .50);
        assertEquals("BAR_MIN_DWELL_HOLD", fsm.classify(cool, state).reasonCode());
        cfg.setMinDwellBars(0);
        assertNotEquals("BAR_MIN_DWELL_HOLD", fsm.classify(cool, state).reasonCode());
    }

    @Test
    void rangeHysteresisDoesNotMaskEfficientBarsOrMicroVolatilityBursts() {
        long t = 1_767_571_200_000L;
        var barFsm = new BarAlpharsixStateMachine(new BarAlpharsixConfig());
        var quiet = new BarFeatureSnapshot(Timeframe.M15, t, 25, true, true,
                1.105, .001, .001, .0011, .81, .15, .15, 16, 0, 15, 15, 50, .20, .50);
        var range = barFsm.classify(quiet, null);
        assertEquals(MarketAlpharsix.LOW_VOL_RANGE, range.alpharsix());
        var efficient = new BarFeatureSnapshot(Timeframe.M15, t + 1_800_000, 27, true, true,
                1.105, .001, .001, .0011, .81, .15, .8, 16, 0, 15, 15, 50, .20, .50);
        assertNotEquals("BAR_HOLD_RANGE", barFsm.classify(efficient, range).reasonCode());

        var microFsm = new MicroAlpharsixStateMachine(new MicroAlpharsixConfig());
        var microRange = new TimeframeAlpharsixState(Timeframe.MICRO, MarketAlpharsix.LOW_VOL_RANGE,
                MarketDirection.NEUTRAL, MarketAlpharsix.LOW_VOL_RANGE.defaultBias(), .5, true, true,
                t - 120_000, .8, .10, .2, .5, Double.NaN, Double.NaN, 0, "TEST_RANGE");
        var burst = new MicroFeatureSnapshot(t, true, false, false, null, 2650, 2, 1, 8,
                1.0, .8, 1.4, .10, .5, .2, .1, .1, .8, .9, .4, 1, .1);
        assertNotEquals("HYSTERESIS_HOLD_RANGE", microFsm.classify(burst, microRange).reasonCode());
    }

    @Test
    void bocpdSuppressesInitializationAndResetPulsesAndRemainsFinitePastCap() {
        var detector = new BocpdDetector(0, 1, 2, 1, 120, 10);
        assertEquals(0.0, detector.update(0.01));
        assertEquals(0.0, detector.update(Double.NaN));
        assertEquals(0.0, detector.update(0.02));
        assertTrue(detector.update(0.03) > 0.0);
        for (int i = 0; i < 80; i++) {
            double p = detector.update(i % 11 == 0 ? 3 : .01);
            assertTrue(Double.isFinite(p) && p >= 0.0 && p <= 1.0);
        }
        detector.reset();
        assertEquals(0.0, detector.update(1.0));
        assertEquals(0.0, detector.update(1.0));
    }

    @Test
    void microRemainsInWarmupUntilGridIsFullAndAgainAfterReset() {
        var cfg = new MicroAlpharsixConfig();
        cfg.setWarmupMinutes(1);
        cfg.setWarmupM1Bars(0);
        var spec = new InstrumentSpec("EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", List.of("EUR", "USD"), 0.0001, 100_000, 1, 7, 2.5, .3, .6);
        var detector = new MicroAlpharsixDetector(spec, cfg);
        long t = 1_767_571_200_000L;
        for (int i = 0; i < 299; i++) {
            detector.onTick(NormalizedTick.of("TEST", spec, t + i * 1000L, 1.1, 1.1001, .00001), 0, 0, false);
        }
        assertFalse(detector.currentState().warmupComplete());
        detector.onTick(NormalizedTick.of("TEST", spec, t + 299_000L, 1.1, 1.1001, .00001), 0, 0, false);
        assertTrue(detector.currentState().warmupComplete());
        detector.resetShortWindows(t + 800_000L, 0);
        detector.onTick(NormalizedTick.of("TEST", spec, t + 800_000L, 1.1, 1.1001, .00001), 0, 0, false);
        assertFalse(detector.currentState().warmupComplete());
    }

    private static MicroFeatureSnapshot microSnap(
            long ts, boolean warmup, boolean reopen, boolean news,
            double spreadPips, double spreadRatio, double atrRatio, double volPct,
            double er30s, double er5m, double delta30s, double pb30s,
            double pos15m, double pos3m, double flip120s, double tickZ, double bocpd
    ) {
        return new MicroFeatureSnapshot(
                ts, warmup, reopen, news, news ? "NFP" : null,
                2650.0, spreadPips, spreadRatio, 8.0,
                0.5, atrRatio, atrRatio, volPct,
                er30s, er5m, delta30s, pb30s, pos15m, pos3m, flip120s, tickZ, bocpd
        );
    }

    @Test
    void provisionalAtrAtMinuteRolloverPreservesClosedBaseline() {
        var calc = new com.quant.alpharsix.engine.feature.VolatilityRatioCalc(.01, .5);
        for (int i = 0; i < 5; i++) calc.onClosedM1Bar(101, 99, 100);
        assertEquals(2, calc.computeLiveAtrM1_5(0, 60_000), 1e-9);
        assertEquals(1.8, calc.computeLiveAtrM1_5(0, 90_000), 1e-9);
        assertEquals(2, calc.computeLiveAtrM1_5(0, 120_000), 1e-9);
    }

    @Test
    void quietSecondsDoNotDuplicateTheLastSpreadObservation() {
        var sampler = new com.quant.alpharsix.engine.buffer.SecondGridSampler();
        sampler.onTick(0, 100, 1, null);
        sampler.onTick(1_000, 101, 4, null);
        sampler.onTick(120_000, 101, 1, null);
        sampler.onTick(121_000, 101, 1, null);
        assertEquals(1, sampler.medianSpread60m(), 1e-9);
    }
}
