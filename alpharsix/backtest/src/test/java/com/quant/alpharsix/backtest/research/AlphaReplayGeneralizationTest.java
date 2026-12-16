package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.model.InstrumentSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.lang.foreign.Arena;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.List;
import java.util.Map;

import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaReplayGeneralizationTest {

    private static Path fixturesConfigDir() {
        for (Path candidate : List.of(
                Path.of("../test-fixtures/config"),
                Path.of("alpharsix/test-fixtures/config"),
                Path.of("/build/demo-config"))) {
            if (Files.isRegularFile(candidate.resolve("alpha-001.yaml"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException("Cannot locate test-fixtures/config directory");
    }

    @Test
    void xauusdSingleInstrumentPilotRunsWithoutUsdJpy(@TempDir Path tmp) throws Exception {
        Path cfg = fixturesConfigDir();
        Path outA = tmp.resolve("pilotA");
        Path outB = tmp.resolve("pilotB");

        AlphaReplay.main(new String[]{"--plan", "xauusd-pilot.yaml", cfg.toString(), outA.toString()});
        AlphaReplay.main(new String[]{cfg.toString(), outB.toString(), "--plan=xauusd-pilot.yaml"});

        assertTrue(Files.isRegularFile(outA.resolve("XAUUSD.bin")));
        assertTrue(Files.isRegularFile(outA.resolve("XAUUSD.features.json")));
        assertTrue(Files.isRegularFile(outA.resolve("labels.json")));
        assertTrue(Files.isRegularFile(outA.resolve("ledger.json")));
        assertTrue(Files.isRegularFile(outA.resolve("manifest.json")));
        assertFalse(Files.exists(outA.resolve("USDJPY.bin")), "XAUUSD pilot must not depend on USDJPY.bin");

        var manifest = AlphaReplay.JSON.readTree(outA.resolve("manifest.json").toFile());
        assertEquals("SINGLE_INSTRUMENT_PILOT", manifest.path("universe_scope").asText());
        assertEquals("xauusd-pilot.yaml", manifest.path("plan_file").asText());
        assertFalse(manifest.has("engine_replay_policy"));
        assertEquals("NY_17_V2", manifest.path("session").asText());
        assertEquals(1, manifest.path("plan").path("symbols").size());
        assertEquals("XAUUSD", manifest.path("plan").path("symbols").get(0).asText());
        assertEquals("USD", manifest.path("plan").path("accountCurrency").asText());
        assertEquals("PER_LOT", manifest.path("plan").path("feeModel").asText());

        var labels = AlphaReplay.JSON.readTree(outA.resolve("labels.json").toFile());
        var ledger = AlphaReplay.JSON.readTree(outA.resolve("ledger.json").toFile());
        assertTrue(labels.size() > 0);
        assertTrue(ledger.size() > 0);
        for (var row : ledger) {
            assertEquals("USD", row.path("account_ccy").asText());
            assertEquals("1", row.path("fx_rate").asText());
            assertEquals("1", row.path("entry_fx").asText());
            assertEquals("linear-v1", row.path("cost_version").asText());
        }

        // Byte-identical reproducibility across two runs
        for (String name : List.of("XAUUSD.bin", "XAUUSD.features.json", "labels.json", "ledger.json", "manifest.json")) {
            assertEquals(AlphaReplay.hash(outA.resolve(name)), AlphaReplay.hash(outB.resolve(name)), "Mismatch on " + name);
        }
    }

    @Test
    void legacyFourSymbolAlpha001RemainsByteCompatible(@TempDir Path tmp) throws Exception {
        Path cfg = fixturesConfigDir();
        Path out = tmp.resolve("legacy4");

        AlphaReplay.main(new String[]{cfg.toString(), out.toString()});

        var manifest = AlphaReplay.JSON.readTree(out.resolve("manifest.json").toFile());
        assertEquals("MULTI_SYMBOL_FAMILY", manifest.path("universe_scope").asText());
        assertEquals("alpha-001.yaml", manifest.path("plan_file").asText());
        assertEquals("FROZEN_ALPHA_001_EXCLUSIVE_BAR_DWELL", manifest.path("engine_replay_policy").asText());
        assertEquals(4, manifest.path("plan").path("symbols").size());

        var labels = AlphaReplay.JSON.readTree(out.resolve("labels.json").toFile());
        var ledger = AlphaReplay.JSON.readTree(out.resolve("ledger.json").toFile());
        assertEquals(568, labels.size());
        assertEquals(1704, ledger.size());
        assertEquals("ccff8f6cb853eddae7315452949f3edd2452d7678056596efac1f7a053378d69",
                AlphaReplay.hash(out.resolve("labels.json")));
        assertEquals("e2d3cd272d83de5cf6c602bb5f23bab66b2cbcb1f6eab4d4deac2601718f2fd7",
                AlphaReplay.hash(out.resolve("ledger.json")));
    }

    @Test
    void nonSixLetterSymbolsAndBpsOfNotionalHandCalculatedFixture() {
        var plan = new AlphaReplay.Plan(
                List.of("BTCUSDT", "AU2606", "600519.SH"),
                "multi-market-v1",
                24, 250, 5000, 300_000,
                ONE, 1.5, null,
                1729, 200, 2, 2, 0.1,
                "USDT", Map.of(), "BPS_OF_NOTIONAL", TEN,
                "UTC", "UTC_00", "FUTURES"
        );
        assertEquals("MULTI_SYMBOL_FAMILY", plan.universeScope());
        assertEquals(AlphaReplay.FeeModel.BPS_OF_NOTIONAL, plan.resolvedFeeModel());

        // Reject empty, duplicate, or invalid symbol formats
        assertThrows(IllegalArgumentException.class, () -> new AlphaReplay.Plan(
                List.of(), "v1", 24, 0, 5000, 300_000, ONE, 1.5, null,
                1, 100, 2, 2, 0.1, "USD", Map.of(), "PER_LOT", ZERO, "UTC", "UTC_00", "SPOT"));
        assertThrows(IllegalArgumentException.class, () -> new AlphaReplay.Plan(
                List.of("A"), "v1", 24, 0, 5000, 300_000, ONE, 1.5, null,
                1, 100, 2, 2, 0.1, "USD", Map.of(), "PER_LOT", ZERO, "UTC", "UTC_00", "SPOT"));
        assertThrows(IllegalArgumentException.class, () -> new AlphaReplay.Plan(
                List.of("BAD SYMBOL"), "v1", 24, 0, 5000, 300_000, ONE, 1.5, null,
                1, 100, 2, 2, 0.1, "USD", Map.of(), "PER_LOT", ZERO, "UTC", "UTC_00", "SPOT"));

        // BTCUSDT long: entry=50000, exit=50500, qty=1, mult=1, fx=1, slip=0, feeBps=10
        // commission = (50000 + 50500) * 10 / 10000 = 100.50; net = 500 - 100.50 = 399.50
        var btcLong = AlphaSettlement.settle("btc-l", "FIXED", "ZERO", 1,
                valueOf(50000), valueOf(50500), ONE, ONE, ONE, ONE, ZERO,
                AlphaReplay.FeeModel.BPS_OF_NOTIONAL, TEN, "USDT");
        assertEquals("linear-bps-v1", btcLong.cost_version());
        assertEquals("USDT", btcLong.account_ccy());
        assertEquals("100.500000000000000000", btcLong.commission());
        assertEquals("399.50", btcLong.net());

        // BTCUSDT short: entry=50000, exit=49500, commission = (50000 + 49500) * 10 / 10000 = 99.50; net = 400.50
        var btcShort = AlphaSettlement.settle("btc-s", "FIXED", "ZERO", -1,
                valueOf(50000), valueOf(49500), ONE, ONE, ONE, ONE, ZERO,
                AlphaReplay.FeeModel.BPS_OF_NOTIONAL, TEN, "USDT");
        assertEquals("99.500000000000000000", btcShort.commission());
        assertEquals("400.50", btcShort.net());

        // AU2606 with slippage + FX: qty=2, mult=10, entry=600, exit=610, fx=0.14, slip=0.5, feeBps=5
        // gross = 28.00, slip = 2.80, commission = (1680 + 1708) * 5 / 10000 = 1.694, net = 23.506 -> 23.51
        var auLong = AlphaSettlement.settle("au-l", "FIXED", "NORMAL", 1,
                valueOf(600), valueOf(610), TWO, TEN, valueOf(0.14), valueOf(0.14), valueOf(0.5),
                AlphaReplay.FeeModel.BPS_OF_NOTIONAL, valueOf(5), "USD");
        assertEquals("1.694000000000000000", auLong.commission());
        assertEquals("23.51", auLong.net());
    }

    @Test
    void nonUsdQuoteCurrencyWithoutFxPairsIsRejectedWithMissingFx(@TempDir Path tmp) throws Exception {
        InstrumentSpec gbpjpy = InstrumentRegistry.builtInDefaults().require("GBPJPY");
        writeQuote(tmp.resolve("GBPJPY.bin"), 1000L, 193.0, 193.02);
        Files.writeString(tmp.resolve("GBPJPY.features.json"), "[]");

        var missingMapPlan = new AlphaReplay.Plan(
                List.of("GBPJPY"), "v1", 24, 250, 5000, 300_000,
                ONE, 1.5, null, 1729, 200, 2, 2, 0.1,
                "USD", Map.of(), "PER_LOT", ZERO, "US_DST_EET", "NY_17_V2", "SPOT"
        );
        var ex1 = assertThrows(IllegalArgumentException.class,
                () -> AlphaSettlement.run(missingMapPlan, Map.of("GBPJPY", gbpjpy), tmp));
        assertTrue(ex1.getMessage().contains("MISSING_FX"), ex1.getMessage());

        InstrumentSpec usdjpy = InstrumentRegistry.builtInDefaults().require("USDJPY");
        var missingBinPlan = new AlphaReplay.Plan(
                List.of("GBPJPY"), "v1", 24, 250, 5000, 300_000,
                ONE, 1.5, null, 1729, 200, 2, 2, 0.1,
                "USD", Map.of("JPY", "USDJPY"), "PER_LOT", ZERO, "US_DST_EET", "NY_17_V2", "SPOT"
        );
        var ex2 = assertThrows(IllegalArgumentException.class,
                () -> AlphaSettlement.run(missingBinPlan, Map.of("GBPJPY", gbpjpy, "USDJPY", usdjpy), tmp));
        assertTrue(ex2.getMessage().contains("MISSING_FX"), ex2.getMessage());
    }

    @Test
    void directAndInvertedFxConversionMatchesSpecOrientation(@TempDir Path tmp) throws Exception {
        Path jpyFile = tmp.resolve("USDJPY.bin");
        Path gbpFile = tmp.resolve("GBPUSD.bin");
        writeQuote(jpyFile, 1000L, 149.0, 151.0); // mid = 150.0 -> 1/150
        writeQuote(gbpFile, 1000L, 1.24, 1.26);   // mid = 1.25 -> 1.25

        var usdjpy = InstrumentRegistry.builtInDefaults().require("USDJPY");
        var gbpusd = InstrumentRegistry.builtInDefaults().require("GBPUSD");
        try (var arena = Arena.ofConfined()) {
            var qJpy = AlphaSettlement.Quotes.read(jpyFile, arena);
            var qGbp = AlphaSettlement.Quotes.read(gbpFile, arena);
            assertEquals(ONE, qJpy.convertToAccount(null, "USD", "USD", 1000L, 10L));
            assertEquals(ONE.divide(valueOf(150.0), 18, java.math.RoundingMode.HALF_EVEN),
                    qJpy.convertToAccount(usdjpy, "JPY", "USD", 1000L, 10L));
            assertEquals(new BigDecimal("1.250000000000000000"),
                    qGbp.convertToAccount(gbpusd, "GBP", "USD", 1000L, 10L));
        }
    }

    @Test
    void declarativeMarketRulesSupportCryptoAndMultiAssetTypes() {
        var proof = AlphaReplay.JSON.createObjectNode();
        proof.put("venue", "BINANCE").put("source", "SPOT_FEED").put("symbol", "BTCUSDT")
                .put("kind", "ORIGINAL_BID_ASK").put("license", "demo")
                .put("start_ms", 1).put("end_ms", 100).put("holdout_start_ms", 100)
                .put("clock", "UTC").put("calendar", "UTC_00").put("instrument_type", "PERP")
                .put("split", "TRAIN").put("sha256", "raw").put("spec_sha256", "spec");

        var partition = ResearchPartition.training(proof, "BTCUSDT", "raw", "spec");
        assertEquals("UTC", partition.clock());
        assertEquals("UTC_00", partition.calendar());
        assertEquals("PERP", partition.instrumentType());

        var cryptoSpec = new InstrumentSpec("BTCUSDT", AssetClass.FX_MAJOR, InstrumentProfile.HIGH_BETA_CROSS,
                "BTC", "USDT", List.of(), 0.01, 1.0, 1.0, 0.0, 5.0, 0.5, 1.0);
        assertEquals("PERP", partition.bind(cryptoSpec).key().contract());

        for (String type : List.of("SPOT", "FUTURES", "EQUITY", "ETF", "PERP")) {
            var p = proof.deepCopy().put("instrument_type", type);
            assertEquals(type, ResearchPartition.training(p, "BTCUSDT", "raw", "spec").instrumentType());
        }

        assertThrows(IllegalArgumentException.class,
                () -> ResearchPartition.training(proof.deepCopy().put("clock", "UNKNOWN_CLK"), "BTCUSDT", "raw", "spec"));
        assertThrows(IllegalArgumentException.class,
                () -> ResearchPartition.training(proof.deepCopy().put("calendar", "UNKNOWN_CAL"), "BTCUSDT", "raw", "spec"));
        assertThrows(IllegalArgumentException.class,
                () -> ResearchPartition.training(proof.deepCopy().put("instrument_type", "OPTION"), "BTCUSDT", "raw", "spec"));
    }

    @Test
    void trainPartitionCausalWarmupLoadsAndRejectsFutureBars(@TempDir Path tmp) throws Exception {
        Path cfg = fixturesConfigDir();
        Path train = tmp.resolve("train");
        Path warmup = train.resolve("warmup");
        Files.createDirectories(warmup);

        // Partition window: [2026-01-05T02:00:00Z, 2026-01-05T04:00:00Z) in UTC clock
        long startMs = java.time.Instant.parse("2026-01-05T02:00:00Z").toEpochMilli();
        long endMs = java.time.Instant.parse("2026-01-05T04:00:00Z").toEpochMilli();
        Path csv = train.resolve("XAUUSD.csv");
        StringBuilder ticks = new StringBuilder("<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n");
        var base = java.time.Instant.ofEpochMilli(startMs);
        for (int i = 0; i < 600; i++) {
            var ts = base.plusSeconds(i * 10L);
            var dt = java.time.LocalDateTime.ofInstant(ts, java.time.ZoneOffset.UTC);
            double bid = 2650.0 + (i % 15) * 0.15;
            ticks.append(String.format(java.util.Locale.ROOT,
                    "%04d.%02d.%02d\t%02d:%02d:%02d.000\t%.2f\t%.2f\t\t0\n",
                    dt.getYear(), dt.getMonthValue(), dt.getDayOfMonth(),
                    dt.getHour(), dt.getMinute(), dt.getSecond(), bid, bid + 0.20));
        }
        Files.writeString(csv, ticks.toString());

        Path planPath = tmp.resolve("utc-xau-plan.yaml");
        Files.writeString(planPath, """
                symbols: [XAUUSD]
                version: xauusd-warmup-test-v1
                hours: 2
                delayMs: 250
                maxAgeMs: 5000
                gapMs: 300000
                quantity: 1
                barrierAtr: 1.5
                accountCurrency: USD
                feeModel: PER_LOT
                clock: UTC
                calendar: NY_17_V2
                instrumentType: SPOT
                seed: 1729
                draws: 200
                minimumBlocks: 2
                minimumGroup: 2
                minimumCoverage: 0.1
                """);

        var proof = AlphaReplay.JSON.createObjectNode();
        proof.put("venue", "TEST_BROKER").put("source", "TEST_FEED").put("symbol", "XAUUSD")
                .put("kind", "ORIGINAL_BID_ASK").put("license", "test-only")
                .put("start_ms", startMs).put("end_ms", endMs).put("holdout_start_ms", endMs)
                .put("clock", "UTC").put("calendar", "NY_17_V2").put("instrument_type", "SPOT")
                .put("split", "TRAIN")
                .put("sha256", AlphaReplay.hash(csv))
                .put("spec_sha256", AlphaReplay.hash(cfg.resolve("instruments.yaml")));
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path registrarKey = Files.write(tmp.resolve("registrar.der"), keys.getPublic().getEncoded());

        // 25 strictly causal H1 warmup bars closing <= 2026-01-05T02:00:00Z
        Path h1Warmup = warmup.resolve("XAUUSD_H1.csv");
        StringBuilder h1 = new StringBuilder("DATE,TIME,OPEN,HIGH,LOW,CLOSE,TICKVOL\n");
        var firstBarOpen = base.minus(25, java.time.temporal.ChronoUnit.HOURS);
        for (int i = 0; i < 25; i++) {
            var barOpen = firstBarOpen.plus(i, java.time.temporal.ChronoUnit.HOURS);
            var dt = java.time.LocalDateTime.ofInstant(barOpen, java.time.ZoneOffset.UTC);
            double px = 2640.0 + i * 0.4;
            h1.append(String.format(java.util.Locale.ROOT,
                    "%04d.%02d.%02d,%02d:%02d:%02d,%.2f,%.2f,%.2f,%.2f,150\n",
                    dt.getYear(), dt.getMonthValue(), dt.getDayOfMonth(),
                    dt.getHour(), dt.getMinute(), dt.getSecond(), px, px + 1.5, px - 1.2, px + 0.3));
        }
        Files.writeString(h1Warmup, h1.toString());
        proof.put("instrument_type", "CFD").put("broker_symbol", "XAUUSD.s");
        proof.putObject("warmup_sha256").put("H1", AlphaReplay.hash(h1Warmup));
        signXauusdProof(train, proof, keys);

        Path replayOut = tmp.resolve("replayOut");
        Path wideOut = tmp.resolve("wideOut");
        AlphaReplay.run(new String[]{"--plan", planPath.toString(), cfg.toString(), replayOut.toString(), train.toString()},
                registrarKey.toString());
        BaseTableExporter.run(new String[]{"--plan", planPath.toString(), cfg.toString(), wideOut.toString(), train.toString()},
                registrarKey.toString());

        Path microOut = tmp.resolve("microOut");
        MicroTableExporter.run(new String[]{"--plan", planPath.toString(), cfg.toString(), microOut.toString(),
                train.toString()}, registrarKey.toString());
        var replayManifest = AlphaReplay.JSON.readTree(replayOut.resolve("manifest.json").toFile());
        var wideManifest = AlphaReplay.JSON.readTree(wideOut.resolve("wide_manifest.json").toFile());
        var microManifest = AlphaReplay.JSON.readTree(microOut.resolve("micro_manifest.json").toFile());
        assertEquals(startMs, microManifest.path("training_window").path("start_ms").asLong());
        assertEquals(endMs, microManifest.path("training_window").path("end_ms").asLong());
        assertEquals("UNCALIBRATED", microManifest.path("execution_cost_evidence").path("status").asText());
        for (var manifest : List.of(replayManifest, wideManifest, microManifest)) {
            var source = manifest.path("sources").path("XAUUSD_proof");
            assertEquals("CFD", source.path("instrumentType").asText());
            assertEquals("XAUUSD.s", source.path("brokerSymbol").asText());
        }
        String expectedWarmupHash = AlphaReplay.hash(h1Warmup);
        assertEquals(expectedWarmupHash, replayManifest.path("config").path("warmup/XAUUSD_H1.csv").asText());
        assertEquals(expectedWarmupHash, wideManifest.path("config").path("warmup/XAUUSD_H1.csv").asText());
        assertEquals(expectedWarmupHash, microManifest.path("config").path("warmup/XAUUSD_H1.csv").asText());
        assertEquals("TRAIN", replayManifest.path("classification").asText());
        assertEquals("TRAIN", wideManifest.path("classification").asText());

        var calPath = tmp.resolve("measured-cost.json");
        var calibration = AlphaReplay.JSON.createObjectNode()
                .put("schema", 1).put("kind", "BROKER_SLIPPAGE")
                .put("symbol", "XAUUSD").put("broker_symbol", "XAUUSD.s")
                .put("venue", "TEST_BROKER").put("quote_source", "TEST_FEED")
                .put("instrument_type", "CFD").put("time_basis", "UTC")
                .put("spec_sha256", AlphaReplay.hash(cfg.resolve("instruments.yaml")))
                .put("plan_sha256", AlphaReplay.hash(planPath)).put("execution_evidence_sha256", "a".repeat(64))
                .put("sample_start_ms", startMs - 7_200_000).put("sample_end_ms", startMs)
                .put("coverage_start_ms", startMs).put("coverage_end_ms", endMs);
        var sessions = calibration.putObject("sessions");
        sessions.putObject("ASIA").put("source", "EMPIRICAL").put("samples", 10)
                .put("normal_pips", 0.3).put("stress_pips", 0.8);
        AlphaReplay.JSON.writeValue(calPath.toFile(), calibration);
        String costPin = AlphaReplay.hash(calPath);
        Path pinnedOut = tmp.resolve("pinnedCost");
        runPinnedMicro(planPath, cfg, train, registrarKey, calPath, pinnedOut, costPin);
        var cost = AlphaReplay.JSON.readTree(pinnedOut.resolve("micro_manifest.json").toFile()).path("execution_cost_evidence");
        assertEquals("PINNED_SCOPE_MATCHED", cost.path("status").asText());
        assertEquals("SLIPPAGE_ONLY_NO_BROKER_ATTESTATION", cost.path("evidence_scope").asText());
        assertEquals(costPin, cost.path("slippage_calibration_sha256").asText());
        assertEquals("ASIA", cost.path("used_sessions").path(0).asText());

        Path tamperedCostOut = tmp.resolve("tampered-cost");
        AlphaReplay.JSON.writeValue(calPath.toFile(), calibration.deepCopy().put("broker_symbol", "WRONG"));
        var badPin = assertThrows(IllegalArgumentException.class,
                () -> runPinnedMicro(planPath, cfg, train, registrarKey, calPath, tamperedCostOut, costPin));
        assertTrue(badPin.getMessage().contains("SHA-256"));
        var wrongInstrument = assertThrows(IllegalArgumentException.class,
                () -> runPinnedMicro(planPath, cfg, train, registrarKey, calPath, tamperedCostOut, AlphaReplay.hash(calPath)));
        assertTrue(wrongInstrument.getMessage().contains("identity"));
        assertFalse(Files.exists(tamperedCostOut.resolve("micro_manifest.json")));

        Path futureCostOut = tmp.resolve("future-cost");
        AlphaReplay.JSON.writeValue(calPath.toFile(), calibration.deepCopy().put("sample_end_ms", startMs + 1000)
                .put("coverage_start_ms", startMs + 1000));
        var futureCost = assertThrows(IllegalArgumentException.class,
                () -> runPinnedMicro(planPath, cfg, train, registrarKey, calPath, futureCostOut, AlphaReplay.hash(calPath)));
        assertTrue(futureCost.getMessage().contains("TRAIN UTC window"));
        assertFalse(Files.exists(futureCostOut.resolve("micro_manifest.json")));

        Path fallbackCostOut = tmp.resolve("fallback-cost");
        var missingSession = calibration.deepCopy();
        missingSession.putObject("sessions").putObject("LONDON").put("source", "EMPIRICAL").put("samples", 10)
                .put("normal_pips", 0.3).put("stress_pips", 0.8);
        AlphaReplay.JSON.writeValue(calPath.toFile(), missingSession);
        var absentAsia = assertThrows(IllegalArgumentException.class,
                () -> runPinnedMicro(planPath, cfg, train, registrarKey, calPath, fallbackCostOut, AlphaReplay.hash(calPath)));
        assertTrue(absentAsia.getMessage().contains("ASIA"));
        assertFalse(Files.exists(fallbackCostOut.resolve("micro_manifest.json")));

        Path globalCostOut = tmp.resolve("global-cost");
        var global = calibration.deepCopy();
        global.putObject("sessions").putObject("ASIA").put("source", "GLOBAL_FALLBACK").put("samples", 10)
                .put("normal_pips", 0.3).put("stress_pips", 0.8);
        AlphaReplay.JSON.writeValue(calPath.toFile(), global);
        var globalFallback = assertThrows(IllegalArgumentException.class,
                () -> runPinnedMicro(planPath, cfg, train, registrarKey, calPath, globalCostOut, AlphaReplay.hash(calPath)));
        assertTrue(globalFallback.getMessage().contains("not fallback"));

        // Deliberately change only a past bar; unchanged signed ticks cannot vouch for it.
        Files.writeString(h1Warmup, h1.toString().replace("2640.00", "2640.01"));
        var replayTamper = assertThrows(IllegalArgumentException.class, () ->
                AlphaReplay.run(new String[]{"--plan", planPath.toString(), cfg.toString(),
                        tmp.resolve("replayTamper").toString(), train.toString()}, registrarKey.toString()));
        assertTrue(replayTamper.getMessage().contains("signed digest"));
        var wideTamper = assertThrows(IllegalArgumentException.class, () ->
                BaseTableExporter.run(new String[]{"--plan", planPath.toString(), cfg.toString(),
                        tmp.resolve("wideTamper").toString(), train.toString()}, registrarKey.toString()));
        assertTrue(wideTamper.getMessage().contains("signed digest"));
        var microTamper = assertThrows(IllegalArgumentException.class, () ->
                MicroTableExporter.run(new String[]{"--plan", planPath.toString(), cfg.toString(),
                        tmp.resolve("microTamper").toString(), train.toString()}, registrarKey.toString()));
        assertTrue(microTamper.getMessage().contains("signed digest"));

        // A valid registrar signature still cannot authorize a bar closing after the TRAIN start.
        Files.writeString(h1Warmup, h1 + "2026.01.05,02:00:00,2650.00,2652.00,2649.00,2651.00,100\n");
        proof.putObject("warmup_sha256").put("H1", AlphaReplay.hash(h1Warmup));
        signXauusdProof(train, proof, keys);
        var ex = assertThrows(IllegalArgumentException.class, () ->
                AlphaReplay.run(new String[]{"--plan", planPath.toString(), cfg.toString(),
                        tmp.resolve("replayReject").toString(), train.toString()}, registrarKey.toString()));
        assertTrue(ex.getMessage().contains("Causal warmup violation"), ex.getMessage());
    }

    private static void runPinnedMicro(Path plan, Path cfg, Path train, Path key, Path calibration, Path out, String pin)
            throws Exception {
        MicroTableExporter.run(new String[]{"--plan", plan.toString(), "--require-pinned-costs", "--slippage-calibration",
                calibration.toString(), cfg.toString(), out.toString(), train.toString()}, key.toString(), pin);
    }

    private static void signXauusdProof(Path train, com.fasterxml.jackson.databind.node.ObjectNode proof,
                                        java.security.KeyPair keys) throws Exception {
        byte[] proofBytes = AlphaReplay.JSON.writeValueAsBytes(proof);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate());
        signer.update(TrainingTickAdmission.SIGNATURE_DOMAIN);
        signer.update(proofBytes);
        Files.write(train.resolve("XAUUSD.json"), proofBytes);
        Files.write(train.resolve("XAUUSD.json.sig"), signer.sign());
    }

    @Test
    void realXauusdPilotTemplateDeserializesAndValidatesCleanly() throws Exception {
        Path realPlan = null;
        for (Path candidate : List.of(
                Path.of("../../config/xauusd-pilot-real.yaml"),
                Path.of("config/xauusd-pilot-real.yaml"))) {
            if (Files.isRegularFile(candidate)) {
                realPlan = candidate.toAbsolutePath().normalize();
                break;
            }
        }
        if (realPlan == null) {
            return; // Container build context only copies alpharsix/test-fixtures/config
        }
        var plan = com.quant.alpharsix.ai.util.JsonYamlMappers.yaml()
                .readValue(realPlan.toFile(), AlphaReplay.Plan.class);
        assertEquals(List.of("XAUUSD"), plan.symbols());
        assertEquals("SINGLE_INSTRUMENT_PILOT", plan.universeScope());
        assertEquals("USD", plan.accountCurrency());
        assertEquals("US_DST_EET", plan.clock());
        assertEquals("NY_17_V2", plan.calendar());
        assertFalse(plan.requireExplicitFinancing());
        assertEquals(0, plan.financingLongPerLotPerDayUsd().compareTo(ZERO));
        assertEquals(0, plan.financingShortPerLotPerDayUsd().compareTo(ZERO));
        assertEquals(java.time.DayOfWeek.WEDNESDAY, plan.resolvedTripleDay());
        assertFalse(plan.marketClosures().isEmpty());
        assertFalse(plan.hasExplicitTaxesOrFinancing());
    }

    private static void writeQuote(Path file, long ts, double bid, double ask) throws Exception {
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeLong(ts);
            out.writeDouble(bid);
            out.writeDouble(ask);
        }
    }
}
