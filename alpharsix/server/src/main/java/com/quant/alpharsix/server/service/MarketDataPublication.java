package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Publication-pinned source labels; file modification time is never a quote timestamp. */
record MarketDataPublication(Map<String, Quote> quotes, int maxStaleSec, Map<String, Warmup> warmups) {
    record Quote(String sourceId, String sourceName, String status, Long lastBarUtcMs, boolean fallback,
                 String spreadSource, Double spreadPrice, String warmupStatus) {}

    record Warmup(String sourceKey, Set<String> frames, long firstTickUtcMs) {
        Path directory(Path root) { return root.resolve(sourceKey); }

        List<Bar> eligible(List<Bar> bars) {
            return bars.stream().filter(bar -> frames.contains(bar.timeframe().name())
                    && bar.closeTimeUtcMs() <= firstTickUtcMs).toList();
        }

        static Warmup fromReport(Map<?, ?> row) {
            if (!(row.get("warmupSourceKey") instanceof String key) || !key.matches("[a-f0-9]{64}")
                    || !(row.get("warmupFrames") instanceof List<?> raw)
                    || !(row.get("firstTickUtcMs") instanceof Number time) || time.longValue() <= 0) return null;
            Set<String> frames = raw.stream().filter(String.class::isInstance).map(String.class::cast)
                    .filter(Set.of("H1", "H4", "D1")::contains).collect(Collectors.toUnmodifiableSet());
            return new Warmup(key, frames, time.longValue());
        }
    }

    static MarketDataPublication empty() {
        return new MarketDataPublication(Map.of(), 0, Map.of());
    }

    static MarketDataPublication offlineFiles(List<String> symbols) {
        Map<String, Quote> quotes = new LinkedHashMap<>();
        symbols.forEach(symbol -> quotes.put(symbol, new Quote("local-csv", "本地 CSV", "OFFLINE", null, false, null, null, null)));
        return new MarketDataPublication(quotes, 0, Map.of());
    }

    static MarketDataPublication fromSync(Map<String, Object> report) {
        Map<String, Quote> quotes = new LinkedHashMap<>();
        Map<String, Warmup> warmups = new LinkedHashMap<>();
        if (report.get("symbols") instanceof Map<?, ?> details) {
            details.forEach((key, value) -> {
                if (!(key instanceof String symbol) || !(value instanceof Map<?, ?> info)) return;
                String status = info.get("status") instanceof String s ? s : "UNAVAILABLE";
                String sourceId = info.get("sourceId") instanceof String s ? s : "";
                String sourceName = info.get("sourceName") instanceof String s ? s : "";
                Long time = Boolean.TRUE.equals(info.get("localReuse")) ? null : parseTime(info.get("lastUtcIso"));
                boolean fallback = info.containsKey("fallbackSourceId") || Boolean.TRUE.equals(report.get("failoverOccurred"));
                Warmup warmup = Warmup.fromReport(info);
                if (warmup != null) warmups.put(symbol, warmup);
                String warmupStatus = "LIVE".equals(status) || "MARKET_CLOSED".equals(status)
                        ? (warmup == null || warmup.frames().isEmpty() ? "MISSING"
                           : warmup.frames().size() < 3 ? "PARTIAL" : "AVAILABLE") : null;
                String spreadSource = info.get("spreadSource") instanceof String s ? s : null;
                Double spreadPrice = info.get("spreadPrice") instanceof Number n ? n.doubleValue() : null;
                quotes.put(symbol, new Quote(sourceId, sourceName, status, time, fallback, spreadSource, spreadPrice, warmupStatus));
            });
        }
        int threshold = report.get("maxStaleSec") instanceof Number n ? n.intValue() : 0;
        return new MarketDataPublication(quotes, threshold, warmups);
    }

    List<String> offlineSymbols() {
        return quotes.entrySet().stream().filter(e -> "OFFLINE".equals(e.getValue().status()))
                .map(Map.Entry::getKey).toList();
    }

    Map<String, Long> onlineTimes(boolean openOnly) {
        Map<String, Long> times = new LinkedHashMap<>();
        quotes.forEach((symbol, q) -> {
            if (q.lastBarUtcMs() != null && ("LIVE".equals(q.status()) || (!openOnly && "MARKET_CLOSED".equals(q.status())))) {
                times.put(symbol, q.lastBarUtcMs());
            }
        });
        return times;
    }

    void verifyFreshAt(long nowMs) throws IOException {
        if (maxStaleSec <= 0) return;
        for (var item : onlineTimes(true).entrySet()) {
            if (nowMs - item.getValue() > maxStaleSec * 1000L) {
                throw new IOException("行情在计算期间已过时，保留上一批次: " + item.getKey());
            }
        }
    }

    void attachTo(Path path) throws IOException {
        if (quotes.isEmpty()) return;
        var manifest = JsonYamlUtils.readJsonMap(path);
        manifest.put("marketDataBySymbol", quotes);
        manifest.put("marketDataMaxStaleSec", maxStaleSec);
        SafePathUtils.writeStringAtomic(path, JsonYamlUtils.writeJsonUnchecked(manifest));
    }

    private static Long parseTime(Object value) {
        if (value instanceof String iso) {
            try { return Instant.parse(iso).toEpochMilli(); }
            catch (DateTimeParseException ignored) { /* Missing, not fresh. */ }
        }
        return null;
    }
}
