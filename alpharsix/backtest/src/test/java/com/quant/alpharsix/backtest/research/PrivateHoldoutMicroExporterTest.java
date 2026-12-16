package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PrivateHoldoutMicroExporterTest {
    private static final long START = Instant.parse("2026-01-05T02:00:00Z").toEpochMilli();
    private static final long END = START + 3_600_000L;
    private static final String STRATEGY = System.getProperty("alpha.privateFixtureStrategySha", "a".repeat(64));

    @Test
    void nativeShapeFixtureProducesOnlySyntheticPrivateJsonlAndRejectsTampering(@TempDir Path tmp) throws Exception {
        assumeTrue(Files.getFileStore(tmp).supportsFileAttributeView("posix"));
        Path cfg = Path.of("../test-fixtures/config").toRealPath();
        Path input = Files.createDirectory(tmp.resolve("raw"));
        Path root = Files.createDirectory(tmp.resolve("private"), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        Path plan = Files.writeString(tmp.resolve("plan.yaml"),
                Files.readString(cfg.resolve("xauusd-pilot.yaml")).replace("clock: US_DST_EET", "clock: UTC"));
        Path quotes = input.resolve("XAUUSD.csv");
        writeFixture(ingress(START, 600), quotes);
        Path cost = tmp.resolve("cost.json");
        var costDoc = AlphaReplay.JSON.createObjectNode().put("schema", 1).put("kind", "BROKER_SLIPPAGE")
                .put("symbol", "XAUUSD").put("broker_symbol", "XAUUSD.s").put("venue", "MOCK")
                .put("quote_source", "TEST").put("instrument_type", "CFD").put("time_basis", "UTC")
                .put("spec_sha256", AlphaReplay.hash(cfg.resolve("instruments.yaml")))
                .put("plan_sha256", AlphaReplay.hash(plan)).put("execution_evidence_sha256", "b".repeat(64))
                .put("sample_start_ms", START - 7_200_000).put("sample_end_ms", START)
                .put("coverage_start_ms", START).put("coverage_end_ms", END);
        costDoc.putObject("sessions").putObject("ASIA").put("source", "EMPIRICAL").put("samples", 8)
                .put("normal_pips", 0.25).put("stress_pips", 0.75);
        AlphaReplay.JSON.writeValue(cost.toFile(), costDoc);

        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path publicKey = Files.write(tmp.resolve("custodian.der"), key.getPublic().getEncoded());
        var receipt = AlphaReplay.JSON.createObjectNode().put("schema", 1).put("kind", "SYNTHETIC_TEST_TICKS")
                .put("split", "SYNTHETIC").put("origin", "TEST_FIXTURE").put("symbol", "XAUUSD")
                .put("broker_symbol", "XAUUSD.s").put("venue", "MOCK").put("source", "TEST")
                .put("license", "synthetic test only").put("clock", "UTC").put("calendar", "NY_17_V2")
                .put("instrument_type", "CFD").put("start_ms", START).put("end_ms", END)
                .put("development_end_ms", START - 1).put("sha256", AlphaReplay.hash(quotes))
                .put("spec_sha256", AlphaReplay.hash(cfg.resolve("instruments.yaml")))
                .put("plan_sha256", AlphaReplay.hash(plan)).put("engine_sha256", AlphaReplay.hash(cfg.resolve("alpharsix-engine-default.yaml")))
                .put("cost_sha256", AlphaReplay.hash(cost)).put("frozen_strategy_sha256", STRATEGY);
        sign(input, receipt, key);
        var env = new HashMap<>(Map.of(
                "ALPHARSIX_PRIVATE_HOLDOUT_EXPORT_ENABLED", "true",
                "ALPHARSIX_PRIVATE_HOLDOUT_ROOT", root.toString(),
                "ALPHARSIX_HOLDOUT_CUSTODIAN_PUBLIC_KEY", publicKey.toString(),
                "ALPHARSIX_HOLDOUT_CUSTODIAN_KEY_SHA256", AlphaReplay.hash(publicKey),
                "ALPHARSIX_HOLDOUT_TRAIN_KEY_SHA256", "d".repeat(64),
                "ALPHARSIX_HOLDOUT_FROZEN_STRATEGY_SHA256", STRATEGY,
                BrokerCostAdmission.PIN_SETTING, AlphaReplay.hash(cost)));
        String[] args = {cfg.toString(), plan.toString(), cost.toString(), input.toString(), "java-synthetic"};

        assertThrows(IllegalArgumentException.class, () -> PrivateHoldoutMicroExporter.run(args, Map.of(), true));
        assertThrows(IllegalArgumentException.class, () -> PrivateHoldoutMicroExporter.run(args, env, false));
        assertThrows(IllegalArgumentException.class, () -> PrivateHoldoutTickAdmission.stage(
                input, root, publicKey, AlphaReplay.hash(publicKey), "d".repeat(64), STRATEGY, false));
        var wrongKey = new HashMap<>(env);
        wrongKey.put("ALPHARSIX_HOLDOUT_TRAIN_KEY_SHA256", AlphaReplay.hash(publicKey));
        assertThrows(IllegalArgumentException.class, () -> PrivateHoldoutMicroExporter.run(args, wrongKey, true));
        var wrongStrategy = new HashMap<>(env);
        wrongStrategy.put("ALPHARSIX_HOLDOUT_FROZEN_STRATEGY_SHA256", "f".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> PrivateHoldoutMicroExporter.run(args, wrongStrategy, true));

        PrivateHoldoutMicroExporter.run(args, env, true);
        Path out = root.resolve(args[4]);
        var manifest = AlphaReplay.JSON.readTree(out.resolve("micro_manifest.json").toFile());
        assertEquals("PRIVATE_HOLDOUT_MICRO_WIDE_TABLES", manifest.path("kind").asText());
        assertEquals("SYNTHETIC", manifest.path("classification").asText());
        assertEquals(STRATEGY, manifest.path("frozen_strategy_sha256").asText());
        assertEquals(AlphaReplay.hash(input.resolve("XAUUSD.holdout.json")),
                manifest.path("holdout_registration_sha256").asText());
        assertEquals(START, manifest.path("holdout_window").path("start_ms").asLong());
        assertEquals(END, manifest.path("holdout_window").path("end_ms").asLong());
        assertFalse(manifest.has("training_window"));
        assertEquals("PINNED_SCOPE_MATCHED", manifest.path("execution_cost_evidence").path("status").asText());
        assertTrue(manifest.path("feature_rows").asLong() > 0);
        assertTrue(manifest.path("label_rows").asLong() > 0);
        retainFixture(out);

        args[4] = "tampered";
        Files.writeString(quotes, ingress(START, 599));
        assertThrows(IllegalArgumentException.class, () -> PrivateHoldoutMicroExporter.run(args, env, true));
        args[4] = "missing-side";
        Files.writeString(quotes, ingress(START, 600).replaceFirst("2650\\.00\\t2650\\.20", "\t2650.20"));
        sign(input, receipt.deepCopy().put("sha256", AlphaReplay.hash(quotes)), key);
        var missing = assertThrows(java.io.IOException.class, () -> PrivateHoldoutMicroExporter.run(args, env, true));
        assertTrue(missing.getMessage().contains("original two-sided quotes"));
        assertFalse(Files.exists(root.resolve(args[4])));
        try (var files = Files.list(root)) {
            assertEquals(List.of("java-synthetic"), files.map(p -> p.getFileName().toString()).toList());
        }
    }

    private static String ingress(long start, int count) {
        var time = DateTimeFormatter.ofPattern("yyyy.MM.dd\tHH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC);
        StringBuilder lines = new StringBuilder("<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n");
        for (int i = 0; i < count; i++) {
            double price = 2650.0 + i % 37 * 0.04;
            lines.append(String.format(Locale.ROOT, "%s.000\t%.2f\t%.2f\t\t0%n",
                    time.format(Instant.ofEpochMilli(start + i * 6_000L)), price, price + 0.20));
        }
        return lines.toString();
    }

    private static void writeFixture(String fixture, Path output) throws Exception {
        Files.writeString(output, fixture);
    }

    private static void sign(Path input, ObjectNode receipt, KeyPair key) throws Exception {
        byte[] bytes = AlphaReplay.JSON.writeValueAsBytes(receipt);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(PrivateHoldoutTickAdmission.TEST_DOMAIN);
        signer.update(bytes);
        Files.write(input.resolve("XAUUSD.holdout.json"), bytes);
        Files.write(input.resolve("XAUUSD.holdout.json.sig"), signer.sign());
    }

    private static void retainFixture(Path out) throws Exception {
        String dir = System.getProperty("alpha.privateFixtureParent");
        if (dir == null) return;
        Path parent = Path.of(dir);
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(parent).equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IllegalArgumentException("Fixture retention requires a dedicated 0700 directory");
        }
        Path target = parent.resolve("java-synthetic");
        PrivateHoldoutMicroExporter.createPrivateOutput(target);
        for (String name : List.of("micro_manifest.json", "micro_features.jsonl", "micro_labels.jsonl")) {
            Files.copy(out.resolve(name), target.resolve(name));
        }
    }
}
