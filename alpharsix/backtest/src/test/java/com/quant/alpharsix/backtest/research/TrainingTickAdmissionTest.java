package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import static org.junit.jupiter.api.Assertions.*;

class TrainingTickAdmissionTest {
    @TempDir Path temp;
    private final String spec = "c".repeat(64);
    private Path input;
    private Path keyFile;
    private Path raw;
    private KeyPair keys;
    private ObjectNode proof;

    @BeforeEach void fixture() throws Exception {
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        input = Files.createDirectory(temp.resolve("untrusted"));
        keyFile = Files.write(temp.resolve("trusted.der"), keys.getPublic().getEncoded());
        raw = Files.writeString(input.resolve("XAUUSD.csv"), "synthetic test bytes\n");
        proof = new ObjectMapper().createObjectNode()
                .put("venue","TEST").put("source","FIXTURE").put("license","fixture")
                .put("symbol","XAUUSD").put("split","TRAIN").put("kind","ORIGINAL_BID_ASK")
                .put("sha256",CryptoHashUtils.sha256Hex(raw)).put("spec_sha256",spec)
                .put("clock","US_DST_EET").put("calendar","NY_17_V2").put("instrument_type","SPOT")
                .put("start_ms",1000).put("end_ms",2000).put("holdout_start_ms",3000);
    }

    @Test void trustedProofStagesExactBytesAndCleansUp() throws Exception {
        sign(proof, keys);
        Path snapshot;
        try (var opened = attempt()) {
            snapshot = opened.csv();
            assertEquals(CryptoHashUtils.sha256Hex(raw), opened.partition().rawSha256());
            Files.writeString(raw, "replaced after verification");
            assertEquals("synthetic test bytes\n", Files.readString(snapshot));
            assertEquals(CryptoHashUtils.sha256Hex(input.resolve("XAUUSD.json")), opened.proofHash());
        }
        assertFalse(Files.exists(snapshot));
        assertFalse(Files.exists(snapshot.getParent()));
    }

    @Test void noFallbackForMissingOrInputSuppliedRegistrar() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> TrainingTickAdmission.Registrar.load(input, null));
        var selfDeclared = Files.write(input.resolve("attacker.der"), keys.getPublic().getEncoded());
        assertThrows(IllegalArgumentException.class,
                () -> TrainingTickAdmission.Registrar.load(input, selfDeclared.toString()));
        Files.write(input.resolve("XAUUSD.json"), new ObjectMapper().writeValueAsBytes(proof));
        assertThrows(IOException.class, this::attempt);
    }

    @Test void wrongSignerAndMetadataTamperingAreRejected() throws Exception {
        sign(proof, KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        assertThrows(IllegalArgumentException.class, this::attempt);
        sign(proof, keys);
        Files.write(input.resolve("XAUUSD.json"), new ObjectMapper().writeValueAsBytes(proof.put("venue","FORGED")));
        assertThrows(IllegalArgumentException.class, this::attempt);
    }

    @Test void mutatedCsvIsRejectedEvenWithValidSignedMetadata() throws Exception {
        sign(proof, keys);
        Files.writeString(raw, "tampered quote bytes");
        assertThrows(IllegalArgumentException.class, this::attempt);
    }

    @Test void wrongSplitAndReconstructedTickAreRejectedBeforeOpeningCsv() throws Exception {
        Files.delete(raw);
        sign(proof.deepCopy().put("split","HOLDOUT"), keys);
        assertThrows(IllegalArgumentException.class, this::attempt);
        sign(proof.deepCopy().put("kind","M1_RECONSTRUCTED"), keys);
        assertThrows(IllegalArgumentException.class, this::attempt);
        sign(proof.deepCopy().put("symbol","EURUSD"), keys);
        assertThrows(IllegalArgumentException.class, this::attempt);
    }

    @Test void requiresExplicitContractTypeAndBrokerSymbolForCfd() throws Exception {
        var missingType = proof.deepCopy();
        missingType.remove("instrument_type");
        sign(missingType, keys);
        assertThrows(IllegalArgumentException.class, this::attempt);
        sign(proof.put("instrument_type", "CFD"), keys);
        assertThrows(IllegalArgumentException.class, this::attempt);
        sign(proof.put("broker_symbol", "XAUUSD.s"), keys);
        try (var admitted = attempt()) {
            assertEquals("CFD", admitted.partition().instrumentType());
            assertEquals("XAUUSD.s", admitted.partition().brokerSymbol());
            assertTrue(admitted.partition().warmupSha256().isEmpty());
            var stray = Files.createDirectory(input.resolve("warmup")).resolve("XAUUSD_H1.csv");
            Files.writeString(stray, "unregistered warmup");
            assertEquals(0, ResearchWarmupLoader.seedFromTrainPartition(input, "XAUUSD",
                    admitted.partition(), new java.util.HashMap<>(), bar -> fail("Ignored warmup was seeded")));
        }
    }

    @Test void opensslEd25519ProofStagesExactBytes() throws Exception {
        try {
            openssl("version");
        } catch (IOException unavailable) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "OpenSSL not on PATH");
        }
        Path key = temp.resolve("fixture.pem");
        openssl("genpkey", "-algorithm", "ED25519", "-out", key.toString());
        openssl("pkey", "-in", key.toString(), "-pubout", "-outform", "DER", "-out", keyFile.toString());
        byte[] proofBytes = new ObjectMapper().writeValueAsBytes(proof);
        Files.write(input.resolve("XAUUSD.json"), proofBytes);
        var payload = new java.io.ByteArrayOutputStream();
        payload.write("AlphaRsiX/TRAIN-TICK/v1\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        payload.write(proofBytes);
        Path message = Files.write(temp.resolve("payload"), payload.toByteArray());
        Path detached = input.resolve("XAUUSD.json.sig");
        openssl("pkeyutl", "-sign", "-inkey", key.toString(), "-rawin", "-in", message.toString(),
                "-out", detached.toString());
        assertEquals(64L, Files.size(detached));
        try (var admitted = attempt()) {
            assertEquals(CryptoHashUtils.sha256Hex(raw), admitted.partition().rawSha256());
        }
    }

    private static void openssl(String... arguments) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add("openssl");
        command.addAll(java.util.List.of(arguments));
        var process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS), "OpenSSL timed out");
        assertEquals(0, process.exitValue(), "OpenSSL command failed");
    }


    private TrainingTickAdmission attempt() throws Exception {
        return TrainingTickAdmission.stage(input, "XAUUSD", spec,
                TrainingTickAdmission.Registrar.load(input, keyFile.toString()));
    }

    private void sign(ObjectNode node, KeyPair pair) throws Exception {
        byte[] content = new ObjectMapper().writeValueAsBytes(node);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(TrainingTickAdmission.SIGNATURE_DOMAIN);
        signer.update(content);
        Files.write(input.resolve("XAUUSD.json"), content);
        Files.write(input.resolve("XAUUSD.json.sig"), signer.sign());
    }
}
