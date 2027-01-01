package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.common.util.AtomicFileUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Backs up a given corrupt file once. Later loads of the same bytes reuse the existing backup.
 */
final class CorruptFileBackup {

    private CorruptFileBackup() {}

    static Path backupOnceQuietly(Path target) {
        if (target == null || !Files.isRegularFile(target)) {
            return null;
        }
        try {
            byte[] content = Files.readAllBytes(target);
            Path abs = target.toAbsolutePath();
            Path parent = abs.getParent();
            String prefix = abs.getFileName() + ".corrupt.";
            if (parent != null && Files.isDirectory(parent)) {
                try (var listing = Files.list(parent)) {
                    Path existing = listing
                            .filter(path -> path.getFileName().toString().startsWith(prefix))
                            .filter(path -> sameBytes(path, content))
                            .findFirst()
                            .orElse(null);
                    if (existing != null) {
                        return existing;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall through to the shared backup helper.
        }
        return AtomicFileUtils.backupCorruptFileQuietly(target);
    }

    private static boolean sameBytes(Path path, byte[] expected) {
        try {
            return Files.isRegularFile(path) && Arrays.equals(expected, Files.readAllBytes(path));
        } catch (Exception ignored) {
            return false;
        }
    }
}
