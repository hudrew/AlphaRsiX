package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.util.List;
import java.util.Map;

import static com.quant.alpharsix.server.service.ResearchInputReadiness.Status.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ResearchInputReadinessTest {
    private static final String PLAN = "a".repeat(64);
    private static final List<String> FILES = List.of("XAUUSD.bin", "XAUUSD.features.json", "labels.json", "ledger.json");

    @Test
    void validatesRegisteredManifestAndStreamsAllArtifacts(@TempDir Path input) throws Exception {
        secure(input);
        var checker = new ResearchInputReadiness(input.toString());
        var fixture = fixture(input, "TRAIN");
        assertEquals(READY, checker.check(fixture.identity));
        Files.writeString(fixture.dir.resolve("XAUUSD.bin"), "altered");
        assertEquals(ARTIFACT_MISMATCH, checker.check(fixture.identity));
        Files.delete(fixture.dir.resolve("labels.json"));
        Files.writeString(fixture.dir.resolve("XAUUSD.bin"), "fixture");
        assertEquals(ARTIFACT_MISSING, checker.check(fixture.identity));
        Files.writeString(fixture.dir.resolve("manifest.json"), "{}");
        assertEquals(MANIFEST_MISMATCH, checker.check(fixture.identity));
        Files.delete(fixture.dir.resolve("manifest.json"));
        assertEquals(MANIFEST_MISSING, checker.check(fixture.identity));
    }

    @Test
    void rejectsWrongPlanHoldoutAndMissingMount(@TempDir Path input) throws Exception {
        secure(input);
        var checker = new ResearchInputReadiness(input.toString());
        var holdoutMetadataOnly = fixture(input, "HOLDOUT");
        assertEquals(MANIFEST_MISMATCH, checker.check(holdoutMetadataOnly.identity));
        var train = fixture(input, "TRAIN");
        assertEquals(MANIFEST_MISMATCH, checker.check(identity(train.dir.getFileName().toString(), "b".repeat(64))));
        assertEquals(BUNDLE_NOT_MOUNTED, checker.check(identity("c".repeat(64), PLAN)));
        assertEquals(INPUT_NOT_CONFIGURED, new ResearchInputReadiness("").check(train.identity));
    }

    @Test
    void refusesLinksEvenWhenTheirTargetBytesWouldMatch(@TempDir Path input) throws Exception {
        secure(input);
        var fixture = fixture(input, "TRAIN");
        var label = fixture.dir.resolve("labels.json");
        Files.delete(label);
        Files.createSymbolicLink(label, fixture.dir.resolve("ledger.json"));
        assertEquals(INPUT_UNREADABLE, new ResearchInputReadiness(input.toString()).check(fixture.identity));
    }

    private static void secure(Path directory) throws Exception {
        try (var stream = Files.newDirectoryStream(directory)) {
            assumeTrue(stream instanceof SecureDirectoryStream<?>);
        }
    }

    private static JsonNode identity(String input, String plan) {
        return JsonYamlUtils.jsonMapper().valueToTree(Map.of("input", input, "plan", plan, "symbols", List.of("XAUUSD")));
    }

    private static Fixture fixture(Path root, String classification) throws Exception {
        var json = JsonYamlUtils.jsonMapper();
        String sum = CryptoHashUtils.sha256Hex("fixture");
        var files = json.createObjectNode();
        for (String name : FILES) files.put(name, sum);
        byte[] manifest = json.writeValueAsBytes(Map.of("schema", 1, "classification", classification,
                "plan_file", "pilot.yaml", "config", Map.of("pilot.yaml", PLAN),
                "plan", Map.of("symbols", List.of("XAUUSD")), "files", files));
        String sha = CryptoHashUtils.sha256Hex(manifest);
        Path dir = Files.createDirectory(root.resolve(sha));
        Files.write(dir.resolve("manifest.json"), manifest);
        for (String name : FILES) Files.writeString(dir.resolve(name), "fixture");
        return new Fixture(dir, identity(sha, PLAN));
    }

    record Fixture(Path dir, JsonNode identity) {}
}
