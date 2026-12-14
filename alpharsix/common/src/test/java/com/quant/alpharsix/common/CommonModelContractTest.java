package com.quant.alpharsix.common;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.NormalizedTick;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CommonModelContractTest {

    private static InstrumentSpec xauSpec(List<String> newsCurrencies) {
        return new InstrumentSpec(
                "XAUUSD",
                AssetClass.METAL,
                InstrumentProfile.HIGH_BETA_METAL,
                "XAU",
                "USD",
                newsCurrencies,
                0.10,
                100.0,
                1.0,
                7.0,
                15.0,
                1.0,
                3.0
        );
    }

    @Test
    void instrumentSpecValidatesInvariantsAndDefensiveCopies() {
        List<String> mutableCurrencies = new ArrayList<>(List.of("USD", "CNY"));
        InstrumentSpec spec = xauSpec(mutableCurrencies);
        mutableCurrencies.add("EUR");

        assertEquals(List.of("USD", "CNY"), spec.affectedNewsCurrencies());
        assertThrows(UnsupportedOperationException.class, () -> spec.affectedNewsCurrencies().add("JPY"));
        assertEquals(0.01, spec.priceEpsilon(), 1e-12);

        InstrumentSpec nullCurrenciesSpec = xauSpec(null);
        assertTrue(nullCurrenciesSpec.affectedNewsCurrencies().isEmpty());

        assertThrows(NullPointerException.class, () -> new InstrumentSpec(
                null, AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", List.of("EUR", "USD"), 0.0001, 100000, 1.0, 5.0, 4.0, 0.2, 0.8
        ));
        assertThrows(IllegalArgumentException.class, () -> new InstrumentSpec(
                "EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", List.of("EUR", "USD"), 0.0, 100000, 1.0, 5.0, 4.0, 0.2, 0.8
        ));
        assertThrows(IllegalArgumentException.class, () -> new InstrumentSpec(
                "EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", List.of("EUR", "USD"), -0.0001, 100000, 1.0, 5.0, 4.0, 0.2, 0.8
        ));
    }

    @Test
    void normalizedTickComputesSpreadInPipsIndependentOfRawTickSize() {
        InstrumentSpec spec = xauSpec(List.of("USD"));
        NormalizedTick tick = NormalizedTick.of("MT5_CSV", spec, 1_700_000_000_000L, 2650.10, 2650.35, 0.01);

        assertEquals("XAUUSD", tick.symbol());
        assertEquals(2650.225, tick.mid(), 1e-9);
        assertEquals(0.25, tick.spreadPrice(), 1e-9);
        assertEquals(2.5, tick.spreadPips(), 1e-9);
        assertEquals(0.01, tick.rawTickSize(), 1e-12);
    }

    @Test
    void barComputesRangeBodyAndTrueRangeAcrossGapScenarios() {
        Bar bar = new Bar("SRC", "XAUUSD", Timeframe.M5, 1_000L, 301_000L, 100.0, 106.0, 98.0, 103.5, 42L, true);

        assertEquals(8.0, bar.range(), 1e-9);
        assertEquals(3.5, bar.body(), 1e-9);
        assertEquals(8.0, bar.trueRange(Double.NaN), 1e-9);
        assertEquals(8.0, bar.trueRange(0.0), 1e-9);
        assertEquals(8.0, bar.trueRange(101.0), 1e-9);
        assertEquals(12.0, bar.trueRange(94.0), 1e-9);   // gap up: |high - prevClose| = 12
        assertEquals(14.0, bar.trueRange(112.0), 1e-9);  // gap down: |low - prevClose| = 14
    }

    @Test
    void calendarEventEvaluatesBlackoutBoundariesAndImportance() {
        CalendarEvent nfp = new CalendarEvent(
                "evt-1", "USD", "US", "high", "Non-Farm Payrolls",
                1_000_000L, 900_000L, 1_100_000L, "200K", "180K", "175K"
        );
        assertFalse(nfp.isInBlackout(899_999L));
        assertTrue(nfp.isInBlackout(900_000L));
        assertTrue(nfp.isInBlackout(1_000_000L));
        assertTrue(nfp.isInBlackout(1_100_000L));
        assertFalse(nfp.isInBlackout(1_100_001L));
        assertTrue(nfp.isHighImportance());

        CalendarEvent numericHigh = new CalendarEvent(
                "evt-2", "USD", "US", "3", "FOMC", 1_000L, 900L, 1_100L, "", "", ""
        );
        CalendarEvent medium = new CalendarEvent(
                "evt-3", "EUR", "EU", "MEDIUM", "PMI", 1_000L, 900L, 1_100L, "", "", ""
        );
        assertTrue(numericHigh.isHighImportance());
        assertFalse(medium.isHighImportance());
    }

    @Test
    void timeframeCatalogPreservesEightPublicTimeframesAndLayers() {
        assertEquals(8, Timeframe.PUBLIC_TIMEFRAMES.size());
        assertEquals(7, Timeframe.BAR_DETECTOR_TIMEFRAMES.size());
        assertEquals(8, Timeframe.AGGREGATED_BAR_TIMEFRAMES.size());
        assertFalse(Timeframe.M1.isPublicAlpharsix());
        assertTrue(Timeframe.MICRO.isPublicAlpharsix());
        assertFalse(Timeframe.MICRO.isBarLevel());
        assertEquals(300_000L, Timeframe.M5.durationMs());
        assertTrue(Timeframe.H4.isMacro());
        assertTrue(Timeframe.D1.isMacro());
        assertFalse(Timeframe.H1.isMacro());
        assertTrue(Timeframe.M15.isIntraday());
        assertTrue(Timeframe.H1.isIntraday());
        assertFalse(Timeframe.MICRO.isIntraday());
    }
}
