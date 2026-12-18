package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Set;

/** Reviewer-controlled Linux filesystem. One durable source claim, then at most one immutable report. */
final class DialogueHoldoutJournal implements AutoCloseable {
    private static final int REPORT_LIMIT = 1024 * 1024;
    private static final int HASH_HEADER = 65;
    private static final Set<OpenOption> READ_NOFOLLOW = Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    private final Path journal;
    private final SecureDirectoryStream<Path> anchor;
    private final Path claim;
    private final Path report;
    private final byte[] binding;

    DialogueHoldoutJournal(Path journal, String source, String manifest, String plan, String dev) throws IOException {
        if (!source.matches("[0-9a-f]{64}")) throw new IOException("Invalid source proof digest");
        this.journal = journal.toAbsolutePath().normalize();
        claim = Path.of(source + ".used");
        report = Path.of(source + ".completed");
        binding = ("ALPHARSIX_HOLDOUT_CLAIM_V2\n" + source + "\n" + manifest + "\n" + plan + "\n" + dev + "\n")
                .getBytes(StandardCharsets.US_ASCII);
        anchor = SafePathUtils.openSecureDirectory(this.journal);
    }

    boolean started() throws IOException {
        try {
            stat(claim);
            return true;
        } catch (NoSuchFileException unused) {
            // An orphaned completed report is not a fresh source.
            try {
                stat(report);
                throw new IOException("HOLDOUT journal contains a completion without a durable claim");
            } catch (NoSuchFileException absent) {
                return false;
            }
        }
    }

    void preflight() throws IOException { probe(journal); }

    boolean tryClaim() throws IOException {
        try (var channel = anchor.newByteChannel(claim, Set.of(
                StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC,
                LinkOption.NOFOLLOW_LINKS))) {
            write(channel, binding);
        } catch (FileAlreadyExistsException concurrent) {
            return false;
        }
        // File SYNC alone does not persist creation of a directory entry.
        syncDirectory(journal);
        return true;
    }

    byte[] loadComplete() throws IOException {
        try {
            if (!Arrays.equals(binding, read(claim, binding.length))) {
                throw new IOException("HOLDOUT source was consumed with a different or incomplete binding");
            }
            byte[] envelope = read(report, REPORT_LIMIT + HASH_HEADER);
            if (envelope.length <= HASH_HEADER || envelope[64] != '\n') throw new IOException("Invalid completed report envelope");
            byte[] contents = Arrays.copyOfRange(envelope, HASH_HEADER, envelope.length);
            String digest = new String(envelope, 0, 64, StandardCharsets.US_ASCII);
            if (!digest.equals(boundDigest(contents))) throw new IOException("Completed report hash mismatch");
            syncDirectory(journal);
            return contents;
        } catch (NoSuchFileException incomplete) {
            throw new IOException("HOLDOUT source was consumed without a completed report; payload cannot be replayed", incomplete);
        }
    }

    void persist(byte[] contents) throws IOException {
        if (contents.length == 0 || contents.length > REPORT_LIMIT) throw new IOException("Invalid completed report size");
        byte[] header = (boundDigest(contents) + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] envelope = Arrays.copyOf(header, header.length + contents.length);
        System.arraycopy(contents, 0, envelope, header.length, contents.length);
        atomicNew(journal.resolve(report), envelope);
    }

    private String boundDigest(byte[] contents) {
        byte[] combined = Arrays.copyOf(binding, binding.length + contents.length);
        System.arraycopy(contents, 0, combined, binding.length, contents.length);
        return CryptoHashUtils.sha256Hex(combined);
    }

    static void preflightOutput(Path output) throws IOException {
        Path parent = output.getParent();
        if (parent == null) throw new IOException("Expected an output filename");
        try (var ignored = SafePathUtils.openSecureDirectory(parent)) {
            probe(parent);
        }
    }

    static boolean exists(Path output) throws IOException {
        try {
            Files.readAttributes(output, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException absent) {
            return false;
        }
    }

    static void publish(Path output, byte[] contents) throws IOException {
        try {
            atomicNew(output, contents);
        } catch (FileAlreadyExistsException prior) {
            try (var parent = SafePathUtils.openSecureDirectory(output.getParent())) {
                if (!Arrays.equals(contents, read(parent, output.getFileName(), contents.length))) {
                    throw new IOException("Output exists and differs from the persisted HOLDOUT report", prior);
                }
            }
            syncDirectory(output.getParent());
        }
    }

    private static void probe(Path directory) throws IOException {
        Path stage = Files.createTempFile(directory, ".alpha-review-probe-", ".tmp");
        Path link = stage.resolveSibling(stage.getFileName() + ".link");
        boolean linked = false;
        try {
            Files.createLink(link, stage);
            linked = true;
            syncDirectory(directory);
        } finally {
            if (linked) Files.delete(link);
            Files.delete(stage);
        }
    }

    private static void write(java.nio.channels.WritableByteChannel channel, byte[] bytes) throws IOException {
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, READ_NOFOLLOW)) {
            channel.force(true);
        }
    }

    private static void atomicNew(Path destination, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(destination.getParent(), ".alpha-review-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                write(channel, bytes);
                channel.force(true);
            }
            Files.createLink(destination, temp);
            syncDirectory(destination.getParent());
        } finally {
            Files.delete(temp);
        }
    }

    private java.nio.file.attribute.BasicFileAttributes stat(Path file) throws IOException {
        return anchor.getFileAttributeView(file, java.nio.file.attribute.BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .readAttributes();
    }

    private byte[] read(Path file, int maxBytes) throws IOException { return read(anchor, file, maxBytes); }

    private static byte[] read(SecureDirectoryStream<Path> root, Path file, int maxBytes) throws IOException {
        var attr = root.getFileAttributeView(file, java.nio.file.attribute.BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .readAttributes();
        if (!attr.isRegularFile() || attr.size() < 1 || attr.size() > maxBytes) {
            throw new IOException("Invalid journal or recovered output file");
        }
        var bytes = ByteBuffer.allocate((int) attr.size() + 1);
        try (var channel = root.newByteChannel(file, READ_NOFOLLOW)) {
            while (bytes.hasRemaining() && channel.read(bytes) >= 0) { /* read exact bytes */ }
        }
        if (bytes.position() != attr.size()) throw new IOException("Journal file size changed");
        return Arrays.copyOf(bytes.array(), bytes.position());
    }

    @Override public void close() throws IOException { anchor.close(); }
}
