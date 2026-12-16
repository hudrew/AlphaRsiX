package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.SyntheticTickFeed;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.TradingSession;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.lang.foreign.Arena;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class MicroTableExporterTest {

    private static Path fixturesConfigDir() {
        for (Path candidate : List.of(
                Path.of("../test-fixtures/config"),
                Path.of("alpharsix/test-fixtures/config"),
                Path.of("/build/demo-config"))) {
            if (Files.isRegularFile(candidate.resolve("xauusd-pilot.yaml"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException("Cannot locate test-fixtures/config directory");
    }

    @Test
    void microEventSamplerMaintainsExactPrefixInvariance() {
        InstrumentSpec spec = InstrumentRegistry.builtInDefaults().require("XAUUSD");
        var shortRun = newSampler(spec);
        var fullRun = newSampler(spec);
        int[] ticks = {0};
        SyntheticTickFeed.defaultDemo(spec, 6).streamTicks(t -> {
            if (++ticks[0] <= 25_000) {
                shortRun.onTick(t);
            }
            fullRun.onTick(t);
        });
        assertTrue(ticks[0] >= 30_000, "Must stream at least N >= 5000 extra ticks");
        assertFalse(shortRun.rows().isEmpty());
        assertTrue(shortRun.rows().stream().anyMatch(r -> "M1_CLOSE".equals(r.trigger_type())),
                "Should emit M1_CLOSE rows");
        var prefixOfFull = fullRun.rows().stream()
                .filter(r -> r.decision_seq() <= 25_000)
                .toList();
        assertEquals(shortRun.rows(), prefixOfFull, "MicroEventSampler must be bit-for-bit prefix invariant");
    }

    @Test
    void reclaimKeepsItsOriginalSideAndLevelAndExpiresFromTheFirstBreach() {
        var sweep = new MicroEventSampler.SweepTracker();
        assertNull(sweep.onQuote(0, 100.0, 101.0, 99.0, 1.0));
        var breach = sweep.onQuote(1_000, 101.5, 101.0, 99.0, 1.0);
        assertEquals("SWEEP_HIGH", breach.type());
        assertNull(sweep.onQuote(2_000, 102.0, 102.5, 99.0, 1.0));
        assertNull(sweep.onQuote(3_000, 101.5, 102.5, 99.0, 1.0));
        var reclaim = sweep.onQuote(4_000, 100.9, 102.5, 99.0, 1.0);
        assertEquals("RECLAIM_HIGH", reclaim.type());
        assertEquals(1_000, reclaim.breachMs());
        assertEquals(101.0, reclaim.anchor());
        assertEquals(102.0, reclaim.extreme());
        assertEquals(1.1, reclaim.reclaimRatio(), 1e-9);
        assertNull(sweep.onQuote(5_000, 100.8, 102.5, 99.0, 1.0));

        assertEquals("SWEEP_LOW", sweep.onQuote(6_000, 98.0, 102.5, 99.0, 1.0).type());
        assertNull(sweep.onQuote(65_000, 97.0, 102.5, 99.0, 1.0));
        assertNull(sweep.onQuote(66_001, 99.1, 102.5, 99.0, 1.0));
        assertEquals("SWEEP_LOW", sweep.onQuote(67_000, 98.0, 102.5, 99.0, 1.0).type());
        var lowReclaim = sweep.onQuote(68_000, 99.0, 102.5, 98.3, 1.0);
        assertEquals("RECLAIM_LOW", lowReclaim.type());
        assertEquals(99.0, lowReclaim.anchor());
    }

    @Test
    void microTableExporterIsByteReproducibleAndExportsAllShortTermTemplates(@TempDir Path tmp) throws Exception {
        Path cfg = fixturesConfigDir();
        Path outA = tmp.resolve("microA");
        Path outB = tmp.resolve("microB");

        MicroTableExporter.main(new String[]{"--plan", "xauusd-pilot.yaml", cfg.toString(), outA.toString()});
        MicroTableExporter.main(new String[]{cfg.toString(), outB.toString(), "--plan=xauusd-pilot.yaml"});

        for (String name : List.of("micro_features.jsonl", "micro_labels.jsonl", "micro_manifest.json")) {
            assertEquals(AlphaReplay.hash(outA.resolve(name)), AlphaReplay.hash(outB.resolve(name)),
                    "Byte mismatch on " + name);
        }

        var manifest = AlphaReplay.JSON.readTree(outA.resolve("micro_manifest.json").toFile());
        assertEquals("MICRO_WIDE_TABLES", manifest.path("kind").asText());
        assertEquals(MicroEventSampler.SWEEP_EVENT_SEMANTICS, manifest.path("sweep_event_semantics").asText());
        assertEquals("SINGLE_INSTRUMENT_PILOT", manifest.path("universe_scope").asText());
        assertEquals(MicroTableExporter.STANDARD_TEMPLATES.size(), manifest.path("horizons").size());
        long featCount = manifest.path("feature_rows").asLong();
        long lblCount = manifest.path("label_rows").asLong();
        assertTrue(featCount > 500, "Dual-clock M1 + micro-event should emit > 500 rows for 72h, got " + featCount);
        assertEquals(featCount * MicroTableExporter.STANDARD_TEMPLATES.size() * 2L, lblCount);
    }

    @Test
    void scalpUsesTheFirstQuoteAfterBothExecutionDelays(@TempDir Path tmp) throws Exception {
        long t0 = 1_736_150_400_000L;
        Path quotesBin = tmp.resolve("quotes.bin");
        try (var out = new DataOutputStream(Files.newOutputStream(quotesBin))) {
            writeQuote(out, t0, 2650.00, 2650.10);
            writeQuote(out, t0 + 100, 2650.01, 2650.11);
            writeQuote(out, t0 + 250, 2650.02, 2650.12);
            writeQuote(out, t0 + 500, 2649.00, 2649.10);
            writeQuote(out, t0 + 700, 2648.90, 2649.00);
            writeQuote(out, t0 + 800, 2648.80, 2648.90);
        }
        var plan = new AlphaReplay.Plan(List.of("XAUUSD"), "test", 72, 250L, 5_000L, 300_000L,
                BigDecimal.ONE, 1.5, null, 1729, 200, 10, 10, 0.1,
                "USD", Map.of(), "PER_LOT", BigDecimal.ZERO, "US_DST_EET", "NY_17_V2", "SPOT");
        var template = MicroTableExporter.STANDARD_TEMPLATES.stream()
                .filter(t -> "SCALP_ASYM".equals(t.code())).findFirst().orElseThrow();
        try (var arena = Arena.ofConfined()) {
            var quotes = AlphaSettlement.Quotes.read(quotesBin, arena);
            var label = MicroTableExporter.evaluateMicroLabel(plan, MarketRuleRegistry.requireCalendar("NY_17_V2"),
                    InstrumentRegistry.builtInDefaults().require("XAUUSD"), quotes, null, null,
                    syntheticRow(t0, 1.0), template, 1, null);
            assertEquals("OK", label.status());
            assertEquals(t0 + 250, label.entry_ms());
            assertEquals(2650.12, label.entry_px());
            assertEquals(t0 + 500, label.exit_trigger_ms());
            assertEquals(t0 + 800, label.exit_ms());
            assertEquals(2648.80, label.exit_px());
        }
    }

    @Test
    void limitPullbackRequiresStrictPenetrationAndTrailingStopLocksProfit(@TempDir Path tmp) throws Exception {
        InstrumentSpec spec = InstrumentRegistry.builtInDefaults().require("XAUUSD");
        Path quotesBin = tmp.resolve("XAUUSD.bin");
        long t0 = 1_736_150_400_000L; // 2025-01-06T08:00:00Z (LONDON)
        // Construct deterministic tick sequence:
        // t0+0ms: bid=2650.00, ask=2650.10 (ref entry for LONG = 2650.10, atr=1.0 -> limitPx = 2649.90, eps=0.01)
        // t0+1000ms: ask=2649.90 (exact touch, NOT penetrated -> must NOT fill!)
        // t0+2000ms: ask=2649.88 (strictly penetrated <= 2649.89 -> FILLS at 2649.90!)
        // t0+10000ms: bid=2650.90 (move = +1.0 ATR -> activates BE & trail at 1.0 - 0.6 = +0.4 ATR)
        // t0+20000ms: bid=2650.25 (move = +0.35 ATR <= 0.40 ATR -> exits via TRAIL_STOP!)
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(quotesBin)))) {
            writeQuote(out, t0, 2650.00, 2650.10);
            writeQuote(out, t0 + 1_000L, 2649.80, 2649.90);
            writeQuote(out, t0 + 2_000L, 2649.78, 2649.88);
            writeQuote(out, t0 + 10_000L, 2650.90, 2651.00);
            writeQuote(out, t0 + 20_000L, 2650.25, 2650.35);
            writeQuote(out, t0 + 40_000L, 2650.10, 2650.20);
        }

        // Touch-only sequence (never penetrates -> must be UNFILLED)
        Path touchOnlyBin = tmp.resolve("XAUUSD_TOUCH.bin");
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(touchOnlyBin)))) {
            writeQuote(out, t0, 2650.00, 2650.10);
            writeQuote(out, t0 + 1_000L, 2649.80, 2649.90); // exact touch only
            writeQuote(out, t0 + 20_000L, 2650.50, 2650.60); // past 15s wait
        }

        var plan = new AlphaReplay.Plan(
                List.of("XAUUSD"), "test", 72, 0L, 5_000L, 300_000L,
                BigDecimal.ONE, 1.5, null, 1729, 200, 10, 10, 0.1,
                "USD", Map.of(), "PER_LOT", BigDecimal.ZERO, "US_DST_EET", "NY_17_V2", "SPOT");
        var calendar = MarketRuleRegistry.requireCalendar("NY_17_V2");
        var row = syntheticRow(t0, 1.0);
        var limitTpl = MicroTableExporter.STANDARD_TEMPLATES.stream()
                .filter(t -> "LIMIT_PULLBACK_15S".equals(t.code())).findFirst().orElseThrow();

        try (var arena = Arena.ofConfined()) {
            var q = AlphaSettlement.Quotes.read(quotesBin, arena);
            var filled = MicroTableExporter.evaluateMicroLabel(plan, calendar, spec, q, null, null, row, limitTpl, 1, null);
            assertEquals("OK", filled.status());
            assertTrue(filled.filled());
            assertEquals(t0 + 2_000L, filled.entry_ms(), "Must fill strictly on penetration tick, not touch tick");
            assertEquals(2649.90, filled.entry_px(), 1e-9);
            assertEquals("TRAIL_STOP", filled.exit_reason());
            assertEquals(t0 + 20_000L, filled.exit_ms());
            assertEquals(2650.25, filled.exit_px(), 1e-9);
            assertTrue(filled.mfe_atr() >= 0.99);
            assertEquals(8_000L, filled.time_to_mfe_ms());

            var qTouch = AlphaSettlement.Quotes.read(touchOnlyBin, arena);
            var unfilled = MicroTableExporter.evaluateMicroLabel(plan, calendar, spec, qTouch, null, null, row, limitTpl, 1, null);
            assertEquals("UNFILLED", unfilled.status());
            assertEquals("LIMIT_TIMEOUT", unfilled.reason_code());
            assertFalse(unfilled.filled());
        }
    }

    @Test
    void rejectsMissingOrInvertedSessionCostBeforeExport(@TempDir Path tmp) throws Exception {
        Path cfg = fixturesConfigDir();
        Path calibration = tmp.resolve("slippage.json");
        Path out = tmp.resolve("must-not-exist");
        var args = new String[]{"--plan", "xauusd-pilot.yaml", "--slippage-calibration",
                calibration.toString(), cfg.toString(), out.toString()};
        for (String csv : List.of(
                """
                {"sessions":{"ASIA":{"normal_pips":1.2,"stress_pips":0.8}}}
                """,
                """
                {"sessions":{"ASIA":{"stress_pips":1.5}}}
                """)) {
            Files.writeString(calibration, csv);
            assertThrows(IllegalArgumentException.class, () -> MicroTableExporter.run(args, null));
            assertFalse(Files.exists(out));
        }
    }

    @Test
    void pinnedUsdCostUsesEntryAndExitRatesSeparately() {
        var calibration = new MicroTableExporter.SlippageCalibration(Map.of(
                "ASIA", new MicroTableExporter.SessionSlippage(0.2, 0.6, 5, "EMPIRICAL"),
                "LONDON", new MicroTableExporter.SessionSlippage(0.8, 2.0, 5, "EMPIRICAL")),
                null, null, null, null, null, null);
        assertEquals(0.5, MicroTableExporter.twoLegPips(calibration, "ASIA", "LONDON", false, false), 1e-9);
        assertEquals(1.3, MicroTableExporter.twoLegPips(calibration, "ASIA", "LONDON", false, true), 1e-9);
        assertEquals(0.4, MicroTableExporter.twoLegPips(calibration, "ASIA", "LONDON", true, false), 1e-9);
    }

    private static void writeQuote(DataOutputStream out, long ts, double bid, double ask) throws Exception {
        out.writeLong(ts);
        out.writeDouble(bid);
        out.writeDouble(ask);
    }

    private static MicroEventSampler.MicroWideRow syntheticRow(long ts, double atr1m) {
        return new MicroEventSampler.MicroWideRow(
                "row-1", "XAUUSD", "SWEEP_LOW", "test", ts - 60_000L, ts, ts, ts, 0L,
                2650.0, 2650.1, 2650.05, 1.0, 0.1, 0.0, false, "", true, atr1m, atr1m * 2.2,
                8, 0, "LONDON", 0.25,
                1.0, 1.1, 1.0, 0.5, 0.4, 0.4, 0.1, 0.1, 0.2, 0.2, 0.3, 2.0, 0.1,
                0.5, 0.5, 0.3, 10, 25, 0.05, 0.04, 1.5, -0.1, 1.2,
                50, 50, 50, 50,
                "NORMAL_MOMENTUM", 1, "NORMAL_MOMENTUM", 1, 24.0, 0.6,
                "NORMAL_MOMENTUM", 1, "NORMAL_MOMENTUM", 1, "NORMAL_MOMENTUM", 1,
                "HIGH_VOL_TREND", 1, 30.0, 0.7, "NORMAL_MOMENTUM", 1, "NORMAL_MOMENTUM", 1,
                2649.8, 2650.2, 2649.7, 2650.05,
                2649.9, 2649.7, 2649.5, "BULLISH", 55.0, 0.2, false,
                2649.8, 0.25, 2649.8, 2650.3, 2649.4, 2649.5, 2651.0, null, null, null
        );
    }

    private static MicroEventSampler newSampler(InstrumentSpec spec) {
        var sampler = new MicroEventSampler(
                new DefaultMultiTimeframeEngine(spec, AlpharsixEngineConfig.defaults()),
                new StreamingIndicatorEngine(spec, IndicatorConfig.defaults(), List.of(), TradingSession.NY_17_V2),
                "micro-test", "raw|spec", "feed");
        SyntheticTickFeed.generateWarmupBars(spec).forEach(sampler::seed);
        return sampler;
    }
}
