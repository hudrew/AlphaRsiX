package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.quant.alpharsix.common.util.CryptoHashUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;

/** Verify a separately enrolled registrar, then stage the exact signed CSV before a research reader can open it. */
final class TrainingTickAdmission implements AutoCloseable {
    static final String KEY_SETTING = "ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY";
    static final byte[] SIGNATURE_DOMAIN = "AlphaRsiX/TRAIN-TICK/v1\n".getBytes(StandardCharsets.US_ASCII);
    private static final long MAX_INPUT_BYTES = 8L * 1024 * 1024 * 1024;
    private static final JsonMapper PROOF_READER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    record Registrar(PublicKey key, String keyHash) {
        static Registrar load(Path trainingRoot, String configuredKey) throws IOException, GeneralSecurityException {
            if (configuredKey == null || configuredKey.isBlank()) {
                throw new IllegalArgumentException("TRAIN requires independently configured " + KEY_SETTING);
            }
            Path keyFile = Path.of(configuredKey);
            if (keyFile.toRealPath().startsWith(trainingRoot.toRealPath())) {
                throw new IllegalArgumentException("TRAIN registrar key must be outside the input directory");
            }
            byte[] der = readBounded(keyFile, 2048);
            var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
            return new Registrar(key, CryptoHashUtils.sha256Hex(der));
        }
    }

    private final Path stagedDir;
    private final Path stagedCsv;
    private final ResearchPartition partition;
    private final String proofHash;
    private final String signatureHash;

    private TrainingTickAdmission(Path stagedDir, Path stagedCsv, ResearchPartition partition,
                                  String proofHash, String signatureHash) {
        this.stagedDir = stagedDir;
        this.stagedCsv = stagedCsv;
        this.partition = partition;
        this.proofHash = proofHash;
        this.signatureHash = signatureHash;
    }

    static TrainingTickAdmission stage(Path root, String symbol, String specHash, Registrar registrar)
            throws IOException, GeneralSecurityException {
        if (!symbol.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")) throw new IllegalArgumentException("Invalid TRAIN symbol");
        byte[] proof = readBounded(root.resolve(symbol + ".json"), 65_536);
        byte[] detached = readBounded(root.resolve(symbol + ".json.sig"), 64);
        var signature = Signature.getInstance("Ed25519");
        signature.initVerify(registrar.key());
        signature.update(SIGNATURE_DOMAIN);
        signature.update(proof);
        if (detached.length != 64 || !signature.verify(detached)) {
            throw new IllegalArgumentException("Untrusted training provenance " + symbol);
        }
        var doc = PROOF_READER.readTree(proof);
        String rawHash = doc.path("sha256").asText("");
        if (!rawHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid TRAIN digest " + symbol);
        // This also refuses HOLDOUT, reconstructed M1, or mismatched symbol/spec before opening the CSV.
        ResearchPartition partition = ResearchPartition.training(doc, symbol, rawHash, specHash);
        Path original = root.resolve(symbol + ".csv");
        if (!Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing regular TRAIN CSV");
        Path dir = Files.createTempDirectory("alpharsix-train-");
        Path staged = dir.resolve("ticks.csv");
        try {
            var calculated = CryptoHashUtils.newSha256();
            try (var from = Files.newInputStream(original, LinkOption.NOFOLLOW_LINKS);
                 var to = Files.newOutputStream(staged)) {
                byte[] buffer = new byte[128 * 1024];
                long count = 0;
                for (int n; (n = from.read(buffer)) != -1;) {
                    count += n;
                    if (count > MAX_INPUT_BYTES) throw new IOException("TRAIN partition exceeds staging limit");
                    calculated.update(buffer, 0, n);
                    to.write(buffer, 0, n);
                }
            }
            if (!rawHash.equals(HexFormat.of().formatHex(calculated.digest()))) {
                throw new IllegalArgumentException("TRAIN CSV does not match signed digest " + symbol);
            }
            return new TrainingTickAdmission(dir, staged, partition,
                    CryptoHashUtils.sha256Hex(proof), CryptoHashUtils.sha256Hex(detached));
        } catch (RuntimeException | IOException error) {
            try { deleteStaged(staged, dir); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
    }

    Path csv() { return stagedCsv; }
    ResearchPartition partition() { return partition; }
    String proofHash() { return proofHash; }
    String signatureHash() { return signatureHash; }

    private static byte[] readBounded(Path file, int max) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing regular TRAIN proof or key");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(max + 1);
            if (bytes.length == 0 || bytes.length > max) throw new IOException("Invalid TRAIN proof or key size");
            return bytes;
        }
    }

    private static void deleteStaged(Path csv, Path dir) throws IOException {
        Files.deleteIfExists(csv);
        Files.deleteIfExists(dir);
    }

    @Override public void close() throws IOException { deleteStaged(stagedCsv, stagedDir); }
}
