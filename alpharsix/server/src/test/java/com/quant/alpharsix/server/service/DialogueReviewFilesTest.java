package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DialogueReviewFilesTest {
    @TempDir Path root;

    @Test
    void acceptsOnlyPinnedSignatureAndIntactInventoryInExpectedStage() throws Exception {
        var bundle = Files.createDirectory(root.resolve("test-review"));
        var trusted = root.resolve("trusted.der");
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.write(trusted, keys.getPublic().getEncoded());
        String pin = CryptoHashUtils.sha256Hex(trusted);
        var source = Files.writeString(bundle.resolve("plan.json"), "{\"testFixture\":true}");
        byte[] manifest = JsonYamlUtils.jsonMapper().writeValueAsBytes(Map.of(
                "schema", "ALPHARSIX_DIALOGUE_REVIEW_V1", "stage", "DEV", "dataKind", "ORIGINAL_BID_ASK",
                "brokerSymbol", "XAUUSD.s", "venue", "Bybit-Live-2", "costsVerified", true,
                "sourceProofSha256", "1".repeat(64), "costProfileSha256", "2".repeat(64), "baselineSha256", "3".repeat(64),
                "files", Map.of("plan.json", CryptoHashUtils.sha256Hex(source))));
        Files.write(bundle.resolve("review.json"), manifest);
        Signature sign = Signature.getInstance("Ed25519");
        sign.initSign(keys.getPrivate());
        sign.update("ALPHARSIX_DIALOGUE_REVIEW_V1\n".getBytes(StandardCharsets.US_ASCII));
        sign.update(manifest);
        Files.write(bundle.resolve("review.sig"), sign.sign());
        assertThrows(IOException.class, () -> DialogueReviewFiles.open(bundle, trusted, pin, "HOLDOUT"));
        assertThrows(IOException.class, () -> DialogueReviewFiles.open(bundle, trusted, "0".repeat(64), "DEV"));
        try (var admitted = DialogueReviewFiles.open(bundle, trusted, pin, "DEV")) {
            assertArrayEquals(Files.readAllBytes(source), admitted.verified("plan.json", 1000));
            assertThrows(IOException.class, () -> admitted.verified("unlisted.csv", 1000));
            Files.writeString(source, "{}");
            assertThrows(IOException.class, () -> admitted.verified("plan.json", 1000));
        }
    }
    @Test
    void signedDevFixtureRunsOfflineButNeverPassesEvidenceGate() throws Exception {
        var bundle = Files.createDirectory(root.resolve("synthetic-dev-fixture"));
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path trusted = Files.write(root.resolve("test-key.der"), keys.getPublic().getEncoded());
        long day = java.time.Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();
        long next = day + 86_400_000L, blind = next + 86_400_000L;
        long entry = day + 980_000L;
        var card = new DialogueTickReplay.Card("XAUUSD.s", 5, 10, .25, .25, .75,
                "BOTH", "RANGE_15M", 1000, 250, .02, .1);
        var plan = new DialogueEvidenceEvaluator.Plan(new DialogueEvidenceEvaluator.Window(day, next),
                new DialogueEvidenceEvaluator.Window(next, blind), new DialogueEvidenceEvaluator.Window(blind, blind + 86_400_000L),
                java.util.List.of(new DialogueEvidenceEvaluator.Candidate("LOW", .25)), .5, 1000, 10, 30, 10, true);
        var json = JsonYamlUtils.jsonMapper();
        json.writeValue(bundle.resolve("plan.json").toFile(), new DialogueReviewCli.Study(card, plan));
        json.writeValue(bundle.resolve("expected.json").toFile(),
                java.util.List.of(new DialogueEvidenceEvaluator.ExpectedEntry("dev-synthetic", entry, "LONG")));
        json.writeValue(bundle.resolve("opportunities.json").toFile(), java.util.List.of(
                new DialogueEvidenceEvaluator.Opportunity("dev-synthetic", entry, entry + 10_000, "LONG", -.1)));
        var ticks = new StringBuilder("utcMs,bid,ask\n");
        for (int k = 0; k < 2100; k++) {
            double bid = 2500 + (k % 13) / 100.0;
            ticks.append(day + 500L * k).append(',').append(bid).append(',').append(bid + .2).append('\n');
        }
        Files.writeString(bundle.resolve("ticks-001.csv"), ticks);
        var inventory = new java.util.LinkedHashMap<String, String>();
        for (String file : java.util.List.of("plan.json", "expected.json", "opportunities.json", "ticks-001.csv")) {
            inventory.put(file, CryptoHashUtils.sha256Hex(bundle.resolve(file)));
        }
        var manifest = new java.util.LinkedHashMap<String, Object>();
        manifest.putAll(Map.of("schema", "ALPHARSIX_DIALOGUE_REVIEW_V1", "stage", "DEV", "dataKind", "ORIGINAL_BID_ASK",
                "brokerSymbol", "XAUUSD.s", "venue", "Bybit-Live-2", "costsVerified", true,
                "sourceProofSha256", "1".repeat(64), "costProfileSha256", "2".repeat(64), "baselineSha256", "3".repeat(64),
                "files", inventory)); // Unit-test-only signer and source; these do not leave this fixture.
        manifest.put("quoteSlices", java.util.List.of(Map.of("file", "ticks-001.csv", "fromUtcMs", day, "toUtcMs", day + 1_050_000)));
        byte[] body = json.writeValueAsBytes(manifest);
        Files.write(bundle.resolve("review.json"), body);
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(keys.getPrivate());
        signature.update("ALPHARSIX_DIALOGUE_REVIEW_V1\n".getBytes(StandardCharsets.US_ASCII));
        signature.update(body);
        Files.write(bundle.resolve("review.sig"), signature.sign());
        Path output = root.resolve("fixture-result.json");
        String[] args = {"DEV", bundle.toString(), trusted.toString(), CryptoHashUtils.sha256Hex(trusted), output.toString()};
        DialogueReviewCli.main(args);
        var result = json.readTree(output.toFile());
        assertEquals("HUMAN_REVIEW_ONLY", result.path("disposition").asText());
        assertEquals("INSUFFICIENT_EVIDENCE", result.at("/evidence/disposition").asText());
        assertThrows(IOException.class, () -> DialogueReviewCli.main(args));
    }

}
