package com.quant.alpharsix.backtest.report;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline.BarWithFeatures;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ChartReferenceLevelsTest {
    @Test void wilderSeedsAfterFourteenChangesAndUsesGaps() {
        List<BarWithFeatures> bars = new ArrayList<>();
        for (int i = 0; i < 15; i++) bars.add(bar("src", Timeframe.M1, i * 60_000L, (i + 1) * 60_000L, 105, 95, 100, true));
        bars.add(bar("src", Timeframe.M1, 900_000, 960_000, 125, 115, 120, true));
        bars.add(bar("src", Timeframe.M1, 960_000, 1_020_000, 130, 80, 120, false));
        bars.add(bar("other", Timeframe.M1, 1_020_000, 1_080_000, 122, 118, 120, true));
        var result = ChartReferenceLevels.wilderAtr14(bars);
        assertEquals(2, result.size());
        assertEquals(10, result.get(840_000L), 1e-10);
        assertEquals(10 + 15.0 / 14, result.get(900_000L), 1e-10);
        assertEquals(ChartReferenceLevels.wilderAtr14(bars.subList(0, 15)).get(840_000L), result.get(840_000L));
    }

    @Test void rejectsNonpositiveQuotesAndRequiresFreshPriorCloseAfterReset() {
        List<BarWithFeatures> bars = new ArrayList<>();
        for (int i = 0; i < 14; i++) bars.add(bar("src", Timeframe.M1, i * 60_000L, (i + 1) * 60_000L, 105, 95, 100, true));
        bars.add(bar("src", Timeframe.M1, 840_000, 900_000, 100, 0, 95, true));
        for (int i = 15; i < 30; i++) bars.add(bar("src", Timeframe.M1, i * 60_000L, (i + 1) * 60_000L, 106, 94, 100, true));
        var atr = ChartReferenceLevels.wilderAtr14(bars);
        assertEquals(1, atr.size());
        assertEquals(12, atr.get(29 * 60_000L), 1e-10);
    }

    @Test void referenceLevelsUseOnlyObservedClosedBarsBeforeDisplayCutoffAndSameSource() {
        var days = List.of(
                bar("src", Timeframe.D1, "2025-02-28T00:00:00Z", "2025-03-01T00:00:00Z", 160, 60, 100, true),
                bar("src", Timeframe.D1, "2025-03-03T00:00:00Z", "2025-03-04T00:00:00Z", 130, 70, 100, true),
                bar("src", Timeframe.D1, "2025-03-07T00:00:00Z", "2025-03-08T00:00:00Z", 120, 90, 111, true),
                bar("other", Timeframe.D1, "2025-03-08T00:00:00Z", "2025-03-09T00:00:00Z", 999, 1, 120, true),
                bar("src", Timeframe.D1, "2025-03-10T00:00:00Z", "2025-03-11T00:00:00Z", 999, 1, 100, true));
        var minutes = List.of(
                bar("src", Timeframe.M1, "2025-03-10T06:59:00Z", "2025-03-10T07:00:00Z", 109, 93, 100, true),
                bar("src", Timeframe.M1, "2025-03-10T09:59:00Z", "2025-03-10T10:00:00Z", 110, 89, 100, true),
                bar("other", Timeframe.M1, "2025-03-10T09:59:00Z", "2025-03-10T10:00:00Z", 999, 1, 100, true),
                bar("src", Timeframe.M1, "2025-03-10T10:00:00Z", "2025-03-10T10:01:00Z", 999, 1, 100, true));
        var snapshot = ChartReferenceLevels.snapshot(List.of(minutes.get(1)), days, minutes);
        assertEquals("UTC_00_V2", snapshot.tradingSession());
        assertEquals(ms("2025-03-10T10:00:00Z"), snapshot.asOfUtcMs());
        assertEquals(120, price(snapshot, "PDH"));
        assertEquals(90, price(snapshot, "PDL"));
        assertEquals(111, price(snapshot, "PDC"));
        assertEquals(130, price(snapshot, "PWH"));
        assertEquals(70, price(snapshot, "PWL"));
        assertEquals(160, price(snapshot, "PMH"));
        assertEquals(60, price(snapshot, "PML"));
        assertEquals(109, price(snapshot, "ASIA_HIGH"));
        assertEquals(89, price(snapshot, "SESSION_LOW"));
        assertNull(price(snapshot, "NY_HIGH"));
        assertEquals("UNAVAILABLE", level(snapshot, "NY_HIGH").state());
        assertEquals("OBSERVED_CLOSED_BARS", level(snapshot, "PWH").coverage());
    }

    @Test void recognizesNewYorkTradingDayAcrossDstAndRejectsFutureBars() {
        var closed = bar("src", Timeframe.D1, "2025-03-08T22:00:00Z", "2025-03-09T21:00:00Z", 120, 90, 100, true);
        var future = bar("src", Timeframe.D1, "2025-03-09T21:00:00Z", "2025-03-10T21:00:00Z", 999, 1, 100, true);
        var anchor = bar("src", Timeframe.H1, "2025-03-09T20:00:00Z", "2025-03-09T21:00:00Z", 110, 95, 100, true);
        var snapshot = ChartReferenceLevels.snapshot(List.of(anchor), List.of(closed, future), List.of());
        assertEquals("NY_17_V2", snapshot.tradingSession());
        assertEquals(120, price(snapshot, "PDH"));
        assertEquals(ms("2025-03-09T21:00:00Z"), level(snapshot, "PDH").periodEndUtcMs());
        assertNull(price(ChartReferenceLevels.snapshot(List.of(), List.of(closed), List.of()), "PDH"));
    }

    @Test void serializesAdditiveChartContractWithoutInventingVolume() {
        var d1 = bar("src", Timeframe.D1, "2025-03-10T00:00:00Z", "2025-03-11T00:00:00Z", 110, 90, 100, true);
        var rows = List.of(d1);
        var payload = DashboardDataExporter.buildChartPayload("XAUUSD", "D1", "all",
                rows, List.of(), List.of(), Map.of(), ChartReferenceLevels.wilderAtr14(rows), rows,
                List.of(), null, null);
        var node = JsonYamlMappers.json().valueToTree(payload);
        assertEquals("UTC_24H", node.path("chartCalendar").asText());
        assertEquals("WILDER", node.path("atr14Meta").path("method").asText());
        assertEquals("PREVIOUS_CLOSE_REQUIRED", node.path("atr14Meta").path("seed").asText());
        assertEquals("OBSERVED_BARS_ONLY", node.path("atr14Meta").path("gapPolicy").asText());
        assertFalse(node.has("closedDateKeys"), "calendar labels do not certify trading closures");
        assertEquals("D1", node.path("referenceLevels").path("levels").get(0).path("source").asText());
        assertEquals(110, node.path("referenceLevels").path("levels").get(0).path("price").asDouble());
        var candle = node.path("bars").get(0);
        assertTrue(candle.path("closed").asBoolean());
        assertTrue(candle.path("atr14").isNull() || candle.path("atr14").isMissingNode());
        assertFalse(candle.has("volumeMode"));
        assertTrue(candle.has("atrRatio"));
    }

    private static ChartReferenceLevels.Level level(ChartReferenceLevels.Snapshot snapshot, String id) {
        return snapshot.levels().stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow();
    }

    private static Double price(ChartReferenceLevels.Snapshot snapshot, String id) { return level(snapshot, id).price(); }
    private static long ms(String stamp) { return Instant.parse(stamp).toEpochMilli(); }
    private static BarWithFeatures bar(String src, Timeframe tf, String open, String close, double h, double l, double c, boolean closed) {
        return bar(src, tf, ms(open), ms(close), h, l, c, closed);
    }
    private static BarWithFeatures bar(String src, Timeframe tf, long open, long close, double h, double l, double c, boolean closed) {
        return new BarWithFeatures(new Bar(src, "XAUUSD", tf, open, close, c, h, l, c, 1, closed),
                MarketAlpharsix.HALT, MarketDirection.NEUTRAL, 0, 0, 0, 0, 0, 0, 0, 0, false, null, null, null);
    }
}
