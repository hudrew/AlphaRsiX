package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.util.AtomicFileUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Publishes completed live exports. The authenticated dashboard mount itself never moves. */
@Slf4j
final class DashboardPublisher {
    private static final List<String> CORE = List.of("matrix_snapshots", "indicators_radar",
            "alerts_live", "alert_quality", "cross_symbol_analytics", "ai_attribution");
    private static final long GRACE_MS = Duration.ofMinutes(10).toMillis();

    private DashboardPublisher() {}

    static void publish(Path stage, Path output) throws IOException {
        Path source = stage.resolve("dashboard_data");
        ObjectNode manifest = validate(source);
        String id = UUID.randomUUID().toString().replace("-", "");
        manifest.put("generation", id);
        Path dashboard = output.resolve("dashboard_data");
        Path versions = dashboard.resolve(DashboardGeneration.GENERATIONS);
        Files.createDirectories(versions);
        if (Files.isSymbolicLink(dashboard) || Files.isSymbolicLink(versions)) {
            throw new IOException("Dashboard publication must not target a symlink");
        }
        Path nextPointer = stage.resolve(DashboardGeneration.POINTER);
        JsonYamlUtils.jsonMapper().writeValue(nextPointer.toFile(), manifest);
        Path version = versions.resolve(id);
        // Start the old generation's grace period at retirement, not when it first became active.
        Path previous = DashboardGeneration.active(output);
        var now = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis());
        if (versions.equals(previous.getParent())) Files.setLastModifiedTime(previous, now);
        Files.setLastModifiedTime(source, now);
        AtomicFileUtils.moveStrictAtomic(source, version);
        try {
            AtomicFileUtils.moveStrictAtomic(nextPointer, dashboard.resolve(DashboardGeneration.POINTER));
        } catch (IOException failure) {
            try {
                SafePathUtils.deleteDirectoryRecursive(version);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        prune(versions, version);
    }

    private static ObjectNode validate(Path source) throws IOException {
        try (var paths = Files.walk(source)) {
            if (paths.anyMatch(p -> !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("Invalid file in staged dashboard");
            }
        }
        JsonNode manifest = read(source.resolve("manifest.json"));
        if (!(manifest instanceof ObjectNode object) || manifest.path("runId").asText().isBlank()
                || !manifest.path("symbols").isArray() || manifest.path("symbols").isEmpty()) {
            throw new IOException("Incomplete staged dashboard manifest");
        }
        String run = manifest.path("runId").asText();
        for (String file : CORE) {
            if (!run.equals(read(source.resolve(file + ".json")).path("runId").asText())) {
                throw new IOException("Staged dashboard run mismatch: " + file);
            }
        }
        for (JsonNode entry : manifest.path("symbols")) validateSymbol(source, entry);
        return object;
    }

    private static void validateSymbol(Path source, JsonNode entry) throws IOException {
        String symbol = entry.path("symbol").asText();
        if (!symbol.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}") || !entry.path("microSlices").isArray()) {
            throw new IOException("Invalid staged chart catalog");
        }
        Path dir = source.resolve(symbol);
        requireFile(dir.resolve("metrics_summary.json"));
        requireFile(dir.resolve("ai_assessments.json"));
        for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) requireFile(dir.resolve(tf.name() + "_bars_all.json"));
        for (JsonNode slice : entry.path("microSlices")) {
            String day = slice.asText();
            if (!day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw new IOException("Invalid chart slice");
            requireFile(dir.resolve("MICRO_bars_" + day + ".json"));
        }
    }

    private static JsonNode read(Path path) throws IOException {
        requireFile(path);
        JsonNode node = JsonYamlUtils.jsonMapper().readTree(path.toFile());
        if (node == null || !node.isObject()) throw new IOException("Invalid dashboard JSON: " + path.getFileName());
        return node;
    }

    private static void requireFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) == 0) {
            throw new IOException("Missing dashboard asset: " + path.getFileName());
        }
    }

    private static void prune(Path versions, Path active) {
        long cutoff = System.currentTimeMillis() - GRACE_MS;
        try (var entries = Files.list(versions)) {
            var retired = entries.filter(p -> !p.equals(active)
                            && DashboardGeneration.ID.matcher(p.getFileName().toString()).matches()
                            && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.comparingLong(DashboardPublisher::modified).reversed()).toList();
            // Preserve at least one previously published generation and accommodate normal in-flight requests.
            for (Path candidate : retired.stream().skip(1).toList()) {
                if (modified(candidate) < cutoff) SafePathUtils.deleteDirectoryRecursive(candidate);
            }
        } catch (IOException ex) {
            log.warn("Could not prune retired dashboard generations: {}", ex.getMessage());
        }
    }

    private static long modified(Path dir) {
        try {
            return Files.getLastModifiedTime(dir, LinkOption.NOFOLLOW_LINKS).toMillis();
        } catch (IOException ex) {
            return Long.MAX_VALUE;
        }
    }
}
