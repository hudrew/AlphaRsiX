package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.admin.Mt5ArchiveAnalytics.ArchiveTrades;
import com.quant.alpharsix.backtest.admin.Mt5ArchiveAnalytics.WhatIfFilter;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.TradeRecord;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Mt5ArchiveAnalyticsTest {
    private static final long MON = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();
    private static final long D = 86_400_000L;
    private static final long H = D / 24;

    @Test
    void emptyFiltersAreAnIdentityAndSessionUsesEntryUtc() {
        var trades = List.of(t(1, 2*H, 9*H, -50), t(2, 13*H, 15*H, 75),
                t(3, D + 13*H, D + 15*H, 25));
        var base = Mt5ArchiveAnalytics.simulateWhatIf(trades, Map.of(), null);
        assertEquals(base.baseline(), base.scenario());
        var result = Mt5ArchiveAnalytics.simulateWhatIf(trades, Map.of(),
                new WhatIfFilter(List.of("ASIA"), null, null, 10.0, null));
        assertEquals(1, result.excludedTradeCount());
        assertEquals(80.0, result.scenario().netProfitUsd());
        assertEquals(0.0, result.scenario().maxDrawdownUsd());
        assertNull(result.scenario().profitFactor());
    }

    @Test
    void stopUsesEarlierClosesOnlyAndDoesNotReleaseAfterRecovery() {
        var trades = List.of(t(1, 1, 5, -100), t(2, 2, 10, 250),
                t(3, 5, 8, 5), t(4, 9, 11, 500), t(5, 12, 14, 500),
                t(6, D+1, D+3, 20));
        var out = Mt5ArchiveAnalytics.simulateWhatIf(trades, Map.of(),
                new WhatIfFilter(null, null, null, null, 50.0));
        assertEquals(4, out.scenario().tradeCount());
        assertEquals(175.0, out.scenario().netProfitUsd());
        assertEquals(100.0, out.scenario().maxDrawdownUsd());
        assertNotNull(out.scenario().bootstrapDrawdownP95Usd());
    }

    @Test
    void portfolioAlignsFullIntersectionAndIncludesZeroDays() {
        var a = new ArchiveTrades("a", List.of(t(1, 1, 2, 900), t(2, D+1, D+2, -10),
                t(3, 2*D+1, 2*D+2, 20)), MON, MON+4*D);
        var b = new ArchiveTrades("b", List.of(t(4, D+1, D+2, 20),
                t(5, 2*D+1, 2*D+2, -40)), MON+D, MON+5*D);
        var flat = new ArchiveTrades("c", List.of(), MON+D, MON+4*D);
        var out = Mt5ArchiveAnalytics.analyzePortfolio(List.of(a, b, flat));
        assertEquals(3, out.alignedDays());
        assertEquals(-10.0, out.netProfitUsd());
        assertEquals(20.0, out.maxDrawdownUsd());
        assertEquals(-1, out.correlationMatrix().get(0).get(1), 1e-12);
        assertEquals(out.correlationMatrix().get(0).get(1), out.correlationMatrix().get(1).get(0));
        assertNull(out.correlationMatrix().get(0).get(2));
        assertEquals(2.0/3, out.weights().get("a"), 1e-12);
        assertEquals(0.0, out.weights().get("c"));
        assertThrows(IllegalArgumentException.class, () -> Mt5ArchiveAnalytics.analyzePortfolio(List.of(a, a)));
    }

    private static TradeRecord t(long ticket, long open, long close, double profit) {
        return new TradeRecord(ticket, "XAUUSD", "BUY", 1, MON + open, MON + close,
                100, 101, 0, 0, profit, profit, 0, "");
    }
}
