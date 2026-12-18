package com.quant.alpharsix.backtest.report;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static com.quant.alpharsix.ai.util.JsonYamlMappers.json;

/** Resolves the current immutable dashboard directory once at the start of a read. */
public final class DashboardGeneration {
    public static final String POINTER = "active_manifest.json";
    public static final String GENERATIONS = "generations";
    public static final Pattern ID = Pattern.compile("[0-9a-f]{32}");

    private DashboardGeneration() {}

    public static Path active(Path output, Path legacy) throws IOException {
        Path dashboard = output.resolve("dashboard_data");
        Path pointer = dashboard.resolve(POINTER);
        JsonNode manifest;
        try (var input = Files.newInputStream(pointer, LinkOption.NOFOLLOW_LINKS)) {
            manifest = json().readTree(input);
        } catch (NoSuchFileException absent) {
            return legacy;
        }
        String id = manifest == null ? "" : manifest.path("generation").asText();
        if (!ID.matcher(id).matches()) throw new IOException("Invalid active dashboard generation");
        Path versions = dashboard.resolve(GENERATIONS);
        Path generation = versions.resolve(id);
        if (!Files.isDirectory(versions, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(generation, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Active dashboard generation is missing");
        }
        return generation;
    }

    public static Path active(Path output) throws IOException {
        return active(output, output.resolve("dashboard_data"));
    }
}
