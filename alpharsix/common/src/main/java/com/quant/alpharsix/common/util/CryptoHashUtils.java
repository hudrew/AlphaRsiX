package com.quant.alpharsix.common.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Pure-JDK SHA-256 digest helpers shared across common, engine, indicator, extensions, backtest, and server.
 */
public final class CryptoHashUtils {

    private CryptoHashUtils() {}

    public static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    public static byte[] sha256Bytes(byte[] input) {
        return newSha256().digest(input == null ? new byte[0] : input);
    }

    public static String sha256Hex(byte[] input) {
        return HexFormat.of().formatHex(sha256Bytes(input));
    }

    public static String sha256Hex(String input) {
        return sha256Hex((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(Path file) throws IOException {
        MessageDigest md = newSha256();
        byte[] buf = new byte[8192];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    md.update(buf, 0, n);
                }
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
