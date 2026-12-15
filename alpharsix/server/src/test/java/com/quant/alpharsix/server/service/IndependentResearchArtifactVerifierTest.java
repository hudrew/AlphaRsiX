package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class IndependentResearchArtifactVerifierTest {
    private static final List<String> FILES = List.of("checksums.json", "folds.json", "features.parquet",
            "labels.parquet", "ledger.parquet", "groups.parquet", "curves.parquet", "summary.json", "report.md");
    @TempDir Path root;
    private final UUID workspace = UUID.randomUUID();
    private final UUID task = UUID.randomUUID();
    private final IndependentResearchArtifactVerifier.Attempt attempt =
            new IndependentResearchArtifactVerifier.Attempt(workspace, task, 2);

    @BeforeEach void requireSafeDirectoryProvider() throws IOException {
        try (var dir = Files.newDirectoryStream(root)) {
            assumeTrue(dir instanceof SecureDirectoryStream<?>, "verification requires safe relative opens");
        }
    }

    private Path attemptDir() {
        return root.resolve(workspace.toString()).resolve(task.toString()).resolve("2");
    }

    private Map<String, String> fixture() throws IOException {
        Files.createDirectories(attemptDir());
        Map<String, String> hashes = new HashMap<>();
        for (String name : FILES) {
            Path path = Files.writeString(attemptDir().resolve(name), "sealed:" + name);
            hashes.put(name, CryptoHashUtils.sha256Hex(path));
        }
        return hashes;
    }

    @Test void acceptsPinnedBytesAndReturnsExactVerifiedSummary() throws IOException {
        var hashes = fixture();
        var result = new IndependentResearchArtifactVerifier(root, 8192L, false).verify(attempt, hashes);
        assertEquals(attempt, result.attempt());
        assertEquals(hashes, result.digests());
        assertArrayEquals(Files.readAllBytes(attemptDir().resolve("summary.json")), result.exactSummary());
        result.exactSummary()[0] = 0;
        assertNotEquals(0, result.exactSummary()[0]);
    }

    @Test void rejectsModifiedBytesAndIncompleteAttempt() throws IOException {
        var hashes = fixture();
        var verifier = new IndependentResearchArtifactVerifier(root, 8192L, false);
        Files.writeString(attemptDir().resolve("ledger.parquet"), "altered");
        assertThrows(IOException.class, () -> verifier.verify(attempt, hashes));
        Files.delete(attemptDir().resolve("ledger.parquet"));
        assertThrows(IOException.class, () -> verifier.verify(attempt, hashes));
    }

    @Test void rejectsWrongWorkspaceTaskOrEpoch() throws IOException {
        var hashes = fixture();
        var verifier = new IndependentResearchArtifactVerifier(root, 8192L, false);
        assertThrows(IOException.class, () -> verifier.verify(
                new IndependentResearchArtifactVerifier.Attempt(UUID.randomUUID(), task, 2), hashes));
        assertThrows(IOException.class, () -> verifier.verify(
                new IndependentResearchArtifactVerifier.Attempt(workspace, UUID.randomUUID(), 2), hashes));
        assertThrows(IOException.class, () -> verifier.verify(
                new IndependentResearchArtifactVerifier.Attempt(workspace, task, 1), hashes));
    }

    @Test void rejectsUnsealedExtraEntryUnpinnedInventoryAndOverLimit() throws IOException {
        var hashes = fixture();
        assertThrows(IOException.class, () -> IndependentResearchArtifactVerifier.openReadOnlyStore(root, 8192L));
        assertThrows(IOException.class, () -> new IndependentResearchArtifactVerifier(root, 8L, false).verify(attempt, hashes));
        var verifier = new IndependentResearchArtifactVerifier(root, 8192L, false);
        assertThrows(IOException.class, () -> verifier.verify(attempt, Map.of()));
        Files.writeString(attemptDir().resolve("unexpected.txt"), "extra");
        assertThrows(IOException.class, () -> verifier.verify(attempt, hashes));
    }

    @Test void refusesNonRegularEntriesEvenWhenTargetBytesMatch() throws IOException {
        var hashes = fixture();
        Path target = Files.writeString(root.resolve("same-bytes"), "sealed:report.md");
        Files.delete(attemptDir().resolve("report.md"));
        Files.createSymbolicLink(attemptDir().resolve("report.md"), target);
        var verifier = new IndependentResearchArtifactVerifier(root, 8192L, false);
        assertThrows(IOException.class, () -> verifier.verify(attempt, hashes));
    }
}
