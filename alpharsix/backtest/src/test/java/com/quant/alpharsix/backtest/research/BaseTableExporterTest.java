package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class BaseTableExporterTest {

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
    void baseFeatureSamplerMaintainsExactPrefixInvariance() {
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
        var prefixOfFull = fullRun.rows().stream()
                .filter(r -> r.decision_seq() <= 25_000)
                .toList();
        assertEquals(shortRun.rows(), prefixOfFull, "BaseFeatureSampler must be bit-for-bit prefix invariant");
    }

    @Test
    void xauusdWideTableReconcilesZeroDiffWithAlphaReplay(@TempDir Path tmp) throws Exception {
        Path cfg = fixturesConfigDir();
        Path replayOut = tmp.resolve("replay");
        Path wideA = tmp.resolve("wideA");
        Path wideB = tmp.resolve("wideB");

        AlphaReplay.main(new String[]{"--plan", "xauusd-pilot.yaml", cfg.toString(), replayOut.toString()});
        BaseTableExporter.main(new String[]{"--plan", "xauusd-pilot.yaml", cfg.toString(), wideA.toString()});
        BaseTableExporter.main(new String[]{cfg.toString(), wideB.toString(), "--plan=xauusd-pilot.yaml"});

        // Byte-identical reproducibility across two runs
        for (String name : List.of("base_features.jsonl", "base_labels.jsonl", "wide_manifest.json")) {
            assertEquals(AlphaReplay.hash(wideA.resolve(name)), AlphaReplay.hash(wideB.resolve(name)),
                    "Byte mismatch on " + name);
        }

        var manifest = AlphaReplay.JSON.readTree(wideA.resolve("wide_manifest.json").toFile());
        assertEquals("WIDE_BASE_TABLES", manifest.path("kind").asText());
        assertEquals("SINGLE_INSTRUMENT_PILOT", manifest.path("universe_scope").asText());
        assertEquals(4, manifest.path("horizons").size());
        long featCount = manifest.path("feature_rows").asLong();
        long lblCount = manifest.path("label_rows").asLong();
        assertTrue(featCount > 100, "Should emit every closed M5 bar, got " + featCount);
        assertEquals(featCount * 8L, lblCount, "4 horizons x 2 directions per M5 bar");

        // Index AlphaReplay features, labels, and ledger for exact zero-diff reconciliation
        Map<String, JsonNode> replayFeatures = new HashMap<>();
        for (JsonNode f : AlphaReplay.JSON.readTree(replayOut.resolve("XAUUSD.features.json").toFile())) {
            replayFeatures.put(f.path("sample_id").asText(), f);
        }
        Map<String, JsonNode> replayFixedLabels = new HashMap<>();
        for (JsonNode l : AlphaReplay.JSON.readTree(replayOut.resolve("labels.json").toFile())) {
            if ("FIXED".equals(l.path("method").asText())) {
                replayFixedLabels.put(l.path("sample_id").asText(), l);
            }
        }
        Map<String, Map<String, Double>> replayFixedBps = new HashMap<>();
        for (JsonNode c : AlphaReplay.JSON.readTree(replayOut.resolve("ledger.json").toFile())) {
            if ("FIXED".equals(c.path("method").asText())) {
                String sid = c.path("sample_id").asText();
                String scen = c.path("scenario").asText();
                double bps = new BigDecimal(c.path("net_return").asText()).movePointRight(4).doubleValue();
                replayFixedBps.computeIfAbsent(sid, k -> new HashMap<>()).put(scen, bps);
            }
        }

        // Load wide features & wide M5x3 labels
        Map<String, JsonNode> wideHvtRows = new HashMap<>();
        for (String line : Files.readAllLines(wideA.resolve("base_features.jsonl"))) {
            JsonNode row = AlphaReplay.JSON.readTree(line);
            if (row.path("is_first_hvt_entry").asBoolean()) {
                wideHvtRows.put(row.path("row_id").asText(), row);
            }
        }
        assertEquals(replayFeatures.size(), wideHvtRows.size(), "Exact HVT event count match");

        Map<String, JsonNode> wideM5x3Labels = new HashMap<>();
        for (String line : Files.readAllLines(wideA.resolve("base_labels.jsonl"))) {
            JsonNode lbl = AlphaReplay.JSON.readTree(line);
            if ("M5x3".equals(lbl.path("horizon").asText())) {
                wideM5x3Labels.put(lbl.path("row_id").asText() + "|" + lbl.path("direction").asInt(), lbl);
            }
        }

        int reconciledOk = 0;
        for (var entry : replayFeatures.entrySet()) {
            String sid = entry.getKey();
            JsonNode rf = entry.getValue();
            JsonNode wf = wideHvtRows.get(sid);
            assertNotNull(wf, "Missing HVT row in wide table: " + sid);
            assertEquals(rf.path("close").asDouble(), wf.path("close").asDouble(), 1e-12);
            assertEquals(rf.path("atr").asDouble(), wf.path("m5_atr").asDouble(), 1e-12);
            assertEquals(rf.path("vwap").asDouble(), wf.path("vwap").asDouble(), 1e-12);
            assertEquals(rf.path("factor_mtf").asInt(), wf.path("factor_mtf").asInt());
            assertEquals(rf.path("factor_rev").asDouble(), wf.path("factor_rev").asDouble(), 1e-12);
            assertEquals(rf.path("reason_code").asText(), wf.path("alpha001_reason_code").asText());

            JsonNode rl = replayFixedLabels.get(sid);
            if ("OK".equals(rl.path("status").asText())) {
                int dir = rf.path("direction").asInt();
                JsonNode wl = wideM5x3Labels.get(sid + "|" + dir);
                assertNotNull(wl);
                assertEquals("OK", wl.path("status").asText());
                assertEquals(rl.path("entry_ms").asLong(), wl.path("entry_ms").asLong());
                assertEquals(rl.path("exit_ms").asLong(), wl.path("exit_ms").asLong());
                assertEquals(rl.path("forward_return").asDouble(), wl.path("forward_return").asDouble(), 1e-10);
                assertEquals(rl.path("mfe_atr").asDouble(), wl.path("mfe_atr").asDouble(), 1e-10);
                assertEquals(rl.path("mae_atr").asDouble(), wl.path("mae_atr").asDouble(), 1e-10);
                var bpsMap = replayFixedBps.get(sid);
                assertEquals(bpsMap.get("ZERO"), wl.path("zero_bps").asDouble(), 1e-10);
                assertEquals(bpsMap.get("NORMAL"), wl.path("normal_bps").asDouble(), 1e-10);
                assertEquals(bpsMap.get("STRESS"), wl.path("stress_bps").asDouble(), 1e-10);
                reconciledOk++;
            }
        }
        assertTrue(reconciledOk > 0, "Must reconcile > 0 OK HVT samples");
    }

    private static BaseFeatureSampler newSampler(InstrumentSpec spec) {
        var sampler = new BaseFeatureSampler(
                new DefaultMultiTimeframeEngine(spec, AlpharsixEngineConfig.defaults()),
                new StreamingIndicatorEngine(spec, IndicatorConfig.defaults(), List.of(), TradingSession.NY_17_V2),
                "wide-test", "raw|spec", "feed", 5000);
        SyntheticTickFeed.generateWarmupBars(spec).forEach(sampler::seed);
        return sampler;
    }
}
