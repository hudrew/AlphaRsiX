package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;

/** Validates the scope of one independently pinned slippage snapshot; does not attest to broker data itself. */
final class BrokerCostAdmission {
    static final String PIN_SETTING = "ALPHARSIX_BROKER_COST_SHA256";
    private static final Set<String> SESSIONS = Set.of("ASIA", "LONDON", "OVERLAP", "NY", "ROLLOVER");
    private static final int MIN_EMPIRICAL_SAMPLES = 5;

    private BrokerCostAdmission() {}

    record Scope(String symbol, String brokerSymbol, String venue, String quoteSource, String instrumentType,
                 String specSha256, String planSha256, String evidenceSha256, long sampleStartMs, long sampleEndMs,
                 long coverageStartMs, long coverageEndMs, Set<String> sessions) {
        void verifyPartition(String requested, ResearchPartition partition, String planHash) {
            if (!requested.equals(symbol) || !brokerSymbol.equals(partition.brokerSymbol())
                    || !venue.equals(partition.venue()) || !quoteSource.equals(partition.source())
                    || !instrumentType.equals(partition.instrumentType())
                    || !specSha256.equals(partition.specSha256()) || !planSha256.equals(planHash)) {
                throw new IllegalArgumentException("Pinned broker cost identity or plan mismatch");
            }
            if (sampleEndMs > partition.startMs() || coverageStartMs > partition.startMs()
                    || partition.endMs() > coverageEndMs) {
                throw new IllegalArgumentException("Pinned broker costs do not causally cover the TRAIN UTC window");
            }
        }

        void requireSession(String session) {
            if (!sessions.contains(session)) {
                throw new IllegalArgumentException("Missing pinned broker costs for execution session " + session);
            }
        }

        void requireSessions(Set<String> used) {
            var missing = new TreeSet<>(used);
            missing.removeAll(sessions);
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException("Missing pinned broker costs for session(s) " + missing);
            }
        }
    }

    static Scope parse(JsonNode doc) {
        if (!doc.path("schema").isIntegralNumber() || doc.path("schema").asInt() != 1
                || !"BROKER_SLIPPAGE".equals(doc.path("kind").asText())
                || !"XAUUSD".equals(doc.path("symbol").asText())
                || !"CFD".equals(doc.path("instrument_type").asText())
                || !"UTC".equals(doc.path("time_basis").asText())) {
            throw new IllegalArgumentException("Pinned broker costs require BROKER_SLIPPAGE schema 1, XAUUSD CFD and UTC");
        }
        var nodes = doc.path("sessions");
        var sessions = new TreeSet<String>();
        nodes.fields().forEachRemaining(entry -> {
            var value = entry.getValue();
            var count = value.path("samples");
            if (!SESSIONS.contains(entry.getKey()) || !"EMPIRICAL".equals(value.path("source").asText())
                    || !count.isIntegralNumber() || !count.canConvertToInt() || count.asInt() < MIN_EMPIRICAL_SAMPLES
                    || !value.path("normal_pips").isNumber() || !value.path("stress_pips").isNumber()) {
                throw new IllegalArgumentException("Pinned broker costs require empirical samples, not fallback: " + entry.getKey());
            }
            sessions.add(entry.getKey());
        });
        long sampleStart = millis(doc, "sample_start_ms"), sampleEnd = millis(doc, "sample_end_ms");
        long coverageStart = millis(doc, "coverage_start_ms"), coverageEnd = millis(doc, "coverage_end_ms");
        if (sessions.isEmpty() || sampleStart >= sampleEnd || sampleEnd > coverageStart || coverageStart >= coverageEnd) {
            throw new IllegalArgumentException("Invalid pinned broker cost UTC windows or sessions");
        }
        return new Scope("XAUUSD", field(doc, "broker_symbol"), field(doc, "venue"), field(doc, "quote_source"), "CFD",
                hash(doc, "spec_sha256"), hash(doc, "plan_sha256"), hash(doc, "execution_evidence_sha256"),
                sampleStart, sampleEnd, coverageStart, coverageEnd, Set.copyOf(sessions));
    }

    static byte[] snapshot(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing regular calibration or configuration file");
        }
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            final int max = 1024 * 1024;
            byte[] bytes = in.readNBytes(max + 1);
            if (bytes.length == 0 || bytes.length > max) throw new IOException("Invalid calibration or configuration size");
            return bytes;
        }
    }

    static String checkPin(byte[] bytes, String expected) {
        String actual = CryptoHashUtils.sha256Hex(bytes);
        if (expected != null && (!expected.matches("[0-9a-f]{64}") || !expected.equals(actual))) {
            throw new IllegalArgumentException("Pinned broker costs do not match independently configured SHA-256");
        }
        return actual;
    }

    private static long millis(JsonNode doc, String name) {
        var n = doc.path(name);
        if (!n.isIntegralNumber() || !n.canConvertToLong() || n.asLong() <= 0) {
            throw new IllegalArgumentException("Invalid UTC epoch milliseconds: " + name);
        }
        return n.asLong();
    }

    private static String field(JsonNode doc, String name) {
        var n = doc.path(name);
        if (!n.isTextual() || n.asText().isBlank() || n.asText().length() > 128) {
            throw new IllegalArgumentException("Invalid pinned broker cost " + name);
        }
        return n.asText();
    }

    private static String hash(JsonNode doc, String name) {
        String value = field(doc, name);
        if (!value.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid pinned broker cost " + name);
        return value;
    }
}
