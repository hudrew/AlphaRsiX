package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.util.CryptoHashUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Explicitly pinned empirical artifact; never computes or substitutes synthetic estimates online. */
public final class CalendarImpactBaseline {
    private static final Set<String> CATEGORIES = Set.of("NFP", "CPI", "PCE", "FOMC", "ECB", "BOE", "BOJ", "PMI_GDP", "JOBS");
    private static final int MAX_BYTES = 512 * 1024;
    private static final CalendarImpactBaseline EMPTY = new CalendarImpactBaseline(Long.MAX_VALUE, Map.of());
    private record Sample(int count, double median15m, double p9015m, double median1h, double p901h,
                          int count15m, int count1h) {}
    private final long availableAt;
    private final Map<String, Sample> rows;

    private CalendarImpactBaseline(long availableAt, Map<String, Sample> rows) {
        this.availableAt = availableAt;
        this.rows = Map.copyOf(rows);
    }

    public static CalendarImpactBaseline loadDefault() {
        String path = System.getenv("ALPHARSIX_CALENDAR_IMPACT_BASELINE");
        String pin = System.getenv("ALPHARSIX_CALENDAR_IMPACT_BASELINE_SHA256");
        if (path == null || path.isBlank()) return EMPTY;
        try {
            return load(Path.of(path), pin);
        } catch (RuntimeException ex) {
            return EMPTY;
        }
    }

    static CalendarImpactBaseline load(Path path, String pin) {
        if (path == null || !Files.isRegularFile(path) || !digest(pin)) return EMPTY;
        try (var in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            require(bytes.length <= MAX_BYTES && CryptoHashUtils.sha256Hex(bytes).equals(pin));
            JsonNode doc = JsonYamlMappers.json().reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            return parse(doc);
        } catch (RuntimeException | IOException ex) {
            System.getLogger(CalendarImpactBaseline.class.getName()).log(System.Logger.Level.WARNING,
                    "Invalid calendar impact evidence; no historical estimate is available");
            return EMPTY;
        }
    }

    private static CalendarImpactBaseline parse(JsonNode doc) {
        require("alpharsix-calendar-impact-v1".equals(doc.path("schema").asText())
                && "REVIEWED_BROKER_NATIVE_REAL".equals(doc.path("source").asText())
                && digest(doc.path("reviewSha256").asText()) && digest(doc.path("eventsSha256").asText()));
        String person = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,95}";
        String reviewer = doc.path("reviewer").asText();
        String producer = doc.path("producer").asText();
        require(reviewer.matches(person) && producer.matches(person) && !reviewer.equalsIgnoreCase(producer)
                && doc.path("reviewId").asText().matches(person));
        JsonNode reviewed = doc.path("reviewedAtUtcMs"), cutoff = doc.path("cutoffUtcMs");
        require(reviewed.isIntegralNumber() && reviewed.canConvertToLong() && cutoff.isIntegralNumber()
                && cutoff.canConvertToLong() && cutoff.asLong() > 0 && reviewed.asLong() >= cutoff.asLong());
        JsonNode raw = doc.path("rows"), hashes = doc.path("barsSha256");
        require(raw.isArray() && !raw.isEmpty() && raw.size() <= 2000 && hashes.isObject() && hashes.size() <= 24);
        Map<String, Sample> rows = new HashMap<>();
        for (JsonNode row : raw) {
            String symbol = row.path("symbol").asText(), kind = row.path("category").asText();
            String currency = row.path("currency").asText();
            require(symbol.matches("[A-Z0-9][A-Z0-9._-]{1,23}") && digest(hashes.path(symbol).asText())
                    && CATEGORIES.contains(kind) && currency.matches("[A-Z]{3}"));
            int n = count(row.path("samples"), 20, 5000);
            Sample item = new Sample(n, magnitude(row, "median15m"), magnitude(row, "p9015m"),
                    magnitude(row, "median1h"), magnitude(row, "p901h"),
                    count(row.path("dualSweeps15m"), 0, n), count(row.path("dualSweeps1h"), 0, n));
            require(item.p9015m >= item.median15m && item.p901h >= item.median1h
                    && item.median1h >= item.median15m && item.p901h >= item.p9015m && item.count1h >= item.count15m);
            require(rows.putIfAbsent(key(symbol, kind, currency), item) == null);
        }
        return new CalendarImpactBaseline(reviewed.asLong(), rows);
    }

    public Map<String, Object> lookup(EconomicCalendarService.CalendarItem event, InstrumentSpec spec, long nowUtcMs) {
        if (event == null || spec == null || availableAt >= Math.min(event.eventUtcMs(), nowUtcMs)
                || event.source() == null || event.source().isBlank() || Set.of("TEMPLATE", "SEED", "UNKNOWN", "SYNTHETIC")
                    .contains(event.source().toUpperCase(Locale.ROOT))
                || event.affectedSymbols() == null || !event.affectedSymbols().contains(spec.symbol())
                || !Double.isFinite(spec.pipSize()) || spec.pipSize() <= 0) return unavailable();
        String currency = event.currency() == null ? "" : event.currency().toUpperCase(Locale.ROOT);
        String category = category(event, currency);
        Sample sample = rows.get(key(spec.symbol(), category, currency));
        if (sample == null) return unavailable();
        double pip = spec.pipSize();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "REVIEWED_HISTORY");
        out.put("profileName", category + " / " + currency);
        out.put("sampleCount", sample.count);
        out.put("median15mPips", sample.median15m / pip);
        out.put("p9015mPips", sample.p9015m / pip);
        out.put("median1hPips", sample.median1h / pip);
        out.put("p901hPips", sample.p901h / pip);
        out.put("dualSweep15mPct", 100.0 * sample.count15m / sample.count);
        out.put("dualSweep1hPct", 100.0 * sample.count1h / sample.count);
        // Retain older field names for callers; the status and new fields expose true definitions.
        out.put("avg15mPips", sample.median15m / pip);
        out.put("avg1hPips", sample.median1h / pip);
        out.put("avg15mPriceMove", String.format(Locale.ROOT, "%.6g", sample.median15m));
        out.put("avg1hPriceMove", String.format(Locale.ROOT, "%.6g", sample.median1h));
        out.put("unit", "pips");
        out.put("whipsawProbPct", 100.0 * sample.count15m / sample.count);
        out.put("tacticalNote", "");
        out.put("surpriseNumericDiff", "");
        return out;
    }

    private static String category(EconomicCalendarService.CalendarItem event, String currency) {
        String value = event.category() == null ? "" : event.category().toUpperCase(Locale.ROOT);
        if (!"CENTRAL_BANK".equals(value)) return value;
        String name = event.eventName() == null ? "" : event.eventName().toUpperCase(Locale.ROOT);
        if ("EUR".equals(currency) && name.contains("ECB")) return "ECB";
        if ("GBP".equals(currency) && name.contains("BOE")) return "BOE";
        if ("JPY".equals(currency) && name.contains("BOJ")) return "BOJ";
        return "";
    }

    private static Map<String, Object> unavailable() {
        return Map.of("status", "UNAVAILABLE", "sampleCount", 0);
    }

    private static boolean digest(String text) { return text != null && text.matches("[a-f0-9]{64}"); }
    private static String key(String symbol, String kind, String currency) { return symbol + ":" + kind + ":" + currency; }
    private static int count(JsonNode value, int lo, int hi) {
        require(value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= lo && value.asInt() <= hi);
        return value.asInt();
    }
    private static double magnitude(JsonNode row, String field) {
        JsonNode node = row.path(field);
        double value = node.asDouble(Double.NaN);
        require(node.isNumber() && Double.isFinite(value) && value >= 0 && value <= 1e12);
        return value;
    }
    private static void require(boolean expr) {
        if (!expr) throw new IllegalArgumentException("Invalid calendar impact artifact");
    }
}
