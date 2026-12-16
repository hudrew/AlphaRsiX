package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.common.enums.*;
import com.quant.alpharsix.common.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class Mt5TickProvenanceTest {
    @Test
    void automaticMicroRequiresRealTickEvidenceWithoutChangingHigherTimeframesOrManual() {
        var strategy = new Mt5StrategyControlService.StrategyConfig();
        strategy.setSymbol("XAUUSD");
        strategy.setAlpharsixTimeframe("MICRO");
        strategy.setDesiredMode("AUTO_ALPHARSIX");
        strategy.setAllowedAlpharsixs(List.of("HIGH_VOL_TREND"));
        var cfg = new Mt5StrategyControlService.Mt5StrategiesConfig();
        cfg.setGlobalMode("ON");
        var unknown = snapshot("XAUUSD", MarketAlpharsix.HIGH_VOL_TREND, MarketAlpharsix.HIGH_VOL_TREND, false);
        var synthetic = unknown.withTickProvenance(TickProvenance.SYNTHETIC_FROM_M1);
        var real = unknown.withTickProvenance(TickProvenance.REAL_MT5_TICKS);
        assertEquals("PAUSE_NEW", Mt5ModeResolver.resolve(strategy, cfg, Map.of(), unknown, false, "", null).effectiveMode());
        var degraded = Mt5ModeResolver.resolve(strategy, cfg, Map.of(), synthetic, false, "", null);
        assertEquals("PAUSE_NEW", degraded.effectiveMode());
        assertTrue(degraded.reason().contains("SYNTHETIC_M1_TICKS"));
        assertEquals("ON", Mt5ModeResolver.resolve(strategy, cfg, Map.of(), real, false, "", null).effectiveMode());
        strategy.setAlpharsixTimeframe("H1");
        assertEquals("ON", Mt5ModeResolver.resolve(strategy, cfg, Map.of(), synthetic, false, "", null).effectiveMode());
        strategy.setAlpharsixTimeframe("MICRO");
        strategy.setDesiredMode("ON");
        assertEquals("ON", Mt5ModeResolver.resolve(strategy, cfg, Map.of(), synthetic, false, "", null).effectiveMode());
    }

    private static MultiTimeframeSnapshot snapshot(String symbol, MarketAlpharsix microAlpharsix,
                                                    MarketAlpharsix h1Alpharsix, boolean haltActive) {
        Map<Timeframe, TimeframeAlpharsixState> map = new EnumMap<>(Timeframe.class);
        long now = System.currentTimeMillis();
        map.put(Timeframe.MICRO, new TimeframeAlpharsixState(
                Timeframe.MICRO, microAlpharsix, MarketDirection.BULLISH, StrategyBias.TREND_FOLLOWING,
                0.85, true, true, now, 1.2, 0.7, 0.6, 0.8, 28.0, 38.0, 0.2, "TEST"));
        map.put(Timeframe.H1, new TimeframeAlpharsixState(
                Timeframe.H1, h1Alpharsix, MarketDirection.BULLISH, StrategyBias.TREND_FOLLOWING,
                0.88, true, true, now, 1.3, 0.75, 0.65, 0.82, 31.0, 35.0, 0.25, "TEST"));
        return new MultiTimeframeSnapshot(
                symbol, now, 2660.0, 1.5, haltActive, haltActive ? "NEWS_HALT" : "",
                map, 60, 70, 65, 66, "TEST"
        );
    }
}
