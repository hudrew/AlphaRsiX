package com.quant.alpharsix.server.service;

import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.common.util.AtomicFileUtils;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/** One job's private, stable CSV inputs and content-based manifest. */
final class BacktestInputSnapshot implements AutoCloseable {

    private final Path directory;
    private final Map<String, InputFile> files = new TreeMap<>();

    BacktestInputSnapshot(Path outputDir) throws IOException {
        directory = Files.createTempDirectory(outputDir, ".backtest-inputs-");
    }

    Path copyRequired(Path source, String fileName) throws IOException {
        String key = SafePathUtils.sanitizeSegment(fileName);
        Path target = directory.resolve(key);
        // Opening once also prevents an atomic replacement of the uploaded path during the copy
        // from silently changing the bytes used by the running backtest.
        try (var input = Files.newInputStream(source)) {
            Files.copy(input, target);
        }
        files.put(key, new InputFile(Files.size(target), CryptoHashUtils.sha256Hex(target)));
        return target;
    }

    Path directory() {
        return directory;
    }

    String writeManifest(Path archive, Map<String, Object> settings) throws IOException {
        Map<String, Object> inputs = Map.of(
                "schemaVersion", 1,
                "scope", "MARKET_AND_ENGINE_INPUTS",
                "settings", settings,
                "files", Map.copyOf(files)
        );
        var mapper = JsonYamlMappers.orderedJson();
        String digest = CryptoHashUtils.sha256Hex(mapper.writeValueAsBytes(inputs));
        AtomicFileUtils.writeStringAtomic(archive.resolve("inputs_manifest.json"),
                mapper.writeValueAsString(Map.of("inputFingerprint", digest, "inputs", inputs)));
        return digest;
    }

    @Override
    public void close() throws IOException {
        SafePathUtils.deleteDirectoryRecursive(directory);
    }

    record InputFile(long sizeBytes, String sha256) {}
}
