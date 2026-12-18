package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Set;

/** An isolated CLI can read an independently signed, fixed inventory; never mounted in the web app. */
final class DialogueReviewFiles implements AutoCloseable {
    private static final int MANIFEST_LIMIT = 64 * 1024;
    private static final byte[] DOMAIN = "ALPHARSIX_DIALOGUE_REVIEW_V1\n".getBytes(StandardCharsets.US_ASCII);
    private static final Set<OpenOption> READ_NOFOLLOW = Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    static final ObjectReader JSON = JsonYamlUtils.jsonMapper().reader()
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final SecureDirectoryStream<Path> directory;
    private final JsonNode metadata;
    private final String digest;

    private DialogueReviewFiles(SecureDirectoryStream<Path> directory, JsonNode metadata, String digest) {
        this.directory = directory;
        this.metadata = metadata;
        this.digest = digest;
    }

    static DialogueReviewFiles open(Path root, Path trustedKeyPath, String expectedKey, String stage)
            throws IOException, GeneralSecurityException {
        if (!sha(expectedKey) || trustedKeyPath == null || trustedKeyPath.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) {
            throw new IOException("Independent key must be pinned and stored outside the review bundle");
        }
        Path key = trustedKeyPath.toAbsolutePath().normalize();
        byte[] keyBytes;
        try (var folder = SafePathUtils.openSecureDirectory(key.getParent())) {
            keyBytes = bounded(folder, key.getFileName().toString(), 4096);
        }
        if (!expectedKey.equals(CryptoHashUtils.sha256Hex(keyBytes))) throw new IOException("Registrar key pin mismatch");
        var directory = SafePathUtils.openSecureDirectory(root);
        try {
            byte[] manifest = bounded(directory, "review.json", MANIFEST_LIMIT);
            byte[] signature = bounded(directory, "review.sig", 64);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(keyBytes)));
            verifier.update(DOMAIN);
            verifier.update(manifest);
            if (signature.length != 64 || !verifier.verify(signature)) throw new IOException("Invalid reviewer signature");
            JsonNode meta = JSON.readTree(manifest);
            if (meta == null || !meta.isObject() || !"ALPHARSIX_DIALOGUE_REVIEW_V1".equals(meta.path("schema").asText())
                    || !stage.equals(meta.path("stage").asText()) || !"ORIGINAL_BID_ASK".equals(meta.path("dataKind").asText())
                    || !"XAUUSD.s".equals(meta.path("brokerSymbol").asText()) || !"Bybit-Live-2".equals(meta.path("venue").asText())
                    || !meta.path("costsVerified").isBoolean() || !meta.path("costsVerified").booleanValue()
                    || !meta.path("files").isObject()) throw new IOException("Review scope, provenance or cost proof not admissible");
            for (String field : Set.of("sourceProofSha256", "costProfileSha256", "baselineSha256")) {
                if (!sha(meta.path(field).asText())) throw new IOException("Missing provenance digest: " + field);
            }
            return new DialogueReviewFiles(directory, meta, CryptoHashUtils.sha256Hex(manifest));
        } catch (IOException | GeneralSecurityException | RuntimeException rejected) {
            directory.close();
            throw rejected;
        }
    }

    JsonNode metadata() { return metadata; }
    String digest() { return digest; }

    byte[] verified(String name, int limit) throws IOException {
        String expected = metadata.path("files").path(name).asText();
        if (!sha(expected)) throw new IOException("Artifact was not included in the signed inventory");
        byte[] bytes = bounded(directory, name, limit);
        if (!expected.equals(CryptoHashUtils.sha256Hex(bytes))) throw new IOException("Reviewed artifact changed");
        return bytes;
    }

    void preflight(String name, int limit) throws IOException {
        if (!sha(metadata.path("files").path(name).asText())) {
            throw new IOException("Artifact was not included in the signed inventory");
        }
        boundedSize(directory, name, limit);
    }

    private static boolean sha(String digest) {
        return digest != null && digest.matches("[0-9a-f]{64}");
    }

    private static long boundedSize(SecureDirectoryStream<Path> root, String name, int limit) throws IOException {
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}") || name.contains("..")) {
            throw new IOException("Invalid signed artifact name");
        }
        Path file = Path.of(name);
        var attributes = root.getFileAttributeView(file, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .readAttributes();
        if (!attributes.isRegularFile() || attributes.size() <= 0 || attributes.size() > limit) {
            throw new IOException("Invalid artifact type or size");
        }
        return attributes.size();
    }

    private static byte[] bounded(SecureDirectoryStream<Path> root, String name, int limit) throws IOException {
        long size = boundedSize(root, name, limit);
        try (var input = root.newByteChannel(Path.of(name), READ_NOFOLLOW)) {
            ByteBuffer buffer = ByteBuffer.allocate((int) size + 1);
            while (buffer.hasRemaining() && input.read(buffer) >= 0) { /* read exact opened bytes */ }
            if (buffer.position() != size) throw new IOException("Artifact size changed");
            return java.util.Arrays.copyOf(buffer.array(), buffer.position());
        }
    }

    @Override public void close() throws IOException { directory.close(); }
}
