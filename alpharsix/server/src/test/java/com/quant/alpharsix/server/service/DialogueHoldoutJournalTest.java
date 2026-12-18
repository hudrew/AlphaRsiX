package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DialogueHoldoutJournalTest {
    @TempDir Path root;
    private static final long DAY = 86_400_000;
    private static final long BLIND = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();
    private static final String SOURCE = "1".repeat(64);

    @Test
    void invalidPathsAndDeclaredInventoryDoNotConsumeSource() throws Exception {
        var fixture = new Fixture();
        Path output = root.resolve("out.json");
        var missingParent = root.resolve("missing/out.json");
        assertThrows(IOException.class, () -> fixture.run(missingParent));
        assertFalse(fixture.used());
        Files.writeString(output, "not a reviewer report");
        assertThrows(IOException.class, () -> fixture.run(output));
        assertFalse(fixture.used());
        assertEquals("not a reviewer report", Files.readString(output));
        Files.delete(output);
        Path outputAlias = root.resolve("bundle-alias");
        Files.createSymbolicLink(outputAlias, fixture.bundle);
        assertThrows(IOException.class, () -> fixture.run(outputAlias.resolve("out.json")));
        assertFalse(fixture.used());
        Files.delete(outputAlias);
        Files.delete(fixture.bundle.resolve("expected.json"));
        assertThrows(IOException.class, () -> fixture.run(output));
        assertFalse(fixture.used());
        fixture.createPayload();
        fixture.sign(BLIND - DAY, new DialogueEvidenceEvaluator.Candidate("LOW", .25));
        assertThrows(IOException.class, () -> fixture.run(output));
        assertFalse(fixture.used());
        fixture.sign(BLIND, new DialogueEvidenceEvaluator.Candidate("HIGH", .25));
        assertThrows(IOException.class, () -> fixture.run(output));
        assertFalse(fixture.used());
        fixture.sign(BLIND, new DialogueEvidenceEvaluator.Candidate("LOW", .25));
        fixture.run(output);
        assertTrue(fixture.used());
    }

    @Test
    void consumedCorruptPayloadCannotBeRescannedEvenIfCorrected() throws Exception {
        var fixture = new Fixture();
        Path quotes = fixture.bundle.resolve("ticks-001.csv");
        byte[] valid = Files.readAllBytes(quotes);
        Files.writeString(quotes, "invalid but bounded");
        Path output = root.resolve("out.json");
        assertThrows(IOException.class, () -> fixture.run(output)); // Payload hash checked only after the claim.
        assertTrue(fixture.used());
        assertFalse(Files.exists(output));
        Files.write(quotes, valid);
        var error = assertThrows(IOException.class, () -> fixture.run(output));
        assertTrue(error.getMessage().contains("without a completed report"));
        assertFalse(Files.exists(output));
    }

    @Test
    void exactCompletedReportCanBeRecoveredWithoutAnyBlindPayload() throws Exception {
        var fixture = new Fixture();
        Path output = root.resolve("out.json");
        fixture.run(output);
        byte[] report = Files.readAllBytes(output);
        assertEquals("HUMAN_REVIEW_ONLY", JsonYamlUtils.jsonMapper().readTree(report).path("disposition").asText());
        for (String name : List.of("expected.json", "opportunities.json", "ticks-001.csv")) Files.delete(fixture.bundle.resolve(name));
        fixture.run(output); // Existing identical report is idempotent.
        Files.delete(output);
        fixture.run(output); // Missing output / crash after journal commit.
        assertArrayEquals(report, Files.readAllBytes(output));
        Files.writeString(output, "different output");
        assertThrows(IOException.class, () -> fixture.run(output));
        assertEquals("different output", Files.readString(output));
    }

    @Test
    void raceAllowsOnlyOneDurableClaimAndBindsSourceAcrossStudies() throws Exception {
        Path journal = Files.createDirectory(root.resolve("locks"));
        try (var tx1 = new DialogueHoldoutJournal(journal, SOURCE, "a", "p", "d");
             var tx2 = new DialogueHoldoutJournal(journal, SOURCE, "b", "q", "e");
             var both = Executors.newFixedThreadPool(2)) {
            tx1.preflight();
            tx2.preflight();
            var ready = new CountDownLatch(2);
            var go = new CountDownLatch(1);
            var first = both.submit(() -> { ready.countDown(); go.await(); return tx1.tryClaim(); });
            var second = both.submit(() -> { ready.countDown(); go.await(); return tx2.tryClaim(); });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            boolean won = first.get(5, TimeUnit.SECONDS);
            assertNotEquals(won, second.get(5, TimeUnit.SECONDS));
            var winner = won ? tx1 : tx2;
            var loser = won ? tx2 : tx1;
            byte[] report = "{}".getBytes(StandardCharsets.US_ASCII);
            winner.persist(report);
            assertArrayEquals(report, winner.loadComplete());
            assertThrows(IOException.class, loser::loadComplete);
            assertThrows(IOException.class, () -> winner.persist(report));
            Path envelope = journal.resolve(SOURCE + ".completed");
            Files.writeString(envelope, "0".repeat(64) + "\n{}");
            assertThrows(IOException.class, winner::loadComplete);
        }
    }

    private final class Fixture {
        final Path bundle = Files.createDirectory(root.resolve("synthetic-holdout"));
        final Path journal = Files.createDirectory(root.resolve("independent-journal"));
        final KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final Path key = Files.write(root.resolve("trusted.der"), keys.getPublic().getEncoded());

        Fixture() throws Exception {
            var card = new DialogueTickReplay.Card("XAUUSD.s", 5, 10, .25, .25, .75,
                    "BOTH", "RANGE_15M", 1000, 250, .02, .1);
            var plan = new DialogueEvidenceEvaluator.Plan(new DialogueEvidenceEvaluator.Window(BLIND - 2 * DAY, BLIND - DAY),
                    new DialogueEvidenceEvaluator.Window(BLIND - DAY, BLIND), new DialogueEvidenceEvaluator.Window(BLIND, BLIND + DAY),
                    List.of(new DialogueEvidenceEvaluator.Candidate("LOW", .25)), .5, 1000, 10, 30, 10, true);
            JsonYamlUtils.jsonMapper().writeValue(bundle.resolve("plan.json").toFile(), new DialogueReviewCli.Study(card, plan));
            createPayload();
            sign(BLIND, new DialogueEvidenceEvaluator.Candidate("LOW", .25));
        }

        void createPayload() throws IOException {
            Files.writeString(bundle.resolve("expected.json"), "[]");
            Files.writeString(bundle.resolve("opportunities.json"), "[]");
            Files.writeString(bundle.resolve("ticks-001.csv"), "utcMs,bid,ask\n" + BLIND + ",2500,2500.2\n");
        }

        void sign(long start, DialogueEvidenceEvaluator.Candidate candidate) throws Exception {
            var json = JsonYamlUtils.jsonMapper();
            json.writeValue(bundle.resolve("frozen.json").toFile(), new DialogueReviewCli.Frozen("4".repeat(64),
                    CryptoHashUtils.sha256Hex(bundle.resolve("plan.json")), "2".repeat(64), "3".repeat(64), candidate));
            var inventory = new LinkedHashMap<String, String>();
            for (String name : List.of("plan.json", "frozen.json", "expected.json", "opportunities.json", "ticks-001.csv")) {
                inventory.put(name, CryptoHashUtils.sha256Hex(bundle.resolve(name)));
            }
            var manifest = new LinkedHashMap<String, Object>(Map.of(
                    "schema", "ALPHARSIX_DIALOGUE_REVIEW_V1", "stage", "HOLDOUT", "dataKind", "ORIGINAL_BID_ASK",
                    "brokerSymbol", "XAUUSD.s", "venue", "Bybit-Live-2", "costsVerified", true,
                    "sourceProofSha256", SOURCE, "costProfileSha256", "2".repeat(64), "baselineSha256", "3".repeat(64),
                    "files", inventory));
            manifest.put("quoteSlices", List.of(Map.of("file", "ticks-001.csv", "fromUtcMs", start, "toUtcMs", start + 1_050_000)));
            byte[] body = json.writeValueAsBytes(manifest);
            Files.write(bundle.resolve("review.json"), body);
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(keys.getPrivate());
            signer.update("ALPHARSIX_DIALOGUE_REVIEW_V1\n".getBytes(StandardCharsets.US_ASCII));
            signer.update(body);
            Files.write(bundle.resolve("review.sig"), signer.sign());
        }

        boolean used() { return Files.exists(journal.resolve(SOURCE + ".used")); }
        void run(Path out) throws Exception {
            DialogueReviewCli.main(new String[] {"HOLDOUT", bundle.toString(), key.toString(),
                    CryptoHashUtils.sha256Hex(key), out.toString(), journal.toString()});
        }
    }
}
