package com.quant.alpharsix.server.framework.util;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.util.AtomicFileUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Reusable filesystem safety utilities: path traversal guard, CSV filename sanitization, and atomic writes.
 */
public final class SafePathUtils {

    private SafePathUtils() {}

    public static String sanitizeSegment(String segment) {
        if (segment == null || segment.isBlank() || ".".equals(segment.trim())
                || segment.contains("..") || segment.contains("/") || segment.contains("\\")) {
            throw new BizException(ErrorCode.INVALID_FILE_PATH, "Invalid path identifier: " + segment);
        }
        return segment.trim();
    }

    public static String sanitizeCsvFilename(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.INVALID_FILE_PATH, "文件名不能为空");
        }
        String name = Path.of(raw.trim()).getFileName().toString();
        if (!name.matches("[A-Za-z0-9_.-]+\\.[cC][sS][vV]")) {
            throw new BizException(ErrorCode.INVALID_FILE_PATH, "仅允许上传合法英文/数字命名的 .csv 文件: " + name);
        }
        return name;
    }

    public static Path resolveInside(Path baseDir, String childName) {
        Path normBase = baseDir.normalize();
        Path resolved = normBase.resolve(childName).normalize();
        if (!resolved.startsWith(normBase)) {
            throw new BizException(ErrorCode.INVALID_FILE_PATH, "非法文件路径: " + childName);
        }
        return resolved;
    }

    /** Opens an absolute directory through anchored handles, refusing symlinks in every component. */
    public static SecureDirectoryStream<Path> openSecureDirectory(Path directory) throws IOException {
        Path absolute = directory.toAbsolutePath().normalize();
        var root = Files.newDirectoryStream(absolute.getRoot());
        if (!(root instanceof SecureDirectoryStream<Path> current)) {
            root.close();
            throw new IOException("Filesystem does not support secure directory traversal");
        }
        try {
            for (Path name : absolute) {
                var parent = current;
                current = parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS);
                parent.close();
            }
            return current;
        } catch (IOException | RuntimeException ex) {
            try {
                current.close();
            } catch (IOException closing) {
                ex.addSuppressed(closing);
            }
            throw ex;
        }
    }

    public static void writeStringAtomic(Path target, String content) throws IOException {
        AtomicFileUtils.writeStringAtomic(target, content);
    }

    public static void copyStreamAtomic(InputStream in, Path target) throws IOException {
        AtomicFileUtils.copyStreamAtomic(in, target);
    }

    public static void copyFileAtomic(Path src, Path dst) throws IOException {
        AtomicFileUtils.copyFileAtomic(src, dst);
    }

    public static void moveAtomic(Path src, Path dst) throws IOException {
        AtomicFileUtils.moveAtomic(src, dst);
    }

    public static void copyDirectoryRecursive(Path src, Path dst) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : walk.toList()) {
                Path target = dst.resolve(src.relativize(p));
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    public static void deleteDirectoryRecursive(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
