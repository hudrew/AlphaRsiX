package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SealedResearchReceiptCliTest {
    @TempDir Path dir;
    final UUID workspace = UUID.randomUUID(), task = UUID.randomUUID(), version = UUID.randomUUID();
    final String input = "a".repeat(64), plan = "b".repeat(64), worker = "c".repeat(64);

    @Test void privateCliDispatchesOnlyTheSignedFullWorkerInventory() throws Exception {
        try (var directory = Files.newDirectoryStream(dir)) {
            assumeTrue(directory instanceof SecureDirectoryStream<?>);
        }
        Path bundle = Files.createDirectories(dir.resolve(workspace.toString()).resolve(task.toString()).resolve("2"));
        var inventory = names();
        for (String name : inventory.keySet()) {
            inventory.put(name, CryptoHashUtils.sha256Hex(Files.writeString(bundle.resolve(name), "test " + name)));
        }
        String registeredInput = inventory.get("manifest.json");
        var args = fixture(document(inventory, registeredInput));
        UUID completed = SealedResearchReceiptCli.run(args, config(), (root, bytes, url, role, pass) ->
                (fp, seal) -> {
                    assertEquals(worker, fp);
                    assertEquals("dev_verifier", role);
                    assertEquals(version, seal.version());
                    assertEquals(workspace, seal.attempt().workspaceId());
                    var verified = new IndependentResearchArtifactVerifier(root, bytes, false)
                            .verify(seal.attempt(), seal.inventory());
                    assertEquals(10, verified.digests().size());
                    assertArrayEquals(Files.readAllBytes(bundle.resolve("summary.json")), verified.exactSummary());
                    return task;
                });
        assertEquals(task, completed);
        Files.writeString(bundle.resolve("manifest.json"), "swapped input");
        assertThrows(IOException.class, () -> SealedResearchReceiptCli.run(args, config(),
                (root, bytes, url, role, pass) -> (fp, seal) ->
                        new IndependentResearchArtifactVerifier(root, bytes, false)
                                .verify(seal.attempt(), seal.inventory()).attempt().taskId()));
    }

    @Test void defaultOffAndTamperedEnvelopeNeverOpenDatabase() throws Exception {
        var args = fixture(document(names(), input));
        assertThrows(IllegalStateException.class, () -> SealedResearchReceiptCli.run(args, Map.of(), neverOpen()));
        Files.writeString(Path.of(args[0]), "{}");
        assertThrows(IOException.class, () -> SealedResearchReceiptCli.run(args, config(), neverOpen()));
    }

    @Test void independentlySignedButWrongInputAndLegacyInventoryNeverOpenDatabase() throws Exception {
        var wrong = names();
        wrong.put("manifest.json", "d".repeat(64));
        String[] args = fixture(document(wrong, input));
        assertThrows(IOException.class, () -> SealedResearchReceiptCli.run(args, config(), neverOpen()));
        wrong.remove("manifest.json");
        fixture(document(wrong, input));
        assertThrows(IOException.class, () -> SealedResearchReceiptCli.run(args, config(), neverOpen()));
    }

    private SealedResearchReceiptCli.OpenCompletion neverOpen() {
        return (a, b, c, d, e) -> fail("untrusted input must not open database");
    }

    private Map<String, String> names() {
        var result = new LinkedHashMap<String, String>();
        for (var name : List.of("checksums.json", "manifest.json", "folds.json", "features.parquet",
                "labels.parquet", "ledger.parquet", "groups.parquet", "curves.parquet", "summary.json", "report.md")) {
            result.put(name, input);
        }
        return result;
    }

    private byte[] document(Map<String, String> inventory, String inputHash) throws IOException {
        return JsonYamlUtils.jsonMapper().writeValueAsBytes(Map.of(
                "workspace", workspace, "task", task, "epoch", 2, "seal", version,
                "plan", plan, "input", inputHash, "symbols", List.of("XAUUSD"), "inventory", inventory));
    }

    private String[] fixture(byte[] doc) throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(SealedResearchReceiptCli.DOMAIN);
        signer.update(doc);
        Files.write(dir.resolve("pinned.der"), key.getPublic().getEncoded());
        Path env = Files.write(dir.resolve("seal.json"), doc);
        Path sig = Files.write(dir.resolve("seal.sig"), signer.sign());
        return new String[] {env.toString(), sig.toString()};
    }

    private Map<String, String> config() {
        return Map.of("ALPHARSIX_SEALED_RECEIPT_ENABLED", "true",
                "ALPHARSIX_SEALED_REGISTRAR_PUBLIC_KEY", dir.resolve("pinned.der").toString(),
                "ALPHARSIX_SEALED_WORKER_FINGERPRINT", worker,
                "ALPHARSIX_SEALED_STORE", dir.toString(),
                "ALPHARSIX_SEALED_JDBC_URL", "jdbc:postgresql://127.0.0.1/mock",
                "ALPHARSIX_SEALED_DB_USER", "dev_verifier",
                "ALPHARSIX_SEALED_DB_PASSWORD", "dummy-test-value");
    }
}
