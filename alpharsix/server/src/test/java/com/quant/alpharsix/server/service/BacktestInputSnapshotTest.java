package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BacktestInputSnapshotTest {

    @Test
    void manifestTracksStagedBytesAndIgnoresRunDirectoryAndMapOrder(@TempDir Path root) throws Exception {
        Path incoming = Files.writeString(root.resolve("uploads.csv"), "original");
        Map<String, Object> settings = Map.of("sourceMode", "CSV", "engineConfigHash", "test");
        String first;
        Path stage;
        try (var snapshot = new BacktestInputSnapshot(root)) {
            Path frozen = snapshot.copyRequired(incoming, "XAUUSD_ticks.csv");
            stage = snapshot.directory();
            Files.writeString(incoming, "modified"); // Same length, different content.
            assertEquals("original", Files.readString(frozen));
            first = snapshot.writeManifest(root.resolve("run-one"), settings);
            var manifest = JsonYamlUtils.jsonMapper().readTree(root.resolve("run-one/inputs_manifest.json").toFile());
            assertEquals(CryptoHashUtils.sha256Hex("original"),
                    manifest.at("/inputs/files/XAUUSD_ticks.csv/sha256").asText());
            assertFalse(Files.readString(root.resolve("run-one/inputs_manifest.json")).contains(root.toString()));
            assertEquals(first, snapshot.writeManifest(root.resolve("run-two"),
                    Map.of("engineConfigHash", "test", "sourceMode", "CSV")));
        }
        assertFalse(Files.exists(stage));
        try (var snapshot = new BacktestInputSnapshot(root)) {
            snapshot.copyRequired(incoming, "XAUUSD_ticks.csv");
            assertNotEquals(first, snapshot.writeManifest(root.resolve("run-three"), settings));
        }
    }
}
