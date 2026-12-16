package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.Mt5CsvTickFeed;
import com.quant.alpharsix.common.model.DataQualityStats;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Mt5CsvTickFeedTest {

    @Test
    void archiveDigestCoversRawBytesIncludingSkippedRows(@TempDir Path dir) throws Exception {
        Path csv = dir.resolve("quotes.csv");
        Files.writeString(csv, "<DATE>,<TIME>,<BID>,<ASK>\r\n2026.01.05,02:00:00.100,2650.10,2650.30\r\ninvalid row\r\n");
        var spec = InstrumentRegistry.builtInDefaults().require("XAUUSD");
        var converter = BrokerTimeConverter.defaultUsDstEet();
        var feed = new Mt5CsvTickFeed(csv, spec, converter, 300, true);
        var prices = new ArrayList<NormalizedTick>();
        assertNull(feed.contentSha256());
        feed.streamTicks(prices::add);
        assertEquals(1, prices.size());
        assertEquals(CryptoHashUtils.sha256Hex(csv), feed.contentSha256());
        var untracked = new Mt5CsvTickFeed(csv, spec, converter, 300);
        untracked.streamTicks(tick -> {});
        assertNull(untracked.contentSha256());
    }

    @Test
    void streamsCleansForwardFillsAndDropsOutOfOrderRows(@TempDir Path tempDir) throws Exception {
        Path csv = tempDir.resolve("XAUUSD_ticks.csv");
        String content = """
                <DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>
                2026.01.05\t02:00:00.100\t2650.10\t2650.30\t\t0
                2026.01.05\t02:00:00.100\t2650.15\t\t\t0
                2026.01.05\t01:59:59.000\t2649.00\t2649.20\t\t0
                2026.01.05\t02:00:01.000\t2650.50\t2650.20\t\t0
                2026.01.05\t02:00:02.000\t\t2650.40\t\t0
                """;
        Files.writeString(csv, content, StandardCharsets.UTF_8);

        InstrumentSpec xau = InstrumentRegistry.builtInDefaults().require("XAUUSD");
        Mt5CsvTickFeed feed = new Mt5CsvTickFeed(csv, xau, BrokerTimeConverter.defaultUsDstEet(), 300);

        List<NormalizedTick> ticks = new ArrayList<>();
        feed.streamTicks(ticks::add);

        assertEquals(3, ticks.size(), "3 valid ticks (1 normal + 2 forward-filled); 1 out-of-order + 1 inverted dropped");
        assertEquals(2650.30, ticks.get(1).ask(), 1e-9, "Blank ASK should forward-fill previous valid ASK");
        assertEquals(2650.15, ticks.get(2).bid(), 1e-9, "Blank BID should forward-fill previous valid BID");

        DataQualityStats dq = feed.dataQualityStats();
        assertEquals(5, dq.totalRowsRead());
        assertEquals(3, dq.validTicksEmitted());
        assertEquals(2, dq.forwardFilledSides());
        assertEquals(1, dq.droppedInvalidPriceRows());
        assertEquals(1, dq.droppedOutOfOrderRows());
        assertEquals(1, dq.sameMillisecondTicks());
        assertEquals(0.01, dq.inferredRawTickSize(), 1e-9);
    }
}
