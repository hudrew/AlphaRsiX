package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.quant.alpharsix.common.util.CryptoHashUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Raw custody, not a TRAIN relabeler. Hash and verify before any research output is opened. */
final class PrivateHoldoutTickAdmission implements AutoCloseable {
    static final String SYMBOL = "XAUUSD";
    static final byte[] DOMAIN = "AlphaRsiX/PRIVATE-HOLDOUT-TICK/v1\n".getBytes(StandardCharsets.US_ASCII);
    static final byte[] TEST_DOMAIN = "AlphaRsiX/PRIVATE-HOLDOUT-SYNTHETIC-FIXTURE/v1\n".getBytes(StandardCharsets.US_ASCII);
    static final int MAX_TICKS = 500_000;
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final long MAX_WINDOW_MS = 8 * 86_400_000L;
    private static final Set<String> FIELDS = Set.of("schema", "kind", "split", "origin", "symbol", "broker_symbol",
            "venue", "source", "license", "clock", "calendar", "instrument_type", "start_ms", "end_ms",
            "development_end_ms", "sha256", "spec_sha256", "plan_sha256", "engine_sha256",
            "cost_sha256", "frozen_strategy_sha256");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final Path folder;
    private final Path csv;
    private final ResearchPartition partition;
    private final String registrationSha;
    private final String keySha;
    private final String signatureSha;
    private final String engineSha;
    private final String planSha;
    private final String costSha;
    private final String strategySha;
    private final boolean fixture;

    private PrivateHoldoutTickAdmission(Path folder, Path csv, ResearchPartition partition, byte[] registration,
                                       byte[] signature, String keySha, JsonNode doc, boolean fixture) {
        this.folder = folder;
        this.csv = csv;
        this.partition = partition;
        this.registrationSha = CryptoHashUtils.sha256Hex(registration);
        this.signatureSha = CryptoHashUtils.sha256Hex(signature);
        this.keySha = keySha;
        this.engineSha = sha(doc, "engine_sha256");
        this.planSha = sha(doc, "plan_sha256");
        this.costSha = sha(doc, "cost_sha256");
        this.strategySha = sha(doc, "frozen_strategy_sha256");
        this.fixture = fixture;
    }

    static PrivateHoldoutTickAdmission stage(Path input, Path privateRoot, Path keyPath, String expectedKeySha,
            String trainKeySha, String strategySha, boolean fixture) throws IOException, GeneralSecurityException {
        requireSha(expectedKeySha, "custodian key pin");
        requireSha(trainKeySha, "separate TRAIN registrar pin");
        requireSha(strategySha, "frozen strategy pin");
        if (keyPath.toRealPath().startsWith(input) || keyPath.toRealPath().startsWith(privateRoot)) {
            throw new IllegalArgumentException("Custodian key must be enrolled outside both input and output");
        }
        byte[] der = bytes(keyPath, 2048);
        String keySha = CryptoHashUtils.sha256Hex(der);
        if (!expectedKeySha.equals(keySha) || trainKeySha.equals(keySha)) {
            throw new IllegalArgumentException("Wrong custodian key pin or reused TRAIN registrar key");
        }
        byte[] proof = bytes(input.resolve(SYMBOL + ".holdout.json"), 65_536);
        byte[] signature = bytes(input.resolve(SYMBOL + ".holdout.json.sig"), 64);
        var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(fixture ? TEST_DOMAIN : DOMAIN);
        verifier.update(proof);
        if (signature.length != 64 || !verifier.verify(signature)) {
            throw new IllegalArgumentException("Untrusted raw custody signature");
        }
        JsonNode doc = JSON.readTree(proof);
        ResearchPartition scope = scope(doc, strategySha, fixture);
        Path original = input.resolve(SYMBOL + ".csv");
        requireRegular(original);
        Path folder = Files.createTempDirectory(privateRoot, ".raw-holdout-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path staged = folder.resolve("ticks.csv");
        try {
            stageNative(original, staged, scope.rawSha256());
            return new PrivateHoldoutTickAdmission(folder, staged, scope, proof, signature, keySha, doc, fixture);
        } catch (IOException | RuntimeException e) {
            try { cleanup(folder, staged); } catch (IOException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
    }

    private static ResearchPartition scope(JsonNode doc, String strategySha, boolean fixture) {
        var fields = new TreeSet<String>();
        doc.fieldNames().forEachRemaining(fields::add);
        String split = fixture ? "SYNTHETIC" : "HOLDOUT";
        String origin = fixture ? "TEST_FIXTURE" : "BROKER_NATIVE";
        String kind = fixture ? "SYNTHETIC_TEST_TICKS" : "ORIGINAL_BID_ASK";
        if (!fields.equals(FIELDS) || !doc.path("schema").isIntegralNumber() || doc.path("schema").asLong() != 1
                || !SYMBOL.equals(doc.path("symbol").textValue()) || !split.equals(doc.path("split").textValue())
                || !origin.equals(doc.path("origin").textValue()) || !kind.equals(doc.path("kind").textValue())
                || !"CFD".equals(doc.path("instrument_type").textValue())
                || !strategySha.equals(sha(doc, "frozen_strategy_sha256"))) {
            throw new IllegalArgumentException("Unsupported raw custody scope or frozen strategy mismatch");
        }
        long start = epoch(doc, "start_ms"), end = epoch(doc, "end_ms"), devEnd = epoch(doc, "development_end_ms");
        if (start >= end || end - start > MAX_WINDOW_MS || devEnd > start) {
            throw new IllegalArgumentException("Private UTC window is invalid, too large, or overlaps development");
        }
        sha(doc, "engine_sha256");
        sha(doc, "plan_sha256");
        sha(doc, "cost_sha256");
        return new ResearchPartition(field(doc, "venue"), field(doc, "source"), start, end, field(doc, "license"),
                field(doc, "clock"), field(doc, "calendar"), "CFD", sha(doc, "sha256"), sha(doc, "spec_sha256"),
                field(doc, "broker_symbol"), Map.of());
    }

    void verifyInputs(String plan, String spec, String engine, String costs) {
        if (!planSha.equals(plan) || !partition.specSha256().equals(spec)
                || !engineSha.equals(engine) || !costSha.equals(costs)) {
            throw new IllegalArgumentException("Private custody plan, instrument, engine, or cost digest mismatch");
        }
    }

    private static void stageNative(Path original, Path staged, String expected) throws IOException {
        var hash = CryptoHashUtils.newSha256();
        var envelope = new NativeTsvEnvelope();
        try (var in = Files.newInputStream(original, LinkOption.NOFOLLOW_LINKS);
             var out = Files.newOutputStream(staged, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[128 * 1024];
            long total = 0;
            for (int n; (n = in.read(buffer)) != -1;) {
                total += n;
                if (total > MAX_BYTES) throw new IOException("Private raw CSV exceeds 128 MiB limit");
                envelope.accept(buffer, n);
                hash.update(buffer, 0, n);
                out.write(buffer, 0, n);
            }
            if (total == 0 || !expected.equals(HexFormat.of().formatHex(hash.digest()))) {
                throw new IllegalArgumentException("Private raw CSV does not match custody digest");
            }
            envelope.finish();
        }
    }

    /** Reject a missing-side or otherwise ambiguous record before any normalized feed can repair it. */
    private static final class NativeTsvEnvelope {
        private static final String CORE = "<DATE>\t<TIME>\t<BID>\t<ASK>";
        private static final String EXTENDED = CORE + "\t<LAST>\t<VOLUME>";
        private static final Pattern DATE = Pattern.compile("[0-9]{4}\\.[0-9]{2}\\.[0-9]{2}");
        private static final Pattern TIME = Pattern.compile("[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,3})?");
        private static final Pattern PRICE = Pattern.compile("[0-9]{1,12}(?:\\.[0-9]{1,10})?");
        private final ByteArrayOutputStream line = new ByteArrayOutputStream(1024);
        private int columns;
        private int rows;

        void accept(byte[] source, int count) throws IOException {
            for (int i = 0; i < count; i++) {
                int value = Byte.toUnsignedInt(source[i]);
                if (value == '\n') {
                    verifyLine();
                } else {
                    if (line.size() >= 1024) throw new IOException("Private native TSV row exceeds line-length limit");
                    line.write(value);
                }
            }
        }

        void finish() throws IOException {
            if (line.size() > 0) verifyLine();
            if (rows == 0) throw new IOException("Private native TSV has no quotation records");
        }

        private void verifyLine() throws IOException {
            String value = line.toString(StandardCharsets.UTF_8);
            line.reset();
            if (value.endsWith("\r")) value = value.substring(0, value.length() - 1);
            if (columns == 0) {
                if (value.startsWith("\uFEFF")) value = value.substring(1);
                if (CORE.equals(value)) columns = 4;
                else if (EXTENDED.equals(value)) columns = 6;
                else if ((EXTENDED + "\t<FLAGS>").equals(value)) columns = 7;
                else throw new IOException("Expected the exact native MT5 TSV quotation header");
                return;
            }
            if (++rows > MAX_TICKS) throw new IOException("Private raw Tick count exceeds 500000");
            String[] parts = value.split("\t", -1);
            if (parts.length != columns || !DATE.matcher(parts[0]).matches() || !TIME.matcher(parts[1]).matches()
                    || !PRICE.matcher(parts[2]).matches() || !PRICE.matcher(parts[3]).matches()) {
                throw new IOException("Private native TSV requires original two-sided quotes: malformed row " + rows);
            }
        }
    }

    private static byte[] bytes(Path path, int limit) throws IOException {
        requireRegular(path);
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] contents = in.readNBytes(limit + 1);
            if (contents.length == 0 || contents.length > limit) throw new IOException("Invalid custody file size");
            return contents;
        }
    }

    private static void requireRegular(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing regular custody input");
    }

    private static String field(JsonNode doc, String key) {
        String value = doc.path(key).textValue();
        if (value == null || value.isBlank() || value.length() > 128 || value.contains("|")) {
            throw new IllegalArgumentException("Invalid raw custody field: " + key);
        }
        return value;
    }

    private static String sha(JsonNode doc, String key) {
        return requireSha(doc.path(key).textValue(), key);
    }

    private static String requireSha(String value, String key) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid digest for " + key);
        }
        return value;
    }

    private static long epoch(JsonNode doc, String key) {
        var value = doc.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() <= 0) {
            throw new IllegalArgumentException("Invalid UTC timestamp for " + key);
        }
        return value.asLong();
    }

    static void cleanup(Path folder, Path staged) throws IOException {
        Files.deleteIfExists(staged);
        Files.deleteIfExists(folder);
    }

    @Override public void close() throws IOException { cleanup(folder, csv); }

    Path csv() { return csv; }
    ResearchPartition partition() { return partition; }
    String registrationSha() { return registrationSha; }
    String signatureSha() { return signatureSha; }
    String keySha() { return keySha; }
    String strategySha() { return strategySha; }
    String costSha() { return costSha; }
    boolean fixture() { return fixture; }
}
