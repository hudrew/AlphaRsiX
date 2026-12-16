package com.quant.alpharsix.indicator;

import com.quant.alpharsix.common.enums.*;
import com.quant.alpharsix.common.model.*;
import com.quant.alpharsix.indicator.alert.AlertRuleEvaluator;
import com.quant.alpharsix.indicator.calc.KeyLevelCalculator;
import com.quant.alpharsix.indicator.calc.OrderFlowTracker;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AlertAndSessionRegressionTest {
    private static final Timeframe TF = Timeframe.H1;
    private static final long T = Instant.parse("2025-07-06T21:00:00Z").toEpochMilli();

    @Test
    void flatBarHasNeutralFlowAndDoesNotErodeCvd() {
        var tracker = new OrderFlowTracker("XAUUSD", TF, 0.001, true, IndicatorConfig.defaults().getOrderFlow());
        var rising = tracker.onClosedBar(bar(T + 2 * TF.durationMs(), 100, 110, 100, 109));
        assertTrue(rising.cvd() > 0);
        var flat = tracker.onClosedBar(bar(T + 3 * TF.durationMs(), 110, 110, 110, 110));
        assertEquals(0.5, flat.buyRatio());
        assertEquals(0.0, flat.barDelta());
        assertEquals(rising.cvd(), flat.cvd());
    }

    @Test
    void weeklyRangeRollsAfterNySundayOpenAndTracksNyHighAndLow() {
        var spec = new InstrumentSpec("XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL,
                "XAU", "USD", List.of("USD"), 0.1, 100.0, 1.0, 7.0, 8.0, 1.5, 3.0);
        var levels = new KeyLevelCalculator(spec, TF, IndicatorConfig.defaults().getKeyLevels(), TradingSession.NY_17_V2);
        var prior = levels.onClosedBar(bar(T, 100, 104, 98, 101), null);
        assertTrue(prior.rawLevels().stream().noneMatch(l -> l.code().equals("PWH")));
        var monday = levels.onClosedBar(bar(T + TF.durationMs(), 101, 106, 100, 102), null);
        assertTrue(monday.rawLevels().stream().anyMatch(l -> l.code().equals("PWH") && l.price() == 104));
        var ny = levels.onClosedBar(bar(T + 17 * TF.durationMs(), 102, 105, 100, 103), null);
        assertTrue(ny.rawLevels().stream().anyMatch(l -> l.code().equals("NY_H") && l.price() == 105));
        assertTrue(ny.rawLevels().stream().anyMatch(l -> l.code().equals("NY_L") && l.price() == 100));
    }

    @Test
    void thresholdAndAlignmentAreRequiredForHighSeverityAndHaltOverridesTimeframe() {
        var cfg = IndicatorConfig.defaults();
        assertEquals(45, cfg.getAlerts().getKeyLevelMinStrength());
        cfg.getAlerts().setKeyLevelMinStrength(120);
        assertEquals(100, cfg.getAlerts().getKeyLevelMinStrength());
        cfg.getAlerts().setKeyLevelMinStrength(-5);
        assertEquals(0, cfg.getAlerts().getKeyLevelMinStrength());
        cfg.getAlerts().setKeyLevelMinStrength(45);
        assertEquals("MEDIUM", breakout(cfg, 64, MarketDirection.BULLISH, false).getFirst().severity());
        assertEquals("MEDIUM", breakout(cfg, 65, MarketDirection.NEUTRAL, false).getFirst().severity());
        assertEquals("HIGH", breakout(cfg, 65, MarketDirection.BULLISH, false).getFirst().severity());
        assertTrue(breakout(cfg, 44, MarketDirection.BULLISH, false).isEmpty());
        assertTrue(breakout(cfg, 70, MarketDirection.BULLISH, true).isEmpty());
    }

    @Test
    void bearishLiquiditySweepOnlyUsesHighSideLevels() {
        var cfg = IndicatorConfig.defaults();
        assertTrue(sweep(cfg, "SWEEP_LOW").isEmpty());
        assertEquals(1, sweep(cfg, "SWEEP_HIGH").size());
    }

    private static List<AlertSignal> breakout(IndicatorConfig cfg, int strength, MarketDirection dir, boolean halt) {
        var zone = new KeyLevelZone(97, 100, 99, "RESISTANCE", strength, false, "", List.of());
        var levels = new KeyLevelsSnapshot("XAUUSD", TF, T, 99, 100, 3, List.of(), List.of(zone), List.of());
        return new AlertRuleEvaluator(cfg).evaluate(snapshot(99), snapshot(101), null, levels, null,
                MarketAlpharsix.HIGH_VOL_TREND, dir, halt).stream()
                .filter(a -> a.alertType().equals("KEY_LEVEL_BREAK_UP")).toList();
    }

    private static List<AlertSignal> sweep(IndicatorConfig cfg, String role) {
        var item = new KeyLevelItem("S", "S", "LIQUIDITY_SWEEP", 100, role, 30);
        var levels = new KeyLevelsSnapshot("XAUUSD", TF, T, 99, 100, 3, List.of(), List.of(), List.of(item));
        return new AlertRuleEvaluator(cfg).evaluate(snapshot(99), snapshot(99), bar(T, 99, 103, 97, 99), levels, null,
                MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.NEUTRAL).stream()
                .filter(a -> a.alertType().equals("LIQUIDITY_SWEEP_BEAR_REVERSAL")).toList();
    }

    private static IndicatorSnapshot snapshot(double price) {
        return new IndicatorSnapshot("XAUUSD", TF, T, price, 1, 1,
                price, price, price, price, "", 0, 0, 0, 50, 50, 50, 50,
                price, price, price, 0, false, price, price, price, price, true);
    }

    private static Bar bar(long close, double open, double high, double low, double price) {
        return new Bar("TEST", "XAUUSD", TF, close - TF.durationMs(), close, open, high, low, price, 200, true);
    }
}
