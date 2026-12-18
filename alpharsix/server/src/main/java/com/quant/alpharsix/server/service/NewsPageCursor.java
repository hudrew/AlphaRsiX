package com.quant.alpharsix.server.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/** A bounded resume position only. Authorization is independently checked on every page. */
record NewsPageCursor(Instant time, String sourceId, String externalKey) {
    private static final Pattern SOURCE = Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}");
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,300}");
    private static final Instant FLOOR = Instant.parse("1970-01-01T00:00:00Z");
    private static final Instant CEILING = Instant.parse("9999-01-01T00:00:00Z");

    NewsPageCursor {
        if (time == null || time.isBefore(FLOOR) || !time.isBefore(CEILING) ||
                sourceId == null || !SOURCE.matcher(sourceId).matches() ||
                externalKey == null || !HASH.matcher(externalKey).matches()) {
            throw new IllegalArgumentException("invalid news cursor position");
        }
    }

    static NewsPageCursor from(NewsStore.Item row) {
        String prefix = row.sourceId() + ":";
        if (!row.id().startsWith(prefix)) throw new IllegalStateException("invalid news store key");
        return new NewsPageCursor(row.publishedAt() != null ? row.publishedAt() : row.receivedAt(),
                row.sourceId(), row.id().substring(prefix.length()));
    }

    String encode(String view) {
        String data = String.join("\n", "N1", view, time.toString(), sourceId, externalKey);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data.getBytes(StandardCharsets.US_ASCII));
    }

    static NewsPageCursor decode(String raw, String view) {
        if (raw == null || raw.isEmpty()) return null;
        if (!TOKEN.matcher(raw).matches()) throw new IllegalArgumentException("invalid news cursor encoding");
        try {
            String[] data = new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.US_ASCII).split("\n", -1);
            if (data.length != 5 || !"N1".equals(data[0]) || !view.equals(data[1]))
                throw new IllegalArgumentException("news cursor does not match selection");
            var cursor = new NewsPageCursor(Instant.parse(data[2]), data[3], data[4]);
            if (!raw.equals(cursor.encode(view))) throw new IllegalArgumentException("invalid news cursor encoding");
            return cursor;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("invalid news cursor");
        }
    }

    // Unambiguous hashing of normalized parameters; not an authentication token.
    static String viewKey(Object... params) {
        try {
            var canonical = new StringBuilder();
            for (Object parameter : params) {
                String v = Objects.toString(parameter, "");
                canonical.append(v.length()).append(':').append(v);
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
