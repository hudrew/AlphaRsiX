package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.service.IndependentResearchArtifactVerifier.Attempt;
import com.quant.alpharsix.server.service.SealedResearchCompletion.Ticket;
import com.quant.alpharsix.server.service.SealedResearchCompletion.TrustedSeal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SealedResearchCompletionTest {
    @TempDir Path root;
    private static final String FINGERPRINT = "a".repeat(64);
    private static final String PLAN = "b".repeat(64);
    private static final String INPUT = "c".repeat(64);
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final Attempt attempt = new Attempt(UUID.randomUUID(), UUID.randomUUID(), 2);
    private final UUID version = UUID.randomUUID();
    private final UUID ticketId = UUID.randomUUID();
    private Path attemptDir;
    private TrustedSeal seal;
    private IndependentResearchArtifactVerifier files;

    @BeforeEach void fixture() throws IOException {
        try (var dir = Files.newDirectoryStream(root)) {
            assumeTrue(dir instanceof SecureDirectoryStream<?>);
        }
        attemptDir = Files.createDirectories(root.resolve(attempt.workspaceId().toString())
                .resolve(attempt.taskId().toString()).resolve("2"));
        var hashes = new HashMap<String, String>();
        for (var name : List.of("checksums.json", "folds.json", "features.parquet", "labels.parquet",
                "ledger.parquet", "groups.parquet", "curves.parquet", "summary.json", "report.md")) {
            Path f = Files.writeString(attemptDir.resolve(name), "sealed:" + name + "\r\n");
            hashes.put(name, CryptoHashUtils.sha256Hex(f));
        }
        seal = new TrustedSeal(attempt, version, PLAN, INPUT, List.of("XAUUSD"), hashes);
        files = new IndependentResearchArtifactVerifier(root, 8192L, false);
    }

    @Test void sendsExactVerifiedBytesWithThePreparedLease() throws Exception {
        var db = new FakeLeases();
        assertEquals(attempt.taskId(), service(db).complete(FINGERPRINT, seal));
        assertEquals(1, db.finished);
        assertArrayEquals(Files.readAllBytes(attemptDir.resolve("summary.json")), db.summary);
    }

    @Test void changedBytesOrMissingFilesNeverReachFinalize() throws Exception {
        var db = new FakeLeases();
        var completion = service(db);
        Files.writeString(attemptDir.resolve("summary.json"), "modified");
        assertThrows(IOException.class, () -> completion.complete(FINGERPRINT, seal));
        Files.delete(attemptDir.resolve("features.parquet"));
        assertThrows(IOException.class, () -> completion.complete(FINGERPRINT, seal));
        assertEquals(2, db.prepared, "failed attempts must not consume a capacity slot");
        assertEquals(0, db.finished);
    }

    @Test void wrongRegistryOrWorkspaceNeverCompletes() {
        var db = new FakeLeases();
        var completion = service(db);
        db.ticket = new Ticket(ticketId, attempt.workspaceId(), NOW.plusSeconds(10), "d".repeat(64), INPUT, List.of("XAUUSD"));
        assertEquals(409, assertThrows(SealedResearchCompletion.Rejected.class,
                () -> completion.complete(FINGERPRINT, seal)).status());
        db.ticket = new Ticket(ticketId, UUID.randomUUID(), NOW.plusSeconds(10), PLAN, INPUT, List.of("XAUUSD"));
        assertThrows(SealedResearchCompletion.Rejected.class, () -> completion.complete(FINGERPRINT, seal));
        assertEquals(0, db.finished);
    }

    @Test void expiredTicketReachesNeitherFileReadingNorFinalize() throws Exception {
        var db = new FakeLeases();
        db.ticket = new Ticket(ticketId, attempt.workspaceId(), NOW, PLAN, INPUT, List.of("XAUUSD"));
        Files.delete(attemptDir.resolve("summary.json"));
        assertEquals("verification ticket expired", assertThrows(SealedResearchCompletion.Rejected.class,
                () -> service(db).complete(FINGERPRINT, seal)).getMessage());
        assertEquals(0, db.finished);
    }

    @Test void databaseRejectionAtFinalizeRemainsARejection() {
        var db = new FakeLeases();
        db.reject = true;
        assertEquals(409, assertThrows(SealedResearchCompletion.Rejected.class,
                () -> service(db).complete(FINGERPRINT, seal)).status());
        assertEquals(1, db.finished);
    }

    private SealedResearchCompletion service(FakeLeases db) {
        return new SealedResearchCompletion(files, db, Clock.fixed(NOW, ZoneOffset.UTC), 1);
    }

    private final class FakeLeases implements SealedResearchCompletion.LeaseStore {
        private Ticket ticket = new Ticket(ticketId, attempt.workspaceId(), NOW.plusSeconds(10), PLAN, INPUT, List.of("XAUUSD"));
        private int prepared, finished;
        private boolean reject;
        private byte[] summary;

        @Override public Ticket prepare(String fingerprint, TrustedSeal received) {
            assertEquals(FINGERPRINT, fingerprint);
            assertEquals(seal, received);
            prepared++;
            return ticket;
        }

        @Override public UUID finish(String fingerprint, UUID id, UUID sealedVersion, byte[] exact)
                throws SealedResearchCompletion.Rejected {
            assertEquals(FINGERPRINT, fingerprint);
            assertEquals(ticketId, id);
            assertEquals(version, sealedVersion);
            finished++;
            if (reject) throw new SealedResearchCompletion.Rejected(409, "lease was cancelled");
            summary = exact;
            return attempt.taskId();
        }
    }
}
