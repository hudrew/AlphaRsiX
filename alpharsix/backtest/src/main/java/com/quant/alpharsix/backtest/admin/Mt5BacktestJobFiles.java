package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Original Tester artifacts and sampled equity are scoped to a job, including deduplicated archives. */
final class Mt5BacktestJobFiles {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int POINT_BYTES = Long.BYTES + 2 * Double.BYTES;
    private static final int MAX_POINTS = 1_000_000;
    private static final int MAX_FILE_BYTES = 12 * 1024 * 1024;
    private static final int MAX_DOWNLOADS = 32;
    private final Path root;

    Mt5BacktestJobFiles(Path root) {
        this.root = root;
    }

    Path directory(String jobId) {
        if (!jobId.matches("mt5bt_[a-z0-9]+_[a-f0-9]{4}")) {
            throw new IllegalArgumentException("无效回测任务 ID");
        }
        return root.resolve(jobId);
    }

    List<Download> store(String jobId, List<?> incoming) throws IOException {
        Path dir = directory(jobId);
        var names = new HashSet<String>();
        var files = new ArrayList<Download>();
        if (incoming.size() > MAX_DOWNLOADS) {
            throw new IllegalArgumentException("回测原件文件过多");
        }
        int totalBytes = 0;
        for (Object item : incoming) {
            if (!(item instanceof Map<?, ?> file)
                    || !(file.get("filename") instanceof String name)
                    || !(file.get("base64") instanceof String base64)
                    || !name.matches("[\\p{L}\\p{N}_.() +\\-]{1,180}")
                    || name.startsWith(".") || name.endsWith(".") || name.endsWith(" ")
                    || !names.add(name.toLowerCase(Locale.ROOT))
                    || base64.length() > (MAX_FILE_BYTES + 2) / 3 * 4) {
                throw new IllegalArgumentException("无效回测原件文件");
            }
            String kind = String.valueOf(file.get("kind"));
            String lowerName = name.toLowerCase(Locale.ROOT);
            boolean report = lowerName.endsWith(".htm") || lowerName.endsWith(".html")
                    || lowerName.endsWith(".xml") || lowerName.endsWith(".json");
            if (!switch (kind) {
                case "REPORT", "FORWARD" -> report;
                case "SET" -> lowerName.endsWith(".set");
                case "CHART" -> lowerName.endsWith(".png") || lowerName.endsWith(".gif") || lowerName.endsWith(".jpg");
                default -> false;
            }) {
                throw new IllegalArgumentException("无效回测文件类型");
            }
            byte[] bytes = Base64.getDecoder().decode(base64);
            totalBytes += bytes.length;
            if (bytes.length == 0 || bytes.length > MAX_FILE_BYTES || totalBytes > 32 * 1024 * 1024) {
                throw new IllegalArgumentException("回测原件超出大小限制或为空");
            }
            String hash = sha256(bytes);
            if (file.get("sha256") instanceof String expected && !hash.equalsIgnoreCase(expected)) {
                throw new IllegalArgumentException("回测原件校验失败：" + name);
            }
            String id = Integer.toString(files.size());
            writeAtomic(dir.resolve("original-" + id + "-" + hash), bytes);
            files.add(new Download(id, name, kind, bytes.length, hash));
        }
        if (!files.isEmpty()) {
            writeAtomic(dir.resolve("originals.json"), JSON.writeValueAsBytes(files));
        }
        return files;
    }

    List<Download> list(String jobId) throws IOException {
        Path manifest = directory(jobId).resolve("originals.json");
        if (!Files.exists(manifest)) {
            return List.of();
        }
        return List.of(JSON.readValue(manifest.toFile(), Download[].class));
    }

    Path original(String jobId, Download file) {
        return directory(jobId).resolve("original-" + file.id() + "-" + file.sha256());
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void writeAtomic(Path path, byte[] contents) throws IOException {
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), "writing-", ".tmp");
        try {
            Files.write(temp, contents);
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    synchronized long appendCurve(String jobId, long firstSeq, List<?> points, BrokerTimeConverter converter)
            throws IOException {
        if (firstSeq < 1 || firstSeq > MAX_POINTS || points.isEmpty() || points.size() > 1024) {
            throw new IllegalArgumentException("无效回测曲线批次");
        }
        Path path = directory(jobId).resolve("samples.bin");
        Files.createDirectories(path.getParent());
        try (var file = new RandomAccessFile(path.toFile(), "rw")) {
            long count = file.length() / POINT_BYTES;
            long skip = count - firstSeq + 1;
            if (skip < 0 || skip >= points.size()) {
                return count;
            }
            if (count + points.size() - skip > MAX_POINTS) {
                throw new IllegalArgumentException("回测曲线达到采样上限");
            }
            var buffer = ByteBuffer.allocate((points.size() - (int) skip) * POINT_BYTES);
            for (Object entry : points.subList((int) skip, points.size())) {
                if (!(entry instanceof List<?> point) || point.size() != 3
                        || !(point.get(0) instanceof Number timestamp)
                        || timestamp.longValue() <= 0 || timestamp.longValue() > 253402300799L
                        || !(point.get(1) instanceof Number balance) || !Double.isFinite(balance.doubleValue())
                        || !(point.get(2) instanceof Number equity) || !Double.isFinite(equity.doubleValue())) {
                    throw new IllegalArgumentException("无效回测采样点");
                }
                long utcMs = converter.toUtcMillis(LocalDateTime.ofEpochSecond(timestamp.longValue(), 0, ZoneOffset.UTC));
                buffer.putLong(utcMs).putDouble(balance.doubleValue()).putDouble(equity.doubleValue());
            }
            long offset = count * POINT_BYTES;
            file.setLength(offset);
            file.seek(offset);
            try {
                file.write(buffer.array());
            } catch (IOException ex) {
                file.setLength(offset);
                throw ex;
            }
            return count + points.size() - skip;
        }
    }

    synchronized Curve readCurve(String jobId, long after, int limit) throws IOException {
        Path path = directory(jobId).resolve("samples.bin");
        if (!Files.exists(path)) {
            return new Curve(List.of(), 0, 0, 0);
        }
        var points = new ArrayList<Sample>();
        try (var file = new RandomAccessFile(path.toFile(), "r")) {
            long count = file.length() / POINT_BYTES;
            long start = Math.clamp(after, 0, count);
            long end = Math.min(count, start + Math.clamp(limit, 1, 5000));
            file.seek(start * POINT_BYTES);
            for (long i = start; i < end; i++) {
                points.add(new Sample(file.readLong(), file.readDouble(), file.readDouble()));
            }
            return new Curve(points, end, count, Files.getLastModifiedTime(path).toMillis());
        }
    }

    void addToZip(String jobId, ZipOutputStream zip) throws IOException {
        for (Download original : list(jobId)) {
            zip.putNextEntry(new ZipEntry("originals/" + original.filename()));
            Files.copy(original(jobId, original), zip);
            zip.closeEntry();
        }
        Curve batch = readCurve(jobId, 0, 5000);
        if (batch.total() == 0) {
            return;
        }
        zip.putNextEntry(new ZipEntry("sampled_equity.csv"));
        zip.write("simulated_time_utc_ms,balance,equity\n".getBytes(StandardCharsets.UTF_8));
        long end = batch.total();
        while (!batch.points().isEmpty()) {
            var csv = new StringBuilder();
            for (Sample point : batch.points()) {
                csv.append(point.simulatedTimeUtcMs()).append(',').append(point.balance()).append(',')
                        .append(point.equity()).append('\n');
            }
            zip.write(csv.toString().getBytes(StandardCharsets.UTF_8));
            if (batch.nextSeq() >= end) {
                break;
            }
            batch = readCurve(jobId, batch.nextSeq(), (int) Math.min(5000, end - batch.nextSeq()));
        }
        zip.closeEntry();
    }

    record Download(String id, String filename, String kind, long size, String sha256) {}
    record Sample(long simulatedTimeUtcMs, double balance, double equity) {}
    record Curve(List<Sample> points, long nextSeq, long total, long lastSampleAtUtcMs) {}
}
