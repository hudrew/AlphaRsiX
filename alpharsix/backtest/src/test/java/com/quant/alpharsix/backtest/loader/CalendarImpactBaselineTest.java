package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class CalendarImpactBaselineTest {
    private static final String HASH = "0".repeat(64);

    @Test
    void acceptsExactReviewedBytesAndRejectsFutureOrTemplateEstimates(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("impact.yaml");
        Files.writeString(file, """
                {"schema":"alpharsix-calendar-impact-v1","source":"REVIEWED_BROKER_NATIVE_REAL",
                 "reviewedAtUtcMs":2000,"cutoffUtcMs":1000,"reviewId":"R","reviewer":"A","producer":"B",
                 "reviewSha256":"%1$s","eventsSha256":"%1$s","barsSha256":{"XAUUSD":"%1$s"},
                 "rows":[{"symbol":"XAUUSD","category":"NFP","currency":"USD","samples":20,"median15m":2,
                    "p9015m":3,"median1h":4,"p901h":5,"dualSweeps15m":4,"dualSweeps1h":6}]}
                """.formatted(HASH));
        String pin = CryptoHashUtils.sha256Hex(Files.readAllBytes(file));
        var spec = new InstrumentSpec("XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL,
                "XAU", "USD", List.of("USD"), 0.1, 100, 1.0, 7, 8, 1.5, 3.0);
        var baseline = CalendarImpactBaseline.load(file, pin);
        var available = baseline.lookup(event("MT5_LOCAL"), spec, 2500);
        assertEquals("REVIEWED_HISTORY", available.get("status"));
        assertEquals(20.0, available.get("median15mPips"));
        assertEquals(30.0, available.get("dualSweep1hPct"));
        assertEquals("UNAVAILABLE", baseline.lookup(event("MT5_LOCAL"), spec, 2000).get("status"));
        assertEquals("UNAVAILABLE", baseline.lookup(event("TEMPLATE"), spec, 2500).get("status"));
        assertEquals("UNAVAILABLE", CalendarImpactBaseline.load(file, HASH)
                .lookup(event("MT5_LOCAL"), spec, 2500).get("status"));
    }

    private static EconomicCalendarService.CalendarItem event(String source) {
        return new EconomicCalendarService.CalendarItem("NFP", 3000, null, "USD", "US", "HIGH",
                "NFP", null, null, null, "NFP", null, null, null, 2900, 3100, List.of("XAUUSD"), source, null);
    }
}
