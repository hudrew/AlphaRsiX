package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Validates the private staged generation without modifying either staging or the active pointer. */
final class DashboardPublicationValidator {
    private static final List<String> CORE = List.of("matrix_snapshots", "indicators_radar", "alerts_live",
            "alert_quality", "cross_symbol_analytics", "ai_attribution");
    private static final long MAX_MANIFEST_BYTES = 2L * 1024 * 1024;
    private static final long MAX_ASSET_BYTES = 128L * 1024 * 1024;
    private static final long MAX_BATCH_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int MAX_STAGE_ENTRIES = 4096;
    private static final int MAX_SYMBOLS = 64;
    private static final int MAX_MICRO_SLICES = 31;
    private static final long MAX_JS_DATE_MS = 8_640_000_000_000_000L;

    private DashboardPublicationValidator() {}

    static ObjectNode validate(Path source) throws IOException {
        try (var paths = Files.walk(source)) {
            var iterator = paths.iterator();
            long bytes = 0;
            int entries = 0;
            while (iterator.hasNext()) {
                var file = iterator.next();
                if (++entries > MAX_STAGE_ENTRIES) throw invalid(file, "stage entry limit exceeded");
                if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw invalid(file, "non-regular staged file");
                long size = Files.size(file);
                if (size > MAX_ASSET_BYTES || (bytes += size) > MAX_BATCH_BYTES) throw invalid(file, "stage size limit exceeded");
            }
        }
        var manifestFile = source.resolve("manifest.json");
        JsonNode manifest;
        try (var p = open(manifestFile, MAX_MANIFEST_BYTES)) {
            manifest = JsonYamlUtils.jsonMapper().readTree(p);
            require(p.nextToken() == null, manifestFile, "trailing JSON");
        }
        require(manifest instanceof ObjectNode, manifestFile, "expected manifest object");
        JsonNode runId = manifest.path("runId");
        JsonNode symbols = manifest.path("symbols");
        require(runId.isTextual() && !runId.textValue().isBlank(), manifestFile, "missing runId");
        require(symbols.isArray() && !symbols.isEmpty() && symbols.size() <= MAX_SYMBOLS, manifestFile, "invalid symbol catalog");
        String run = runId.textValue();
        for (String file : CORE) validateObject(source.resolve(file + ".json"), run, null, null, null, null);
        var seenSymbols = new HashSet<String>();
        for (var entry : symbols) {
            var name = entry.path("symbol");
            var slices = entry.path("microSlices");
            require(name.isTextual() && name.textValue().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
                    && seenSymbols.add(name.textValue().toLowerCase(Locale.ROOT))
                    && slices.isArray() && slices.size() <= MAX_MICRO_SLICES, manifestFile, "invalid/duplicate chart catalog");
            var dir = source.resolve(name.textValue());
            validateObject(dir.resolve("metrics_summary.json"), null, name.textValue(), null, null, null);
            validateAi(dir.resolve("ai_assessments.json"), name.textValue());
            for (var tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
                validateObject(dir.resolve(tf.name() + "_bars_all.json"), run, name.textValue(), tf.name(), "all", null);
            }
            var seenDays = new HashSet<String>();
            for (var slice : slices) {
                require(slice.isTextual() && slice.textValue().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                        && seenDays.add(slice.textValue()), manifestFile, "invalid/duplicate MICRO slice");
                LocalDate day;
                try {
                    day = LocalDate.parse(slice.textValue());
                } catch (DateTimeParseException ex) {
                    throw invalid(manifestFile, "invalid MICRO date");
                }
                validateObject(dir.resolve("MICRO_bars_" + day + ".json"), run, name.textValue(), "MICRO",
                        day.toString(), day.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli());
            }
        }
        return (ObjectNode) manifest;
    }

    private static void validateObject(Path path, String expectedRun, String expectedSymbol,
                                       String expectedTf, String expectedSlice, Long dayStart) throws IOException {
        try (var p = open(path, MAX_ASSET_BYTES)) {
            require(p.nextToken() == JsonToken.START_OBJECT, path, "expected JSON object");
            String run = null, symbol = null, tf = null, slice = null;
            boolean bars = false;
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String name = p.currentName();
                var kind = p.nextToken();
                require(kind != null, path, "truncated object");
                switch (name) {
                    case "runId" -> { if (expectedRun != null) run = string(p, path); }
                    case "symbol" -> { if (expectedSymbol != null) symbol = string(p, path); }
                    case "timeframe" -> { if (expectedTf != null) tf = string(p, path); }
                    case "slice" -> { if (expectedSlice != null) slice = string(p, path); }
                    case "bars" -> {
                        if (expectedTf != null) {
                            validateBars(p, path, dayStart);
                            bars = true;
                        }
                    }
                    default -> { }
                }
                p.skipChildren();
            }
            require(p.currentToken() == JsonToken.END_OBJECT && p.nextToken() == null, path, "trailing or incomplete JSON");
            require((expectedRun == null || expectedRun.equals(run))
                    && (expectedSymbol == null || expectedSymbol.equals(symbol))
                    && (expectedTf == null || expectedTf.equals(tf) && expectedSlice.equals(slice) && bars),
                    path, "batch/symbol/timeframe/slice mismatch or missing bars");
        }
    }

    private static void validateBars(JsonParser p, Path path, Long dayStart) throws IOException {
        require(p.currentToken() == JsonToken.START_ARRAY, path, "bars must be an array");
        long previousClose = 0;
        while (p.nextToken() != JsonToken.END_ARRAY) {
            require(p.currentToken() == JsonToken.START_OBJECT, path, "invalid bar");
            long time = 0, closeTime = 0;
            double open = Double.NaN, high = Double.NaN, low = Double.NaN, close = Double.NaN;
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String name = p.currentName();
                require(p.nextToken() != null, path, "truncated bar");
                switch (name) {
                    case "t" -> time = timestamp(p, path);
                    case "ct" -> closeTime = timestamp(p, path);
                    case "o" -> open = price(p, path);
                    case "h" -> high = price(p, path);
                    case "l" -> low = price(p, path);
                    case "c" -> close = price(p, path);
                    default -> p.skipChildren();
                }
            }
            require(p.currentToken() == JsonToken.END_OBJECT && time > 0 && time >= previousClose && closeTime > time,
                    path, "invalid, overlapping or unordered bar times");
            require(dayStart == null || time >= dayStart && closeTime <= dayStart + 86_400_000L,
                    path, "bar lies outside its UTC MICRO slice");
            // No continuity or fixed-duration requirement: closures, feed gaps, and DST can occur.
            require(low <= Math.min(open, close) && high >= Math.max(open, close), path, "invalid or incomplete OHLC");
            previousClose = closeTime;
        }
    }

    private static void validateAi(Path path, String symbol) throws IOException {
        try (var p = open(path, MAX_ASSET_BYTES)) {
            require(p.nextToken() == JsonToken.START_ARRAY, path, "expected assessment array");
            while (p.nextToken() != JsonToken.END_ARRAY) {
                require(p.currentToken() == JsonToken.START_OBJECT, path, "invalid assessment object");
                String actual = null;
                while (p.nextToken() == JsonToken.FIELD_NAME) {
                    String field = p.currentName();
                    require(p.nextToken() != null, path, "truncated assessment");
                    if ("symbol".equals(field)) actual = string(p, path);
                    else p.skipChildren();
                }
                require(p.currentToken() == JsonToken.END_OBJECT && symbol.equals(actual), path, "assessment symbol mismatch");
            }
            require(p.nextToken() == null, path, "trailing assessment JSON");
        }
    }

    private static String string(JsonParser p, Path path) throws IOException {
        require(p.currentToken() == JsonToken.VALUE_STRING, path, "expected string identifier");
        return p.getText();
    }

    private static long timestamp(JsonParser p, Path path) throws IOException {
        require(p.currentToken() == JsonToken.VALUE_NUMBER_INT, path, "expected integral timestamp");
        long stamp = p.getLongValue();
        require(stamp > 0 && stamp <= MAX_JS_DATE_MS, path, "unsupported bar timestamp");
        return stamp;
    }

    private static double price(JsonParser p, Path path) throws IOException {
        require(p.currentToken().isNumeric(), path, "expected numeric price");
        double value = p.getDoubleValue();
        require(Double.isFinite(value), path, "non-finite price");
        return value;
    }

    private static JsonParser open(Path path, long limit) throws IOException {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) > 0
                && Files.size(path) <= limit, path, "missing or oversized asset");
        var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
        try {
            var parser = JsonYamlUtils.jsonMapper().getFactory().createParser(input);
            return parser.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
        } catch (IOException | RuntimeException ex) {
            input.close();
            throw ex;
        }
    }

    private static void require(boolean valid, Path path, String detail) throws IOException {
        if (!valid) throw invalid(path, detail);
    }

    private static IOException invalid(Path path, String detail) {
        return new IOException("Invalid staged dashboard asset " + path.getFileName() + ": " + detail);
    }
}
