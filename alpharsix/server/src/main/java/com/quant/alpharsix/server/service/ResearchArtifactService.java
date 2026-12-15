package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Verifies an attempt's fixed report bundle under the restricted mount without following links. */
@Service
public class ResearchArtifactService {
    private static final String CHECKSUMS = "checksums.json";
    private static final String SUMMARY = "summary.json";
    private static final String MANIFEST = "manifest.json";
    private static final Set<String> REQUIRED = Set.of(SUMMARY, MANIFEST, "folds.json", "report.md");
    private static final Set<String> ALLOWED = Set.of(SUMMARY, MANIFEST, "folds.json", "report.md", "features.parquet",
            "labels.parquet", "ledger.parquet", "groups.parquet", "curves.parquet");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private final Path root;

    public ResearchArtifactService(@Value("${alpharsix.research.artifact-dir:}") String artifactDir) {
        this.root = artifactDir.isBlank() ? null : Path.of(artifactDir).toAbsolutePath().normalize();
    }

    record Attempt(UUID workspace, UUID task, int epoch, String input, String plan, String classification, String seal) {}
    record Verified(JsonNode summary, String seal) {}

    Verified verify(Attempt attempt, JsonNode submittedSummary) throws IOException {
        require(root != null, "Restricted artifact directory is not configured");
        require("TRAIN".equals(attempt.classification()) || "SYNTHETIC".equals(attempt.classification()),
                "Unsupported artifact classification");
        Path workspace = SafePathUtils.resolveInside(root, attempt.workspace().toString());
        Path bundle = SafePathUtils.resolveInside(workspace, attempt.task() + "-" + attempt.epoch());
        try (var directory = SafePathUtils.openSecureDirectory(bundle)) {
            var index = read(directory, CHECKSUMS, 8192);
            require(attempt.seal() == null || attempt.seal().equals(index.sha()), "Sealed checksum index changed");
            var checksums = parse(index);
            verifyInventory(directory, checksums);
            var summaryFile = read(directory, SUMMARY, 65536);
            var manifestFile = read(directory, MANIFEST, 1_048_576);
            verifyDigest(checksums, SUMMARY, summaryFile);
            verifyDigest(checksums, MANIFEST, manifestFile);
            for (String name : ALLOWED) {
                if (checksums.has(name) && !SUMMARY.equals(name) && !MANIFEST.equals(name)) {
                    verifyDigest(checksums, name, read(directory, name, 0));
                }
            }
            var summary = parse(summaryFile);
            require(submittedSummary == null || summary.equals(submittedSummary), "Submitted summary differs from report");
            verifyManifest(attempt, summary, manifestFile);
            require(read(directory, CHECKSUMS, 8192).sha().equals(index.sha()), "Checksum index changed during verification");
            return new Verified(summary, index.sha());
        } catch (DirectoryIteratorException ex) {
            throw ex.getCause();
        }
    }

    private static void verifyInventory(SecureDirectoryStream<Path> directory, JsonNode checksums) throws IOException {
        var names = new HashSet<String>();
        for (var entry : directory) names.add(entry.getFileName().toString());
        require(names.remove(CHECKSUMS) && names.containsAll(REQUIRED) && ALLOWED.containsAll(names)
                && checksums.size() == names.size(), "Unexpected artifact inventory");
        for (String name : names) {
            require(SHA256.matcher(checksums.path(name).asText("")).matches(), "Invalid artifact digest");
        }
    }

    private static void verifyDigest(JsonNode checksums, String name, FileContent content) throws IOException {
        require(content.sha().equals(checksums.path(name).textValue()), "Artifact checksum mismatch: " + name);
    }

    private static void verifyManifest(Attempt attempt, JsonNode summary, FileContent content) throws IOException {
        var manifest = parse(content);
        var planFile = manifest.path("plan_file").asText("alpha-001.yaml");
        require(content.sha().equals(attempt.input()) && content.sha().equals(summary.path("input_sha256").textValue())
                && attempt.plan().equals(manifest.path("config").path(planFile).textValue())
                && attempt.classification().equals(manifest.path("classification").textValue())
                && attempt.classification().equals(summary.path("classification").textValue())
                && manifest.path("plan").path("symbols").isArray()
                && manifest.path("plan").path("symbols").equals(summary.path("symbols")),
                "Artifact manifest differs from registered input or report");
    }

    private static JsonNode parse(FileContent content) throws IOException {
        JsonNode doc = JsonYamlUtils.strictJsonReader().readTree(content.bytes());
        require(doc.isObject(), "Artifact metadata must be a JSON object");
        return doc;
    }

    private static FileContent read(SecureDirectoryStream<Path> directory, String name, int limit) throws IOException {
        Path segment = Path.of(SafePathUtils.sanitizeSegment(name));
        var attrs = directory.getFileAttributeView(segment, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        var before = attrs.readAttributes();
        require(before.isRegularFile() && (limit == 0 || before.size() <= limit), "Invalid artifact file: " + name);
        var digest = CryptoHashUtils.newSha256();
        byte[] data = null;
        long length;
        try (var channel = directory.newByteChannel(segment, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
             var stream = new DigestInputStream(Channels.newInputStream(channel), digest)) {
            if (limit > 0) {
                data = stream.readNBytes(limit + 1);
                require(data.length <= limit, "Artifact metadata exceeds limit: " + name);
                length = data.length;
            } else {
                length = stream.transferTo(OutputStream.nullOutputStream());
            }
        }
        require(length == before.size() && unchanged(before, attrs.readAttributes()), "Artifact changed while reading: " + name);
        return new FileContent(HexFormat.of().formatHex(digest.digest()), data);
    }

    private static boolean unchanged(BasicFileAttributes before, BasicFileAttributes after) {
        return after.isRegularFile() && Objects.equals(before.fileKey(), after.fileKey())
                && before.size() == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime());
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition) throw new IOException(message);
    }

    private record FileContent(String sha, byte[] bytes) {}
}
