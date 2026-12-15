package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.TradingSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaSettlementTest {
    @Test void roundTrip() {
        for (int d : new int[]{1,-1}) {
            var row = AlphaSettlement.settle("test","FIXED","NORMAL",d,valueOf(100.10),
                    valueOf(d == 1 ? 100.60 : 99.60),TWO,TEN,ONE,ONE,valueOf(0.01),valueOf(0.60));
            assertEquals("8.40",row.net());
            assertEquals("0", row.taxes());
            assertEquals("0", row.financing());
            assertEquals("linear-v1", row.cost_version());
        }
        assertThrows(IllegalArgumentException.class, () -> AlphaSettlement.settle("","FIXED","",1,
                ONE,TWO,ONE,ONE,null,ONE,ZERO,ZERO));
    }

    @Test void closedBarDay() {
        for (var date : new String[]{"2026-01-07T22:00:00Z","2026-07-07T21:00:00Z"}) {
            var t = Instant.parse(date).toEpochMilli();
            var session = TradingSession.NY_17_V2;
            assertEquals(t,session.open(t).toInstant().toEpochMilli());
            assertEquals(session.barDay(t)+1,session.barDay(t+1));
        }
    }

    @Test void rolloverCountingRespectsDstAndTripleDay() {
        // 2026-01-07 is Wednesday (EST: NY 17:00 = 22:00 UTC)
        long wedEstBefore = Instant.parse("2026-01-07T21:55:00Z").toEpochMilli();
        long wedEstAfter = Instant.parse("2026-01-07T22:05:00Z").toEpochMilli();
        assertEquals(0, MarketRuleRegistry.countRolloverDays(wedEstBefore, wedEstBefore + 60_000,
                TradingSession.NY_17_V2, DayOfWeek.WEDNESDAY));
        assertEquals(3, MarketRuleRegistry.countRolloverDays(wedEstBefore, wedEstAfter,
                TradingSession.NY_17_V2, DayOfWeek.WEDNESDAY));
        assertEquals(1, MarketRuleRegistry.countRolloverDays(wedEstBefore, wedEstAfter,
                TradingSession.NY_17_V2, null));

        // 2026-07-07 is Tuesday (EDT: NY 17:00 = 21:00 UTC)
        long tueEdtBefore = Instant.parse("2026-07-07T20:55:00Z").toEpochMilli();
        long tueEdtAfter = Instant.parse("2026-07-07T21:05:00Z").toEpochMilli();
        assertEquals(1, MarketRuleRegistry.countRolloverDays(tueEdtBefore, tueEdtAfter,
                TradingSession.NY_17_V2, DayOfWeek.WEDNESDAY));
        // Under UTC_22_V2, 20:55 -> 21:05 does NOT cross 22:00 UTC
        assertEquals(0, MarketRuleRegistry.countRolloverDays(tueEdtBefore, tueEdtAfter,
                TradingSession.UTC_22_V2, DayOfWeek.WEDNESDAY));

        // Under UTC_00_V2, crossing 00:00 UTC counts 1 rollover
        long utcBefore = Instant.parse("2026-01-07T23:55:00Z").toEpochMilli();
        long utcAfter = Instant.parse("2026-01-08T00:05:00Z").toEpochMilli();
        assertEquals(1, MarketRuleRegistry.countRolloverDays(utcBefore, utcAfter,
                TradingSession.UTC_00_V2, null));
    }

    @Test void taxesAndSignedFinancingHandCalculatedFixture() {
        // Long: entry=100, exit=102, qty=2, mult=10, fx=1, slip=0, comm=0.60/lot -> 1.20
        // gross = 40, nominal_entry = 2000, nominal_exit = 2040
        // taxBps = 5 -> (2000 + 2040) * 5 / 10000 = 2.02
        // financingRate = +3.50/lot/day * 2 lots * 3 days (Wed triple) = +21.00 (cost)
        // net = 40 - 1.20 - 2.02 - 21.00 = 15.78
        var longRow = AlphaSettlement.settle("fin-l", "FIXED", "ZERO", 1,
                valueOf(100), valueOf(102), TWO, TEN, ONE, ONE, ZERO,
                AlphaReplay.FeeModel.PER_LOT, valueOf(0.60), "USD",
                valueOf(5), valueOf(3.50), 3, true);
        assertEquals("linear-v2", longRow.cost_version());
        assertEquals("2.020000000000000000", longRow.taxes());
        assertEquals("21.000000000000000000", longRow.financing());
        assertEquals("15.78", longRow.net());

        // Short with negative financing rate (swap credit = -1.50/lot/day * 2 * 3 = -9.00 -> adds 9.00 to net)
        // entry=100, exit=98, gross=40, tax=(2000+1960)*5/10000=1.98, comm=1.20, fin=-9.00
        // net = 40 - 1.20 - 1.98 - (-9.00) = 45.82
        var shortRow = AlphaSettlement.settle("fin-s", "FIXED", "ZERO", -1,
                valueOf(100), valueOf(98), TWO, TEN, ONE, ONE, ZERO,
                AlphaReplay.FeeModel.PER_LOT, valueOf(0.60), "USD",
                valueOf(5), valueOf(-1.50), 3, true);
        assertEquals("linear-v2", shortRow.cost_version());
        assertEquals("1.980000000000000000", shortRow.taxes());
        assertEquals("-9.000000000000000000", shortRow.financing());
        assertEquals("45.82", shortRow.net());
    }

    @Test void scheduledMarketClosureExcludesEarlyCloseAndHoliday(@TempDir Path tmp) throws Exception {
        InstrumentSpec xau = InstrumentRegistry.builtInDefaults().require("XAUUSD");
        long tSig = Instant.parse("2026-01-07T17:50:00Z").toEpochMilli();
        writeSampleAndQuotes(tmp, "XAUUSD", tSig, 2650.0, 2652.0);

        // Early close starts at 18:00:00Z while 3*M5 ends at 18:05:00Z -> MARKET_CLOSED
        long closeStart = Instant.parse("2026-01-07T18:00:00Z").toEpochMilli();
        long closeEnd = Instant.parse("2026-01-07T22:00:00Z").toEpochMilli();
        var plan = new AlphaReplay.Plan(
                List.of("XAUUSD"), "closure-v1", 24, 250, 5000, 300_000,
                ONE, 10.0, null, 1729, 200, 2, 2, 0.1,
                "USD", Map.of(), "PER_LOT", ZERO, "US_DST_EET", "NY_17_V2", "SPOT",
                List.of(new AlphaReplay.MarketClosure(closeStart, closeEnd, "EARLY_CLOSE")),
                ZERO, null, null, null, false, 0.0, null, 0.05, 0.95
        );
        AlphaSettlement.run(plan, Map.of("XAUUSD", xau), tmp);
        var labels = AlphaReplay.JSON.readTree(tmp.resolve("labels.json").toFile());
        var ledger = AlphaReplay.JSON.readTree(tmp.resolve("ledger.json").toFile());
        assertEquals(2, labels.size());
        assertEquals("EXCLUDED", labels.get(0).path("status").asText());
        assertEquals("MARKET_CLOSED", labels.get(0).path("reason_code").asText());
        assertEquals(0, ledger.size());
    }

    @Test void missingExplicitFinancingOnRolloverExcludesTrade(@TempDir Path tmp) throws Exception {
        InstrumentSpec xau = InstrumentRegistry.builtInDefaults().require("XAUUSD");
        // Crosses NY 17:00 rollover (2026-01-07T22:00:00Z)
        long tSig = Instant.parse("2026-01-07T21:55:00Z").toEpochMilli();
        writeSampleAndQuotes(tmp, "XAUUSD", tSig, 2650.0, 2652.0);

        var strictPlan = new AlphaReplay.Plan(
                List.of("XAUUSD"), "fin-strict-v1", 24, 250, 5000, 300_000,
                ONE, 10.0, null, 1729, 200, 2, 2, 0.1,
                "USD", Map.of(), "PER_LOT", ZERO, "US_DST_EET", "NY_17_V2", "SPOT",
                List.of(), ZERO, null, null, "WEDNESDAY", true, 0.0, null, 0.05, 0.95
        );
        AlphaSettlement.run(strictPlan, Map.of("XAUUSD", xau), tmp);
        var labels = AlphaReplay.JSON.readTree(tmp.resolve("labels.json").toFile());
        var ledger = AlphaReplay.JSON.readTree(tmp.resolve("ledger.json").toFile());
        assertEquals("EXCLUDED", labels.get(0).path("status").asText());
        assertEquals("MISSING_FINANCING", labels.get(0).path("reason_code").asText());
        assertEquals(0, ledger.size());

        // With explicit financing rate configured, Wednesday triple rollover settles with linear-v2
        var fundedPlan = new AlphaReplay.Plan(
                List.of("XAUUSD"), "fin-funded-v1", 24, 250, 5000, 300_000,
                ONE, 10.0, null, 1729, 200, 2, 2, 0.1,
                "USD", Map.of(), "PER_LOT", ZERO, "US_DST_EET", "NY_17_V2", "SPOT",
                List.of(), ZERO, valueOf(5.0), valueOf(-2.0), "WEDNESDAY", true, 0.0, null, 0.05, 0.95
        );
        AlphaSettlement.run(fundedPlan, Map.of("XAUUSD", xau), tmp);
        var fundedLedger = AlphaReplay.JSON.readTree(tmp.resolve("ledger.json").toFile());
        assertEquals(6, fundedLedger.size());
        assertEquals("linear-v2", fundedLedger.get(0).path("cost_version").asText());
        assertEquals("15.000000000000000000", fundedLedger.get(0).path("financing").asText());
    }

    private static void writeSampleAndQuotes(Path dir, String symbol, long tSig, double entryPx, double exitPx) throws Exception {
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(dir.resolve(symbol + ".bin"))))) {
            long[] times = {tSig, tSig + 300, tSig + 250_000, tSig + 500_000, tSig + 750_000, tSig + 900_000};
            for (int k = 0; k < times.length; k++) {
                double bid = (k == times.length - 1) ? exitPx : entryPx - 0.1;
                double ask = (k == times.length - 1) ? exitPx + 0.1 : entryPx;
                out.writeLong(times[k]);
                out.writeDouble(bid);
                out.writeDouble(ask);
            }
        }
        var sample = new AlphaSampler.Sample(
                "s1", symbol, "M5", "test-v1", tSig, tSig, tSig, 1L,
                "HIGH_VOL_TREND", 1, tSig, 1, false, true,
                entryPx, 2.0, 0.9, 30.0, entryPx, entryPx, entryPx + 0.5,
                "QUOTE_COUNT", 1, 0.25, "");
        AlphaReplay.JSON.writeValue(dir.resolve(symbol + ".features.json").toFile(), List.of(sample));
    }
}
