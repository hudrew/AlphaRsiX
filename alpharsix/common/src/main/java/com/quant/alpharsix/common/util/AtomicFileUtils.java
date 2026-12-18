package com.quant.alpharsix.common.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Pure-JDK atomic file persistence helpers with cross-filesystem fallback and guaranteed temp cleanup.
 */
public final class AtomicFileUtils {

    private AtomicFileUtils() {}

    public static void writeBytesAtomic(Path target, byte[] content) throws IOException {
        Path parent = ensureParentDir(target);
        Path tmp = Files.createTempFile(parent, "." + target.getFileName() + ".", ".tmp");
        try {
            Files.write(tmp, content);
            moveAtomic(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static void writeStringAtomic(Path target, String content) throws IOException {
        writeBytesAtomic(target, (content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
    }

    public static void copyStreamAtomic(InputStream in, Path target) throws IOException {
        Path parent = ensureParentDir(target);
        Path tmp = Files.createTempFile(parent, "." + target.getFileName() + ".", ".upload");
        try {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomic(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static void copyFileAtomic(Path src, Path dst) throws IOException {
        Path parent = ensureParentDir(dst);
        Path tmp = Files.createTempFile(parent, "." + dst.getFileName() + ".", ".tmp");
        try {
            Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomic(tmp, dst);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Publication pointer: do not fall back to a move with weaker guarantees. */
    public static void moveStrictAtomic(Path src, Path dst) throws IOException {
        Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public static void moveAtomic(Path src, Path dst) throws IOException {
        try {
            moveStrictAtomic(src, dst);
        } catch (IOException atomicFallback) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Preserves an unreadable/corrupted config file beside the original path so subsequent saves never silently erase it.
     * Returns the backup path if created, or {@code null} if the source did not exist or backup failed.
     */
    public static Path backupCorruptFileQuietly(Path target) {
        if (target == null || !Files.isRegularFile(target)) {
            return null;
        }
        try {
            Path abs = target.toAbsolutePath();
            Path parent = abs.getParent();
            String backupName = abs.getFileName() + ".corrupt." + System.currentTimeMillis();
            Path backup = parent != null ? parent.resolve(backupName) : Path.of(backupName);
            Files.copy(abs, backup, StandardCopyOption.REPLACE_EXISTING);
            return backup;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Path ensureParentDir(Path target) throws IOException {
        Path abs = target.toAbsolutePath();
        Path parent = abs.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
            return parent;
        }
        return Path.of(".").toAbsolutePath();
    }
}
