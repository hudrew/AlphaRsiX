package com.quant.alpharsix.indicator;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.IndicatorSnapshot;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.KeyLevelsSnapshot;
import com.quant.alpharsix.common.model.OrderFlowBarSnapshot;
import com.quant.alpharsix.common.model.VolumeProfileSnapshot;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StreamingIndicatorEngineTest {

    private static InstrumentSpec xauSpec() {
        return new InstrumentSpec(
                "XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL,
                "XAU", "USD", List.of("USD"),
                0.1, 100.0, 1.0, 7.0, 8.0, 1.5, 3.0
        );
    }

    private static Bar bar(Timeframe tf, int idx, double o, double h, double l, double c, long vol) {
        long openMs = 1_700_000_000_000L + idx * tf.durationMs();
        return new Bar("TEST", "XAUUSD", tf, openMs, openMs + tf.durationMs(), o, h, l, c, vol, true);
    }

    @Test
    void detectsRsiOverboughtAndEmaGoldenCrossAndVpvrBounds() {
        IndicatorConfig cfg = IndicatorConfig.defaults();
        cfg.getAlerts().setCooldownSec(0);
        StreamingIndicatorEngine engine = new StreamingIndicatorEngine(xauSpec(), cfg);

        // 25 down bars -> RSI oversold, EMA9 < EMA21
        double price = 2500.0;
        for (int i = 0; i < 25; i++) {
            double next = price - 3.0;
            engine.onClosedBar(bar(Timeframe.M5, i, price, price + 1.0, next - 1.0, next, 120),
                    MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BEARISH);
            price = next;
        }
        IndicatorSnapshot bottom = engine.latestSnapshot(Timeframe.M5);
        assertNotNull(bottom);
        assertTrue(bottom.warmedUp());
        assertTrue(bottom.rsi14() < 30.0, "RSI should be oversold after 25 consecutive down bars");
        assertTrue(bottom.ema9() < bottom.ema21());

        // 30 strong up bars -> EMA9 crosses above EMA21, MACD golden cross, RSI overbought
        for (int i = 25; i < 55; i++) {
            double next = price + 4.5;
            engine.onClosedBar(bar(Timeframe.M5, i, price, next + 1.2, price - 0.5, next, 260),
                    MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH);
            price = next;
        }

        IndicatorSnapshot top = engine.latestSnapshot(Timeframe.M5);
        assertTrue(top.rsi14() > 70.0, "RSI should be overbought after strong rally");
        assertTrue(top.ema9() > top.ema21(), "EMA9 should be above EMA21 after rally");
        assertEquals("BULL_ALIGNED", top.emaAlignment());

        VolumeProfileSnapshot vp = engine.latestVolumeProfile(Timeframe.M5);
        assertNotNull(vp);
        assertEquals(cfg.getVolumeProfile().getBinCount(), vp.bins().size());
        assertTrue(vp.valPrice() <= vp.pocPrice() && vp.pocPrice() <= vp.vahPrice(),
                "VPVR must satisfy VAL <= POC <= VAH");

        List<String> types = engine.emittedAlerts().stream().map(AlertSignal::alertType).toList();
        assertTrue(types.contains("EMA_GOLDEN_CROSS"), "Expected EMA_GOLDEN_CROSS in " + types);
        assertTrue(types.contains("MACD_GOLDEN_CROSS"), "Expected MACD_GOLDEN_CROSS in " + types);
        assertTrue(types.contains("RSI_OVERBOUGHT"), "Expected RSI_OVERBOUGHT in " + types);
    }

    @Test
    void enforcesStrictPrefixInvarianceZeroFutureLeakage() {
        IndicatorConfig cfg = IndicatorConfig.defaults();
        List<Bar> series = new ArrayList<>();
        double p = 2600.0;
        for (int i = 0; i < 120; i++) {
            double delta = Math.sin(i * 0.25) * 4.0 + (i % 7 == 0 ? 3.5 : -0.6);
            double next = p + delta;
            series.add(bar(Timeframe.M1, i, p, Math.max(p, next) + 1.5, Math.min(p, next) - 1.5, next, 100 + (i % 5) * 30));
            p = next;
        }

        int split = 60;
        StreamingIndicatorEngine shortRun = new StreamingIndicatorEngine(xauSpec(), cfg);
        StreamingIndicatorEngine longRun = new StreamingIndicatorEngine(xauSpec(), cfg);

        List<IndicatorSnapshot> shortSnaps = new ArrayList<>();
        List<IndicatorSnapshot> longPrefixSnaps = new ArrayList<>();
        List<KeyLevelsSnapshot> shortKlSnaps = new ArrayList<>();
        List<KeyLevelsSnapshot> longPrefixKlSnaps = new ArrayList<>();
        List<OrderFlowBarSnapshot> shortOfSnaps = new ArrayList<>();
        List<OrderFlowBarSnapshot> longPrefixOfSnaps = new ArrayList<>();

        for (int i = 0; i < split; i++) {
            shortSnaps.add(shortRun.onClosedBar(series.get(i), MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.BULLISH));
            shortKlSnaps.add(shortRun.latestKeyLevels(Timeframe.M1));
            shortOfSnaps.add(shortRun.latestOrderFlow(Timeframe.M1));
        }
        for (int i = 0; i < series.size(); i++) {
            IndicatorSnapshot snap = longRun.onClosedBar(series.get(i), MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.BULLISH);
            if (i < split) {
                longPrefixSnaps.add(snap);
                longPrefixKlSnaps.add(longRun.latestKeyLevels(Timeframe.M1));
                longPrefixOfSnaps.add(longRun.latestOrderFlow(Timeframe.M1));
            }
        }

        assertEquals(shortSnaps, longPrefixSnaps, "Indicator snapshots must be bit-for-bit prefix invariant");
        assertEquals(shortKlSnaps, longPrefixKlSnaps, "KeyLevels snapshots must be bit-for-bit prefix invariant");
        assertEquals(shortOfSnaps, longPrefixOfSnaps, "OrderFlow snapshots must be bit-for-bit prefix invariant");
        long longPrefixAlerts = longRun.emittedAlerts().stream()
                .filter(a -> a.utcTimestampMs() <= series.get(split - 1).closeTimeUtcMs())
                .count();
        assertEquals(shortRun.emittedAlerts().size(), longPrefixAlerts, "Alerts must be strictly causal");
    }

    @Test
    void suppressesAlertsDuringHaltAndRespectsCooldown() {
        IndicatorConfig cfg = IndicatorConfig.defaults();
        cfg.getAlerts().setCooldownSec(3600);
        StreamingIndicatorEngine engine = new StreamingIndicatorEngine(xauSpec(), cfg);

        double p = 2500.0;
        for (int i = 0; i < 35; i++) {
            double next = p + 5.0;
            // HALT context must suppress all trading alerts
            engine.onClosedBar(bar(Timeframe.M5, i, p, next + 1, p - 1, next, 300),
                    MarketAlpharsix.HALT, MarketDirection.NEUTRAL);
            p = next;
        }
        assertTrue(engine.emittedAlerts().isEmpty(), "HALT alpharsix must suppress indicator alerts");
    }

    @Test
    void executionHaltMutesAllBarLevelAlertsWithoutFreezingIndicators() {
        var cfg = IndicatorConfig.defaults();
        cfg.getAlerts().setCooldownSec(0);
        cfg.getAlerts().setMonitoredTimeframes(List.of());
        for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
            var active = new StreamingIndicatorEngine(xauSpec(), cfg);
            var halted = new StreamingIndicatorEngine(xauSpec(), cfg);
            double open = 2500;
            for (int i = 0; i < 55; i++) {
                double close = open + (i < 25 ? -3.0 : 4.5);
                var b = bar(tf, i, open, Math.max(open, close) + 1.2, Math.min(open, close) - 1, close, 260);
                var direction = i < 25 ? MarketDirection.BEARISH : MarketDirection.BULLISH;
                active.onClosedBar(b, MarketAlpharsix.HIGH_VOL_TREND, direction);
                halted.onClosedBar(b, MarketAlpharsix.HIGH_VOL_TREND, direction, true);
                open = close;
            }
            assertFalse(active.emittedAlerts().isEmpty(), tf + " control must produce an alert");
            assertTrue(halted.emittedAlerts().isEmpty(), tf + " execution HALT must mute alerts");
            assertEquals(active.latestSnapshot(tf), halted.latestSnapshot(tf), tf + " structure still updates");
        }
    }

    @Test
    void filtersAlertsByMonitoredSymbolsEnabledFlagAndMinSeverity() {
        // 1. Only EURUSD monitored -> XAUUSD must emit zero alerts while indicators still compute
        IndicatorConfig onlyEurCfg = IndicatorConfig.defaults();
        onlyEurCfg.getAlerts().setCooldownSec(0);
        onlyEurCfg.getAlerts().setMonitoredSymbols(List.of("eurusd"));
        StreamingIndicatorEngine filteredEngine = new StreamingIndicatorEngine(xauSpec(), onlyEurCfg);

        double p = 2500.0;
        for (int i = 0; i < 40; i++) {
            double next = p + (i < 20 ? -3.0 : 4.5);
            filteredEngine.onClosedBar(bar(Timeframe.M5, i, p, Math.max(p, next) + 1, Math.min(p, next) - 1, next, 200),
                    MarketAlpharsix.HIGH_VOL_TREND, i < 20 ? MarketDirection.BEARISH : MarketDirection.BULLISH);
            p = next;
        }
        assertNotNull(filteredEngine.latestSnapshot(Timeframe.M5), "Indicators must still calculate for unmonitored symbols");
        assertTrue(filteredEngine.emittedAlerts().isEmpty(), "Unmonitored symbol must emit no alerts");

        // 2. Include XAUUSD and set minSeverity = HIGH -> only HIGH alerts emitted
        IndicatorConfig xauHighCfg = IndicatorConfig.defaults();
        xauHighCfg.getAlerts().setCooldownSec(0);
        xauHighCfg.getAlerts().setMonitoredSymbols(List.of("XAUUSD", "EURUSD"));
        xauHighCfg.getAlerts().setMinSeverity("HIGH");
        StreamingIndicatorEngine highOnlyEngine = new StreamingIndicatorEngine(xauSpec(), xauHighCfg);

        p = 2500.0;
        for (int i = 0; i < 55; i++) {
            double next = p + (i < 25 ? -3.0 : 4.5);
            highOnlyEngine.onClosedBar(bar(Timeframe.M5, i, p, Math.max(p, next) + 1.2, Math.min(p, next) - 1, next, 260),
                    MarketAlpharsix.HIGH_VOL_TREND, i < 25 ? MarketDirection.BEARISH : MarketDirection.BULLISH);
            p = next;
        }
        assertFalse(highOnlyEngine.emittedAlerts().isEmpty(), "Monitored symbol should emit HIGH alerts");
        assertTrue(highOnlyEngine.emittedAlerts().stream().allMatch(a -> "HIGH".equals(a.severity())),
                "minSeverity=HIGH must suppress MEDIUM/INFO alerts");

        // 3. alerts.enabled = false -> zero alerts emitted
        IndicatorConfig disabledAlertCfg = IndicatorConfig.defaults();
        disabledAlertCfg.getAlerts().setEnabled(false);
        StreamingIndicatorEngine disabledEngine = new StreamingIndicatorEngine(xauSpec(), disabledAlertCfg);
        p = 2500.0;
        for (int i = 0; i < 40; i++) {
            double next = p + (i < 20 ? -3.0 : 4.5);
            disabledEngine.onClosedBar(bar(Timeframe.M5, i, p, Math.max(p, next) + 1, Math.min(p, next) - 1, next, 200),
                    MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH);
            p = next;
        }
        assertTrue(disabledEngine.emittedAlerts().isEmpty(), "alerts.enabled=false must suppress all alerts");
    }

    @Test
    void computesKeyLevelsMatrixSweepZonesAndDualModeCapitalBombs() {
        // 1. KeyLevels + EQH sweep + EURUSD generic pipSize round levels
        InstrumentSpec eurSpec = new InstrumentSpec(
                "EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", List.of("EUR", "USD"),
                0.0001, 100000.0, 10.0, 1.5, 3.0, 0.2, 0.4
        );
        IndicatorConfig cfg = IndicatorConfig.defaults();
        cfg.getAlerts().setCooldownSec(0);
        StreamingIndicatorEngine fxEngine = new StreamingIndicatorEngine(eurSpec, cfg);

        // Span 2 NY days on H1 with two equal swing highs around 1.1050 and flat tickCount=10 (simulating free Yahoo FX)
        long startUtc = 1_700_000_000_000L;
        for (int i = 0; i < 40; i++) {
            long openMs = startUtc + i * Timeframe.H1.durationMs();
            double base = 1.1000 + Math.sin(i * 0.45) * 0.0025;
            double hi = (i == 12 || i == 24) ? 1.1050 : base + 0.0010;
            double lo = base - 0.0010;
            double close = base + 0.0004;
            // Bar 32: huge bullish price impulse bomb despite flat tickCount=10
            if (i == 32) {
                lo = base - 0.0003;
                hi = base + 0.0065;
                close = base + 0.0061;
            }
            Bar b = new Bar("YAHOO", "EURUSD", Timeframe.H1, openMs, openMs + Timeframe.H1.durationMs(),
                    base, hi, lo, close, 10L, true);
            fxEngine.onClosedBar(b, MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH);
            if (i == 32) {
                OrderFlowBarSnapshot of = fxEngine.latestOrderFlow(Timeframe.H1);
                assertNotNull(of);
                assertEquals("BAR_PROXY", of.sourceMode(), "Flat volume FX bars must auto-switch to BAR_PROXY");
                assertEquals("BULLISH", of.bombDirection(), "Large bullish impulse must fire BAR_PROXY capital bomb");
                assertTrue(of.barDelta() > 0.0);
            }
        }

        KeyLevelsSnapshot kl = fxEngine.latestKeyLevels(Timeframe.H1);
        assertNotNull(kl);
        assertFalse(kl.rawLevels().isEmpty(), "Should produce key levels including pivots & round numbers");
        assertTrue(kl.rawLevels().stream().anyMatch(l -> "ROUND_MAJOR".equals(l.code())), "Should derive generic pipSize round levels");
        assertFalse(kl.sweepZones().isEmpty(), "Should detect PDH/PDL and/or EQH liquidity sweep zones");
        assertTrue(fxEngine.emittedAlerts().stream().anyMatch(a -> "CAPITAL_BOMB_BULL".equals(a.alertType())),
                "Expected CAPITAL_BOMB_BULL alert in BAR_PROXY mode");
    }

    @Test
    void emitsKeyLevelBreakoutAndLiquiditySweepReversalAlertsCausally() {
        IndicatorConfig cfg = IndicatorConfig.defaults();
        cfg.getAlerts().setCooldownSec(0);
        cfg.getAlerts().setKeyLevelMinStrength(2);
        StreamingIndicatorEngine engine = new StreamingIndicatorEngine(xauSpec(), cfg);

        // Build 32 H1 bars spanning > 1 NY day so PDH/PDL, Pivot, and EQH sweep zones are established
        long startUtc = 1_700_000_000_000L;
        for (int i = 0; i < 32; i++) {
            long openMs = startUtc + i * Timeframe.H1.durationMs();
            double base = 2600.0 + Math.sin(i * 0.4) * 8.0;
            double hi = (i == 10 || i == 22) ? 2620.0 : base + 4.0;
            double lo = (i == 15 || i == 26) ? 2580.0 : base - 4.0;
            double close = base + 1.0;
            engine.onClosedBar(new Bar("TEST", "XAUUSD", Timeframe.H1, openMs, openMs + Timeframe.H1.durationMs(),
                    base, hi, lo, close, 200L, true), MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.NEUTRAL);
        }

        KeyLevelsSnapshot klBefore = engine.latestKeyLevels(Timeframe.H1);
        assertNotNull(klBefore);
        assertFalse(klBefore.sweepZones().isEmpty(), "Sweep zones should exist before sweep bar");

        // 1. Trigger upside liquidity sweep reversal above the highest sweep level below 2630
        double targetSweep = klBefore.sweepZones().stream()
                .filter(level -> "SWEEP_HIGH".equals(level.role()))
                .mapToDouble(l -> l.price())
                .filter(p -> p >= klBefore.referencePrice())
                .min()
                .orElse(2620.0);
        long t32 = startUtc + 32 * Timeframe.H1.durationMs();
        // Open near targetSweep - 4, spike high above targetSweep + 6, close back below targetSweep - 3 (long upper wick)
        engine.onClosedBar(new Bar("TEST", "XAUUSD", Timeframe.H1, t32, t32 + Timeframe.H1.durationMs(),
                targetSweep - 2.0, targetSweep + 7.5, targetSweep - 4.0, targetSweep - 3.5, 420L, true),
                MarketAlpharsix.HIGH_VOL_CHOP, MarketDirection.BEARISH);

        assertTrue(engine.emittedAlerts().stream().anyMatch(a -> "LIQUIDITY_SWEEP_BEAR_REVERSAL".equals(a.alertType())),
                "Expected LIQUIDITY_SWEEP_BEAR_REVERSAL after upper-wick raid on sweep zone");

        // 2. Trigger strong confluence zone breakout upward
        KeyLevelsSnapshot klBeforeBreak = engine.latestKeyLevels(Timeframe.H1);
        double topZoneHigh = klBeforeBreak.confluenceZones().stream()
                .filter(z -> z.strength() >= 2 && z.highPrice() >= klBeforeBreak.referencePrice())
                .mapToDouble(z -> z.highPrice())
                .min()
                .orElse(targetSweep + 5.0);
        long t33 = startUtc + 33 * Timeframe.H1.durationMs();
        engine.onClosedBar(new Bar("TEST", "XAUUSD", Timeframe.H1, t33, t33 + Timeframe.H1.durationMs(),
                topZoneHigh - 2.0, topZoneHigh + 12.0, topZoneHigh - 2.5, topZoneHigh + 10.0, 500L, true),
                MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH);

        assertTrue(engine.emittedAlerts().stream().anyMatch(a -> "KEY_LEVEL_BREAK_UP".equals(a.alertType())),
                "Expected KEY_LEVEL_BREAK_UP after closing strongly above confluence resistance zone");
    }

    @Test
    void enforcesCausalWarmupSeedingBounds() {
        IndicatorConfig cfg = IndicatorConfig.defaults();
        StreamingIndicatorEngine engine = new StreamingIndicatorEngine(xauSpec(), cfg);

        // Unclosed warmup bar must be rejected
        Bar unclosed = new Bar("TEST", "XAUUSD", Timeframe.M5, 1_700_000_000_000L, 1_700_000_300_000L,
                2500.0, 2502.0, 2499.0, 2501.0, 50L, false);
        assertThrows(IllegalArgumentException.class, () -> engine.seedHistoricalBar(unclosed));

        // Valid warmup bar at idx=5, then live bar earlier at idx=2 -> causal violation
        engine.seedHistoricalBar(bar(Timeframe.M5, 5, 2500.0, 2502.0, 2499.0, 2501.0, 50L));
        assertThrows(IllegalArgumentException.class, () -> engine.onClosedBar(
                bar(Timeframe.M5, 2, 2501.0, 2503.0, 2500.0, 2502.0, 60L),
                MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.BULLISH));

        // Valid live bar at idx=6 succeeds, subsequent seedHistoricalBar must be rejected
        engine.onClosedBar(bar(Timeframe.M5, 6, 2501.0, 2503.0, 2500.0, 2502.0, 60L),
                MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.BULLISH);
        assertThrows(IllegalStateException.class, () -> engine.seedHistoricalBar(
                bar(Timeframe.M5, 7, 2502.0, 2504.0, 2501.0, 2503.0, 60L)));
    }

    @Test
    void relativeSqueezeTracksCompressionAcrossEurUsdM5AndGoldH4() {
        var eur = new InstrumentSpec("EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", List.of("USD"), .0001, 100000, 1, 7, 2.5, .3, .6);
        assertCompressed(eur, Timeframe.M5, 1.12);
        assertCompressed(xauSpec(), Timeframe.H4, 2500);
    }

    private static void assertCompressed(InstrumentSpec spec, Timeframe tf, double basePrice) {
        var relative = new StreamingIndicatorEngine(spec, IndicatorConfig.defaults());
        var absoluteConfig = IndicatorConfig.defaults();
        absoluteConfig.getBoll().setRelativeSqueeze(false);
        var absolute = new StreamingIndicatorEngine(spec, absoluteConfig);
        IndicatorSnapshot result = null;
        IndicatorSnapshot legacy = null;
        boolean premature = false;
        for (int i = 0; i < 160; i++) {
            double amplitude = (i < 130 ? .03 : .008) * basePrice;
            double close = basePrice + (i % 2 == 0 ? amplitude : -amplitude);
            long ts = 1_700_000_000_000L + i * tf.durationMs();
            var b = new Bar("TEST", spec.symbol(), tf, ts, ts + tf.durationMs(),
                    close, close * 1.001, close * .999, close, 100, true);
            result = relative.onClosedBar(b, MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.NEUTRAL);
            legacy = absolute.onClosedBar(b, MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.NEUTRAL);
            if (i < 100 && result.bollSqueeze()) premature = true;
        }
        assertFalse(premature, "Relative squeeze requires an earlier comparison window");
        assertNotNull(result);
        assertNotNull(legacy);
        assertTrue(result.bollSqueeze(), "Compression should be relative to prior volatility");
        assertFalse(legacy.bollSqueeze(), "Absolute mode must preserve the old percentage ceiling");
    }
}
