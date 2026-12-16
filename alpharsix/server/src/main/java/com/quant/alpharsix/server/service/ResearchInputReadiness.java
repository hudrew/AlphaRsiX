package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/** Verifies the shared read-only DEV input on the same immutable version mounted by the worker. */
@Service
public class ResearchInputReadiness {
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9._-]{2,24}");
    private static final int MANIFEST_MAX = 4 * 1024 * 1024;
    private static final long FILE_BUDGET = 256L * 1024 * 1024;
    private static final Duration DEADLINE = Duration.ofSeconds(5);
    private final Path root;
    private final Semaphore checks = new Semaphore(1);

    public ResearchInputReadiness(@Value("${alpharsix.research.dev-input-dir:}") String inputDir) {
        var configured = inputDir.isBlank() ? null : Path.of(inputDir);
        this.root = configured != null && configured.isAbsolute() ? configured.normalize() : null;
    }

    enum Status {
        READY, INPUT_NOT_CONFIGURED, CHECK_BUSY, BUNDLE_NOT_MOUNTED, MANIFEST_MISSING, MANIFEST_MISMATCH,
        ARTIFACT_MISSING, ARTIFACT_MISMATCH, CHECK_LIMIT, INPUT_UNREADABLE
    }

    Status check(JsonNode identity) {
        if (root == null) return Status.INPUT_NOT_CONFIGURED;
        if (!checks.tryAcquire()) return Status.CHECK_BUSY;
        try {
            return verify(identity);
        } finally {
            checks.release();
        }
    }

    private Status verify(JsonNode identity) {
        String input = identity.path("input").asText("");
        String plan = identity.path("plan").asText("");
        var symbols = universe(identity.path("symbols"));
        if (!SHA.matcher(input).matches() || !SHA.matcher(plan).matches() || symbols.isEmpty()) {
            return Status.MANIFEST_MISMATCH;
        }
        try (var bundle = SafePathUtils.openSecureDirectory(SafePathUtils.resolveInside(root, input))) {
            byte[] raw;
            try {
                var manifestPath = Path.of("manifest.json");
                var manifestAttrs = attributes(bundle, manifestPath);
                if (!manifestAttrs.isRegularFile()) return Status.INPUT_UNREADABLE;
                if (manifestAttrs.size() > MANIFEST_MAX) return Status.CHECK_LIMIT;
                try (var channel = bundle.newByteChannel(manifestPath,
                        Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                    raw = java.nio.channels.Channels.newInputStream(channel).readNBytes(MANIFEST_MAX + 1);
                }
            } catch (NoSuchFileException missing) {
                return Status.MANIFEST_MISSING;
            }
            if (raw.length > MANIFEST_MAX || !CryptoHashUtils.sha256Hex(raw).equals(input)) return Status.MANIFEST_MISMATCH;
            JsonNode manifest = JsonYamlUtils.strictJsonReader().readTree(raw);
            String planFile = manifest.path("plan_file").asText("alpha-001.yaml");
            if (!manifest.path("schema").isInt() || manifest.path("schema").intValue() != 1
                    || !"TRAIN".equals(manifest.path("classification").textValue())
                    || !plan.equals(manifest.path("config").path(planFile).textValue())
                    || !symbols.equals(universe(manifest.path("plan").path("symbols")))) {
                return Status.MANIFEST_MISMATCH;
            }
            var expected = new TreeSet<>(Set.of("labels.json", "ledger.json"));
            for (String symbol : symbols) {
                expected.add(symbol + ".bin");
                expected.add(symbol + ".features.json");
            }
            var files = manifest.path("files");
            if (!files.isObject() || files.size() != expected.size()
                    || expected.stream().anyMatch(n -> !SHA.matcher(files.path(n).asText("")).matches())) {
                return Status.MANIFEST_MISMATCH;
            }
            long remaining = FILE_BUDGET;
            long start = System.nanoTime();
            var buffer = ByteBuffer.allocate(64 * 1024);
            for (String name : expected) {
                var path = Path.of(name);
                try {
                    var before = attributes(bundle, path);
                    if (!before.isRegularFile()) return Status.INPUT_UNREADABLE;
                    if (before.size() > remaining) return Status.CHECK_LIMIT;
                    var digest = CryptoHashUtils.newSha256();
                    long read = 0;
                    try (var channel = bundle.newByteChannel(path,
                            Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                        int n;
                        while ((n = channel.read(buffer.clear())) != -1) {
                            read += n;
                            if (read > before.size() || System.nanoTime() - start > DEADLINE.toNanos()) {
                                return Status.CHECK_LIMIT;
                            }
                            digest.update(buffer.flip());
                        }
                    }
                    var after = attributes(bundle, path);
                    if (read != before.size() || before.size() != after.size() || !after.isRegularFile()
                            || !Objects.equals(before.fileKey(), after.fileKey())
                            || !before.lastModifiedTime().equals(after.lastModifiedTime())
                            || !HexFormat.of().formatHex(digest.digest()).equals(files.path(name).textValue())) {
                        return Status.ARTIFACT_MISMATCH;
                    }
                    remaining -= read;
                } catch (NoSuchFileException missing) {
                    return Status.ARTIFACT_MISSING;
                }
            }
            return Status.READY;
        } catch (NoSuchFileException missing) {
            return Status.BUNDLE_NOT_MOUNTED;
        } catch (IOException | IllegalArgumentException invalid) {
            return Status.INPUT_UNREADABLE;
        }
    }

    private static BasicFileAttributes attributes(SecureDirectoryStream<Path> dir, Path name) throws IOException {
        return dir.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
    }

    private static Set<String> universe(JsonNode node) {
        if (!node.isArray() || node.size() > 128) return Set.of();
        var symbols = new HashSet<String>();
        for (JsonNode value : node) {
            if (!value.isTextual() || !SYMBOL.matcher(value.textValue()).matches() || !symbols.add(value.textValue())) {
                return Set.of();
            }
        }
        return symbols;
    }
}
