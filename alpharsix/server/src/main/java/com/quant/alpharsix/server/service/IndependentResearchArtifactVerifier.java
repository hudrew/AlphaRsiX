package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Byte verification only. Callers must authenticate the lease and independently pin the inventory before use. */
public final class IndependentResearchArtifactVerifier {
    private static final String SUMMARY = "summary.json";
    private static final int MAX_SUMMARY_BYTES = 65_536;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> EXPECTED = Set.of("checksums.json", "folds.json", "features.parquet",
            "labels.parquet", "ledger.parquet", "groups.parquet", "curves.parquet", SUMMARY, "report.md");

    private static final Set<String> WORKER_INVENTORY = java.util.stream.Stream.concat(
            EXPECTED.stream(), java.util.stream.Stream.of("manifest.json"))
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    private final Path root;
    private final long maxTotalBytes;

    /** A read-only mount alone is not enough: the backing snapshot must also be sealed by a separate authority. */
    public static IndependentResearchArtifactVerifier openReadOnlyStore(Path sealedStore, long maxTotalBytes)
            throws IOException {
        return new IndependentResearchArtifactVerifier(sealedStore, maxTotalBytes, true);
    }

    // A writable temporary fixture is allowed only by tests in this package.
    IndependentResearchArtifactVerifier(Path root, long maxTotalBytes, boolean requireReadOnly)
            throws IOException {
        if (maxTotalBytes <= 0) throw new IllegalArgumentException("positive verification limit required");
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("artifact store is not a real directory");
        }
        this.root = root.toRealPath();
        if (requireReadOnly && (Files.isWritable(this.root) || !Files.getFileStore(this.root).isReadOnly())) {
            throw new IOException("artifact store must be mounted read-only");
        }
        this.maxTotalBytes = maxTotalBytes;
    }

    public record Attempt(UUID workspaceId, UUID taskId, int leaseEpoch) {
        public Attempt {
            Objects.requireNonNull(workspaceId);
            Objects.requireNonNull(taskId);
            if (leaseEpoch <= 0) throw new IllegalArgumentException("positive lease epoch required");
        }
    }

    public record Verification(Attempt attempt, Map<String, String> digests, byte[] exactSummary, long totalBytes) {
        public Verification {
            digests = Map.copyOf(digests);
            exactSummary = exactSummary.clone();
        }

        @Override
        public byte[] exactSummary() {
            return exactSummary.clone();
        }
    }

    /**
     * Stored layout: workspace UUID / task UUID / decimal lease epoch / exact artifact names.
     * Expected hashes are from independently pinned metadata, never from the directory being verified.
     */
    public Verification verify(Attempt attempt, Map<String, String> pinnedDigests) throws IOException {
        return verify(attempt, pinnedDigests, () -> {});
    }

    @FunctionalInterface
    interface ReadGuard {
        void check() throws IOException;
    }

    Verification verify(Attempt attempt, Map<String, String> pinnedDigests, ReadGuard guard) throws IOException {
        Objects.requireNonNull(attempt);
        guard.check();
        if (!validInventory(pinnedDigests)) {
            throw new IOException("invalid pinned artifact inventory");
        }
        Map<String, String> expected = Map.copyOf(pinnedDigests);
        try (DirectoryStream<Path> openedRoot = Files.newDirectoryStream(root)) {
            if (!(openedRoot instanceof SecureDirectoryStream<Path> secureRoot)) {
                throw new IOException("artifact mount does not support safe relative opens");
            }
            try (var workspace = secureRoot.newDirectoryStream(Path.of(attempt.workspaceId().toString()), LinkOption.NOFOLLOW_LINKS);
                 var task = workspace.newDirectoryStream(Path.of(attempt.taskId().toString()), LinkOption.NOFOLLOW_LINKS);
                 var epoch = task.newDirectoryStream(Path.of(Integer.toString(attempt.leaseEpoch())), LinkOption.NOFOLLOW_LINKS)) {
                return readFiles(epoch, attempt, expected, guard);
            }
        }
    }

    static boolean validInventory(Map<String, String> digests) {
        return digests != null && (digests.keySet().equals(EXPECTED) || digests.keySet().equals(WORKER_INVENTORY))
                && digests.values().stream().allMatch(value -> value != null && SHA256.matcher(value).matches());
    }

    private Verification readFiles(SecureDirectoryStream<Path> dir, Attempt attempt, Map<String, String> expected,
                                   ReadGuard guard) throws IOException {
        Set<String> found = new HashSet<>();
        for (Path entry : dir) {
            guard.check();
            String name = entry.getFileName().toString();
            if (!expected.containsKey(name)) throw new IOException("unexpected artifact");
            found.add(name);
        }
        if (!found.equals(expected.keySet())) throw new IOException("missing artifact");

        var buffer = ByteBuffer.allocate(16_384);
        var summary = new ByteArrayOutputStream();
        Map<String, String> verified = new HashMap<>();
        long remaining = maxTotalBytes;
        for (String name : expected.keySet().stream().sorted().toList()) {
            guard.check();
            Path relative = Path.of(name);
            var view = dir.getFileAttributeView(relative, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) throw new IOException("artifact attributes unavailable");
            var attributes = view.readAttributes();
            boolean isSummary = SUMMARY.equals(name);
            if (!attributes.isRegularFile() || attributes.size() > remaining
                    || (isSummary && attributes.size() > MAX_SUMMARY_BYTES)) {
                throw new IOException("artifact is not regular or exceeds verification limits");
            }
            var hash = CryptoHashUtils.newSha256();
            try (SeekableByteChannel channel = dir.newByteChannel(relative, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                for (int length; (length = channel.read(buffer)) != -1; buffer.clear()) {
                    guard.check();
                    remaining -= length;
                    if (remaining < 0 || (isSummary && summary.size() + length > MAX_SUMMARY_BYTES)) {
                        throw new IOException("artifact exceeds verification limits");
                    }
                    if (isSummary) summary.write(buffer.array(), 0, length);
                    hash.update(buffer.array(), 0, length);
                }
            }
            String actual = HexFormat.of().formatHex(hash.digest());
            if (!actual.equals(expected.get(name))) throw new IOException("artifact digest mismatch");
            verified.put(name, actual);
        }
        return new Verification(attempt, verified, summary.toByteArray(), maxTotalBytes - remaining);
    }
}
