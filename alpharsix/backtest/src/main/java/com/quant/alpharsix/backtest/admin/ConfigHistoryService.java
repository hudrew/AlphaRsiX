package com.quant.alpharsix.backtest.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * YAML Configuration Version Snapshot & One-Click Reversible Rollback Service (F9).
 * Stores timestamped backups under config/.history/ before every config mutation.
 */
public final class ConfigHistoryService {
    private static final Logger log = LoggerFactory.getLogger(ConfigHistoryService.class);
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneOffset.UTC);
    private static final int MAX_SNAPSHOTS_PER_FILE = 30;

    private final Path historyDir;
    private final Map<String, Path> managedConfigs;
    private final Object lock = new Object();

    public ConfigHistoryService(Path configDir, Map<String, Path> managedConfigs) {
        this.historyDir = configDir.resolve(".history");
        this.managedConfigs = new LinkedHashMap<>(managedConfigs);
    }

    public Map<String, String> managedConfigFiles() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Path> e : managedConfigs.entrySet()) {
            out.put(e.getKey(), e.getValue().getFileName().toString());
        }
        return out;
    }

    /**
     * Snapshots the current file on disk BEFORE overwriting it. Never throws to disrupt config writes.
     */
    public String snapshotBeforeWrite(String configKey, String reason) {
        Path target = managedConfigs.get(configKey);
        if (target == null || !Files.exists(target)) {
            return null;
        }
        synchronized (lock) {
            try {
                Files.createDirectories(historyDir);
                byte[] bytes = Files.readAllBytes(target);
                String hash8 = sha256Short(bytes);
                String ts = TS_FMT.format(Instant.now());
                String safeReason = (reason == null || reason.isBlank()) ? "update"
                        : reason.replaceAll("[^A-Za-z0-9_-]", "").toLowerCase(Locale.ROOT);
                if (safeReason.length() > 18) safeReason = safeReason.substring(0, 18);
                String snapName = configKey + "__" + ts + "__" + hash8 + "__" + safeReason + ".yaml.bak";
                Path dest = historyDir.resolve(snapName);
                Files.write(dest, bytes);
                pruneOldSnapshotsLocked(configKey);
                return snapName;
            } catch (Exception ex) {
                log.warn("Failed to snapshot config {}: {}", configKey, ex.getMessage());
                return null;
            }
        }
    }

    public List<Map<String, Object>> listHistory(String configKeyFilter) {
        synchronized (lock) {
            if (!Files.exists(historyDir)) return List.of();
            String filter = configKeyFilter == null ? "" : configKeyFilter.trim();
            List<Map<String, Object>> list = new ArrayList<>();
            try (Stream<Path> s = Files.list(historyDir)) {
                List<Path> files = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".yaml.bak"))
                        .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                        .toList();
                for (Path p : files) {
                    String name = p.getFileName().toString();
                    String[] parts = name.replace(".yaml.bak", "").split("__");
                    String key = parts.length > 0 ? parts[0] : "unknown";
                    if (!filter.isEmpty() && !"ALL".equalsIgnoreCase(filter) && !filter.equalsIgnoreCase(key)) {
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("snapshotId", name);
                    item.put("configKey", key);
                    item.put("fileName", managedConfigs.containsKey(key) ? managedConfigs.get(key).getFileName().toString() : key);
                    item.put("timestampLabel", parts.length > 1 ? parts[1] : "--");
                    item.put("sha256Short", parts.length > 2 ? parts[2] : "--");
                    item.put("reason", parts.length > 3 ? parts[3] : "update");
                    item.put("sizeBytes", Files.size(p));
                    item.put("lastModifiedUtcMs", Files.getLastModifiedTime(p).toMillis());
                    list.add(item);
                }
            } catch (IOException ex) {
                log.warn("Failed to list config history: {}", ex.getMessage());
            }
            return list;
        }
    }

    public Map<String, Object> diffWithCurrent(String snapshotId) throws IOException {
        Path snapPath = resolveSnapshotSafe(snapshotId);
        String key = extractConfigKey(snapshotId);
        Path currentPath = managedConfigs.get(key);
        if (currentPath == null) {
            throw new IllegalArgumentException("未受管的配置键: " + key);
        }
        String snapContent = Files.readString(snapPath, StandardCharsets.UTF_8);
        String curContent = Files.exists(currentPath) ? Files.readString(currentPath, StandardCharsets.UTF_8) : "";
        String[] sLines = snapContent.split("\\R");
        String[] cLines = curContent.split("\\R");
        int maxLen = Math.max(sLines.length, cLines.length);
        List<Map<String, Object>> changedLines = new ArrayList<>();
        for (int i = 0; i < maxLen; i++) {
            String sl = i < sLines.length ? sLines[i] : "";
            String cl = i < cLines.length ? cLines[i] : "";
            if (!sl.equals(cl)) {
                changedLines.add(Map.of("line", i + 1, "snapshot", sl, "current", cl));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshotId", snapshotId);
        out.put("configKey", key);
        out.put("fileName", currentPath.getFileName().toString());
        out.put("identical", changedLines.isEmpty());
        out.put("changedLineCount", changedLines.size());
        out.put("changedLines", changedLines.size() > 120 ? changedLines.subList(0, 120) : changedLines);
        out.put("snapshotContent", snapContent);
        out.put("currentContent", curContent);
        return out;
    }

    public Map<String, Object> rollback(String snapshotId) throws IOException {
        synchronized (lock) {
            Path snapPath = resolveSnapshotSafe(snapshotId);
            String key = extractConfigKey(snapshotId);
            Path targetPath = managedConfigs.get(key);
            if (targetPath == null) {
                throw new IllegalArgumentException("未受管的配置键: " + key);
            }
            // Snapshot current before overwriting so rollback itself is 100% reversible
            String safetyBackup = snapshotBeforeWrite(key, "pre_rollback");
            byte[] restoreBytes = Files.readAllBytes(snapPath);
            if (targetPath.getParent() != null) {
                Files.createDirectories(targetPath.getParent());
            }
            Path tmp = targetPath.getParent().resolve("." + targetPath.getFileName() + ".rollback_" + System.nanoTime());
            Files.write(tmp, restoreBytes);
            try {
                Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ex) {
                Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("Rolled back config [{}] ({}) to snapshot {} (pre-rollback backup: {})",
                    key, targetPath.getFileName(), snapshotId, safetyBackup);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("rolledBack", true);
            res.put("configKey", key);
            res.put("fileName", targetPath.getFileName().toString());
            res.put("restoredSnapshotId", snapshotId);
            res.put("safetyBackupId", safetyBackup != null ? safetyBackup : "");
            return res;
        }
    }

    private void pruneOldSnapshotsLocked(String configKey) throws IOException {
        try (Stream<Path> s = Files.list(historyDir)) {
            List<Path> matching = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().startsWith(configKey + "__"))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .toList();
            for (int i = MAX_SNAPSHOTS_PER_FILE; i < matching.size(); i++) {
                Files.deleteIfExists(matching.get(i));
            }
        }
    }

    private Path resolveSnapshotSafe(String snapshotId) {
        if (snapshotId == null || !snapshotId.matches("[A-Za-z0-9_.-]+\\.yaml\\.bak")) {
            throw new IllegalArgumentException("非法的快照 ID: " + snapshotId);
        }
        Path p = historyDir.resolve(snapshotId).normalize();
        if (!p.startsWith(historyDir.normalize()) || !Files.exists(p)) {
            throw new IllegalArgumentException("配置快照不存在: " + snapshotId);
        }
        return p;
    }

    private static String extractConfigKey(String snapshotId) {
        int idx = snapshotId.indexOf("__");
        if (idx <= 0) throw new IllegalArgumentException("无法解析快照配置键: " + snapshotId);
        return snapshotId.substring(0, idx);
    }

    private static String sha256Short(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data)).substring(0, 8);
        } catch (Exception ex) {
            return "00000000";
        }
    }
}
