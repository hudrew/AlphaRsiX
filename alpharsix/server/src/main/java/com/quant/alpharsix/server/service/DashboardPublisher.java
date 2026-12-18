package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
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
import java.util.UUID;

/** Publishes completed live exports. The authenticated dashboard mount itself never moves. */
@Slf4j
final class DashboardPublisher {
    private static final long GRACE_MS = Duration.ofMinutes(10).toMillis();

    private DashboardPublisher() {}

    static void publish(Path stage, Path output) throws IOException {
        Path source = stage.resolve("dashboard_data");
        var manifest = DashboardPublicationValidator.validate(source);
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
