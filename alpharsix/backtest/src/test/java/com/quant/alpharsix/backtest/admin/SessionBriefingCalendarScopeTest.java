package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.loader.EconomicCalendarService.CalendarItem;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SessionBriefingCalendarScopeTest {
    @Test
    void filtersUnrelatedSymbolsBeforeApplyingEventLimit() {
        long now = 10_000_000L;
        CalendarItem goldOnly = event("gold", now, List.of("XAUUSD"));
        CalendarItem eur = event("eur", now, List.of("EURUSD"));
        CalendarItem outsideWindow = event("later", now + 25 * 3_600_000L, List.of("EURUSD"));
        assertEquals(List.of(eur), SessionBriefingService.relevantEvents(
                List.of(goldOnly, goldOnly, goldOnly, goldOnly, goldOnly, outsideWindow, eur), "EURUSD", now));
    }

    private static CalendarItem event(String id, long time, List<String> symbols) {
        return new CalendarItem(id, time, "", "USD", "US", "HIGH", "", "", "", "", "", "", "",
                "", 0L, 0L, symbols, "TEST", "");
    }
}
