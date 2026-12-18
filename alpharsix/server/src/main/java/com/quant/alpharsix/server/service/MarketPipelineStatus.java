package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.backtest.report.DashboardGeneration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static com.quant.alpharsix.ai.util.JsonYamlMappers.json;

/** Reports only publication-pinned market data; does not probe sources or update trading state. */
final class MarketPipelineStatus {
    private static final int MAX_MANIFEST_BYTES = 2 * 1024 * 1024;
    private static final Pattern SYMBOL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    record Pipeline(String publicationState, String generation, String runId, Long publishedAtUtcMs,
                    Integer maxStaleSec, List<SymbolStatus> symbols) {}
    record SymbolStatus(String symbol, boolean scheduled, boolean includedInPublication, String state,
                        String sourceId, String sourceName, boolean fallback, Long lastBarUtcMs, Long quoteAgeSec) {}
    record Snapshot(Pipeline pipeline, List<Map<String, Object>> activeRunSymbols) {}

    private MarketPipelineStatus() {}

    static Snapshot read(Path output, List<String> configuredSymbols, long nowMs) {
        var scheduled = new LinkedHashSet<String>();
        configuredSymbols.stream().map(MarketPipelineStatus::normalize).filter(s -> s != null).forEach(scheduled::add);
        try {
            Path dashboard = output.resolve("dashboard_data");
            if (!Files.isDirectory(dashboard, LinkOption.NOFOLLOW_LINKS)) return unavailable(scheduled);
            // Resolve the pointer exactly once. An incomplete stage never becomes a monitored generation.
            Path active = DashboardGeneration.active(output);
            String generation = dashboard.equals(active) ? null : active.getFileName().toString();
            JsonNode manifest = readManifest(active.resolve("manifest.json"));
            String runId = text(manifest.path("runId"));
            JsonNode catalog = manifest.path("symbols");
            if (runId == null || !catalog.isArray() || catalog.isEmpty()) return unavailable(scheduled);

            var included = new LinkedHashSet<String>();
            for (JsonNode entry : catalog) {
                String symbol = normalize(text(entry.path("symbol")));
                if (symbol == null || !included.add(symbol)) return unavailable(scheduled);
            }

            var quoteRows = new LinkedHashMap<String, JsonNode>();
            manifest.path("marketDataBySymbol").fields().forEachRemaining(e -> {
                String symbol = normalize(e.getKey());
                if (symbol != null) quoteRows.put(symbol, e.getValue());
            });
            Long stale = positiveLong(manifest.path("marketDataMaxStaleSec"));
            Integer maxStaleSec = stale != null && stale <= 86400L ? stale.intValue() : null;
            var observed = new LinkedHashSet<>(scheduled);
            observed.addAll(included);
            var rows = observed.stream().map(symbol -> symbolStatus(symbol, scheduled.contains(symbol),
                    included.contains(symbol), generation != null, quoteRows.get(symbol), maxStaleSec, nowMs)).toList();
            Long exportTime = notFuture(positiveLong(manifest.path("updatedAtUtcMs")), nowMs);
            List<Map<String, Object>> activeRunSymbols = json().convertValue(catalog, new TypeReference<>() {});
            return new Snapshot(new Pipeline(generation == null ? "LEGACY" : "PUBLISHED", generation, runId,
                    generation == null ? null : exportTime, maxStaleSec, rows), activeRunSymbols);
        } catch (IOException | IllegalArgumentException | SecurityException invalid) {
            return unavailable(scheduled);
        }
    }

    private static Snapshot unavailable(LinkedHashSet<String> scheduled) {
        return new Snapshot(new Pipeline("UNAVAILABLE", null, null, null, null, scheduled.stream()
                .map(s -> new SymbolStatus(s, true, false, "UNAVAILABLE", null, null, false, null, null)).toList()),
                List.of());
    }

    private static JsonNode readManifest(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Manifest missing");
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(MAX_MANIFEST_BYTES + 1);
            if (bytes.length > MAX_MANIFEST_BYTES) throw new IOException("Manifest too large");
            JsonNode node = json().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            if (node == null || !node.isObject()) throw new IOException("Invalid dashboard manifest");
            return node;
        }
    }

    private static SymbolStatus symbolStatus(String symbol, boolean scheduled, boolean included, boolean published,
                                             JsonNode row, Integer maxStaleSec, long nowMs) {
        if (row == null || !row.isObject() || !published) {
            return new SymbolStatus(symbol, scheduled, included, included ? "UNKNOWN" : "UNAVAILABLE",
                    null, null, false, null, null);
        }
        String raw = row.path("status").asText();
        String source = text(row.path("sourceId"));
        String name = text(row.path("sourceName"));
        boolean fallback = row.path("fallback").isBoolean() && row.path("fallback").booleanValue();
        Long lastBar = "OFFLINE".equals(raw) ? null : notFuture(positiveLong(row.path("lastBarUtcMs")), nowMs);
        Long ageSec = lastBar == null ? null : (nowMs - lastBar) / 1000;
        String state;
        if (!included) {
            state = "UNAVAILABLE";
        } else if ("OFFLINE".equals(raw)) {
            state = "OFFLINE";
        } else if ("UNAVAILABLE".equals(raw) || "INVALID_TIMESTAMP".equals(raw)) {
            state = "UNAVAILABLE";
        } else if ("STALE".equals(raw)) {
            state = "STALE";
        } else if (lastBar == null || source == null) {
            state = "UNKNOWN";
        } else if ("MARKET_CLOSED".equals(raw)) {
            // This is the source classification at publication, not a current broker calendar assertion.
            state = "MARKET_CLOSED";
        } else if ("LIVE".equals(raw) && maxStaleSec != null) {
            state = nowMs - lastBar > maxStaleSec * 1000L ? "STALE" : fallback ? "FALLBACK" : "LIVE";
        } else {
            state = "UNKNOWN";
        }
        return new SymbolStatus(symbol, scheduled, included, state, source, name, fallback, lastBar, ageSec);
    }

    private static Long notFuture(Long value, long nowMs) {
        return value != null && value <= nowMs ? value : null;
    }

    private static Long positiveLong(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() > 0 ? node.longValue() : null;
    }

    private static String text(JsonNode node) {
        return node.isTextual() && !node.textValue().isBlank() ? node.textValue() : null;
    }

    private static String normalize(String symbol) {
        return symbol != null && SYMBOL.matcher(symbol).matches() ? symbol.toUpperCase(Locale.ROOT) : null;
    }
}
