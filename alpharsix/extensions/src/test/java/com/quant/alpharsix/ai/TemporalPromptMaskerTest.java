package com.quant.alpharsix.ai;

import com.quant.alpharsix.ai.mask.TemporalPromptMasker;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TemporalPromptMaskerTest {

    @Test
    void maskedPromptContainsZeroCalendarDatesAndZeroRawPrices() {
        long ts = Instant.parse("2026-01-15T13:30:00Z").toEpochMilli();
        Map<Timeframe, TimeframeAlpharsixState> map = new EnumMap<>(Timeframe.class);
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            map.put(tf, new TimeframeAlpharsixState(
                    tf, MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH,
                    MarketAlpharsix.HIGH_VOL_TREND.defaultBias(), 0.65, true, true, ts - 60_000L,
                    1.65, 0.88, 0.62, 0.91, 31.2, 34.5, 0.22, "ENTER_TREND"
            ));
        }
        MultiTimeframeSnapshot snap = new MultiTimeframeSnapshot(
                "XAUUSD", ts, 2654.75, 2.1, false, null, map, 80, 65, 50, 66, "宏观偏多"
        );
        List<Bar> bars = List.of(
                new Bar("MT5", "XAUUSD", Timeframe.M15, ts - 1800_000L, ts - 900_000L, 2648.10, 2652.30, 2647.50, 2651.20, 200, true),
                new Bar("MT5", "XAUUSD", Timeframe.M15, ts - 900_000L, ts, 2651.20, 2655.40, 2650.80, 2654.75, 250, true)
        );

        String prompt = TemporalPromptMasker.buildMaskedAlpharsixPrompt(snap, Timeframe.M15, bars, "RAG sample");
        assertFalse(prompt.contains("2026"), "Must NOT expose calendar year");
        assertFalse(prompt.contains("2654"), "Must NOT expose absolute price 2654");
        assertFalse(prompt.contains("2648"), "Must NOT expose absolute price 2648");
        assertFalse(prompt.contains(String.valueOf(ts)), "Must NOT expose epoch ms");
        assertTrue(prompt.contains("LONDON_NY_OVERLAP"), "Must contain UTC session label");
        assertTrue(prompt.contains("T-1:") && prompt.contains("T0:"), "Must use relative bar steps");
    }
}
