package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Read-only publication adapter. Dashboard responses never cause market-provider IO or execution. */
@Service
public final class CrossAssetSnapshotService {
    static final int MAX_BYTES = 786_432;
    private static final String SCHEMA = "alpharsix.cross-assets.v1";
    private static final List<Integer> HORIZONS = List.of(5, 15, 60);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}");
    private static final long MAX_PUBLICATION_AGE = 120_000L;
    private static final long LIVE_MAX_AGE = 20_000L;
    private static final long DELAYED_MAX_AGE = 30 * 60_000L;
    private static final long WINDOW_REFERENCE_TOLERANCE_MS = 60_000L;
    private static final int MAX_HISTORY = 240;
    private static final int MAX_PUBLICATION_ROWS = 32;
    private static final long MAX_REJECTED = 1_000_000_000L;
    private static final Set<String> ROW_REASONS = Set.of("INVALID_ROW", "IDENTITY_MISMATCH", "OUT_OF_ORDER", "NO_TICK");
    private static final Set<String> SESSIONS = Set.of("OPEN", "CLOSED", "UNKNOWN");
    private static final Set<String> LATENCIES = Set.of("REALTIME", "DELAYED", "UNKNOWN");
    private static final Set<String> BASES = Set.of("PREVIOUS_SESSION_CLOSE", "PREVIOUS_SETTLEMENT");
    private static final List<Asset> ASSETS = List.of(
            new Asset("DXY", "美元指数", "index", Set.of("CASH_INDEX", "DX_FUTURES", "USD_PROXY")),
            new Asset("US10Y", "美国10年期国债", "%", Set.of("NOMINAL_YIELD", "ZN_FUTURES")),
            new Asset("XAGUSD", "白银", "USD", Set.of("SPOT", "XAGUSD_CFD", "SI_FUTURES")),
            new Asset("WTI", "WTI原油", "USD", Set.of("CL_FUTURES", "WTI_CFD")),
            new Asset("NASDAQ", "纳斯达克100", "index", Set.of("NDX_INDEX", "NQ_FUTURES", "NAS100_CFD")));

    private final Path publication;
    private final boolean publicationConfigured;
    private final boolean licensedRealtime;
    private final Supplier<Map<String, Object>> cachedMacro;
    private final Clock clock;

    public record Snapshot(Long asOfUtcMs, String generation, List<Quote> quotes, List<Prediction> predictions,
                           Ingress ingress) {}
    public record Ingress(String state, Long publicationAgeMs, List<IngressQuote> quotes, long rejectedRows) {}
    public record IngressQuote(String id, String state, String reason, Long quoteAgeMs) {}
    public record Quote(String id, String name, String kind, Double value, String unit, Double change, String changeUnit,
                        Long quoteTimeUtcMs, Long receivedAtUtcMs, Long availableAtUtcMs, String state,
                        String source, String contract, String reference, Map<String, Window> windows) {}
    public record Window(Double change, String state) {}
    public record Prediction(int horizonMinutes, String state, String bias, Long issuedAtUtcMs,
                             Long maturityUtcMs, String reason, List<String> drivers) {}

    private record Asset(String id, String name, String unit, Set<String> kinds) {}
    private record Instrument(String kind, String source, String contract) {}
    private record Point(double value, long quoteTime, long receivedAt, long availableAt, String session) {}
    private record Batch(long asOf, String generation, Map<String, Quote> quotes, Map<String, IngressQuote> statuses,
                         long rejected) {}
    private record ReadResult(String state, Batch batch) {}

    @Autowired
    public CrossAssetSnapshotService(MacroFactorService macro,
            @Value("${alpharsix.cross-assets.snapshot:${ALPHARSIX_CROSS_ASSET_SNAPSHOT:}}") String file,
            @Value("${alpharsix.cross-assets.realtime-enabled:${ALPHARSIX_CROSS_ASSET_REALTIME_ENABLED:false}}") boolean licensedRealtime) {
        this(file, licensedRealtime, macro::peekCachedContext, Clock.systemUTC());
    }

    CrossAssetSnapshotService(String file, boolean licensedRealtime, Supplier<Map<String, Object>> cachedMacro, Clock clock) {
        this.publication = safeConfiguredPath(file);
        this.publicationConfigured = file != null && !file.isBlank();
        this.licensedRealtime = licensedRealtime;
        this.cachedMacro = cachedMacro;
        this.clock = clock;
    }

    public Snapshot read() {
        long now = clock.millis();
        ReadResult result = readPublication(now);
        Batch fresh = result.batch();
        Map<String, Object> macro = fresh == null ? cachedMacro.get() : Map.of();
        Long cacheTime = macro.get("updatedAtUtcMs") instanceof Number n && n.longValue() > 0
                && n.longValue() <= now && now - n.longValue() <= DELAYED_MAX_AGE ? n.longValue() : null;
        List<Quote> quotes = ASSETS.stream().map(asset -> fresh != null
                ? fresh.quotes().getOrDefault(asset.id(), missing(asset)) : cached(asset, macro, cacheTime)).toList();
        boolean ready = isLive(quotes, "DXY", Set.of("CASH_INDEX"))
                && isLive(quotes, "US10Y", Set.of("NOMINAL_YIELD"))
                && isLive(quotes, "XAGUSD", Set.of("SPOT", "XAGUSD_CFD"));
        List<Prediction> predictions = HORIZONS.stream()
                .map(h -> new Prediction(h, ready ? "SHADOW_PENDING" : "INSUFFICIENT_DATA", "NEUTRAL",
                        null, null, ready ? "独立影子验证尚未通过" : "无满足时效门槛的已授权跨资产行情", List.of()))
                .toList();
        List<IngressQuote> statuses = ASSETS.stream().map(asset -> fresh == null
                ? new IngressQuote(asset.id(), "UNAVAILABLE", result.state(), null)
                : fresh.statuses().getOrDefault(asset.id(), new IngressQuote(asset.id(), "UNAVAILABLE", "NO_TICK", null)))
                .toList();
        var ingress = new Ingress(result.state(), fresh == null ? null : now - fresh.asOf(),
                statuses, fresh == null ? 0 : fresh.rejected());
        return new Snapshot(fresh == null ? cacheTime : Long.valueOf(fresh.asOf()),
                fresh == null ? cacheTime == null ? null : "macro-cache-" + cacheTime : fresh.generation(), quotes, predictions, ingress);
    }

    private static boolean isLive(List<Quote> quotes, String id, Set<String> kinds) {
        return quotes.stream().anyMatch(q -> id.equals(q.id()) && "LIVE".equals(q.state()) && kinds.contains(q.kind()));
    }

    private ReadResult readPublication(long now) {
        if (!publicationConfigured) return new ReadResult("UNCONFIGURED", null);
        if (publication == null) return new ReadResult("INVALID_PUBLICATION", null);
        // The publisher is deployment-owned and must rename atomically on the same filesystem.
        // Opening once and reading a bounded immutable publication avoids mixing generations during replacement.
        try {
            if (Files.notExists(publication, LinkOption.NOFOLLOW_LINKS)) return new ReadResult("NO_PUBLICATION", null);
            if (!Files.isRegularFile(publication, LinkOption.NOFOLLOW_LINKS)) return new ReadResult("INVALID_PUBLICATION", null);
            try (var in = Files.newInputStream(publication, LinkOption.NOFOLLOW_LINKS)) {
                byte[] data = in.readNBytes(MAX_BYTES + 1);
                if (data.length == 0 || data.length > MAX_BYTES) return new ReadResult("INVALID_PUBLICATION", null);
                JsonNode root = JsonYamlMappers.json().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                        .readTree(data);
                long asOf = millis(root, "asOfUtcMs");
                String generation = key(root, "generation");
                var rows = root.path("quotes");
                if (!SCHEMA.equals(root.path("schema").asText()) || generation == null
                        || asOf <= 0 || asOf > now || !rows.isArray() || rows.size() > MAX_PUBLICATION_ROWS)
                    return new ReadResult("INVALID_PUBLICATION", null);
                var batch = batch(rows, root.path("diagnostics"), asOf, now, generation);
                return new ReadResult(now - asOf > MAX_PUBLICATION_AGE ? "STALE" : "AVAILABLE", batch);
            }
        } catch (IOException | RuntimeException ignored) {
            // No provider payload, paths, credentials, or underlying exceptions in the dashboard.
            return new ReadResult("INVALID_PUBLICATION", null);
        }
    }

    private Batch batch(JsonNode rows, JsonNode diagnostics, long asOf, long now, String generation) {
        Map<String, Quote> quotes = new LinkedHashMap<>();
        Map<String, IngressQuote> statuses = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        long rejected = Math.clamp(millis(diagnostics, "rejectedRows"), 0, MAX_REJECTED);
        for (var row : rows) {
            String id = key(row, "id");
            Asset asset = ASSETS.stream().filter(a -> a.id().equals(id)).findFirst().orElse(null);
            if (asset == null) {
                rejected++;
                continue;
            }
            if (!seen.add(id)) {
                quotes.remove(id);
                statuses.put(id, new IngressQuote(id, "REJECTED", "DUPLICATE_ASSET", null));
                rejected++;
                continue;
            }
            Quote clean = quote(asset, row, asOf, now);
            if (clean.value() == null) {
                var identity = instrument(row);
                String reason = identity != null && !asset.kinds().contains(identity.kind()) ? "IDENTITY_MISMATCH" : "INVALID_ROW";
                statuses.put(id, new IngressQuote(id, "REJECTED", reason, null));
                rejected++;
            } else {
                quotes.put(id, clean);
                statuses.put(id, new IngressQuote(id, clean.state(), reason(row, clean, asOf, now),
                        now - clean.quoteTimeUtcMs()));
            }
        }
        var publisherStatuses = diagnostics.path("quotes");
        if (publisherStatuses.isArray() && publisherStatuses.size() <= ASSETS.size()) {
            for (var status : publisherStatuses) {
                String id = key(status, "id");
                String reason = key(status, "reason");
                if (id == null || reason == null || !ROW_REASONS.contains(reason)
                        || ASSETS.stream().noneMatch(a -> a.id().equals(id))) continue;
                var existingStatus = statuses.get(id);
                if (existingStatus != null && "REJECTED".equals(existingStatus.state())) continue;
                Quote q = quotes.get(id);
                // Keep the last price recognizable, but never keep its signal/change live after a producer fault.
                if (q != null) quotes.put(id, new Quote(q.id(), q.name(), q.kind(), q.value(), q.unit(), null, q.changeUnit(),
                        q.quoteTimeUtcMs(), q.receivedAtUtcMs(), q.availableAtUtcMs(), "UNKNOWN",
                        q.source(), q.contract(), null, emptyWindows()));
                statuses.put(id, new IngressQuote(id, "NO_TICK".equals(reason) ? "UNAVAILABLE" : "REJECTED",
                        reason, q == null ? null : Long.valueOf(now - q.quoteTimeUtcMs())));
            }
        }
        return new Batch(asOf, generation, Map.copyOf(quotes), Map.copyOf(statuses), Math.min(rejected, MAX_REJECTED));
    }

    private String reason(JsonNode row, Quote quote, long asOf, long now) {
        return switch (quote.state()) {
            case "LIVE" -> "OK";
            case "CLOSED" -> "MARKET_CLOSED";
            case "STALE" -> now - asOf > MAX_PUBLICATION_AGE ? "PUBLICATION_STALE" : "QUOTE_STALE";
            case "DELAYED" -> "REALTIME".equals(row.path("latency").asText()) && !licensedRealtime
                    ? "REALTIME_DISABLED" : "PROVIDER_DELAYED";
            default -> "UNKNOWN".equals(row.path("session").asText()) ? "SESSION_UNVERIFIED" : "LATENCY_UNVERIFIED";
        };
    }

    private Quote quote(Asset asset, JsonNode row, long asOf, long now) {
        var instrument = instrument(row);
        String session = row.path("session").asText("");
        String latency = row.path("latency").asText("");
        if (instrument == null || !asset.kinds().contains(instrument.kind())
                || !SESSIONS.contains(session) || !LATENCIES.contains(latency)) return missing(asset);
        boolean yield = "NOMINAL_YIELD".equals(instrument.kind());
        Point current = point(row, asOf, yield);
        if (current == null) return missing(asset);
        String state = state(session, latency, now, asOf, current, licensedRealtime);
        String basis = null;
        Double sessionChange = null;
        JsonNode reference = row.path("reference");
        if (reference.isObject() && !"UNKNOWN".equals(session) && !"UNKNOWN".equals(latency)) {
            String b = reference.path("basis").asText("");
            JsonNode from = reference.path("point");
            Point prior = point(from, asOf, yield);
            if (BASES.contains(b) && instrument.equals(instrument(from)) && prior != null
                    && prior.session().equals(key(reference, "sessionId"))
                    && !current.session().equals(prior.session())
                    && prior.quoteTime() < current.quoteTime()
                    && prior.availableAt() <= current.quoteTime()) {
                basis = b;
                sessionChange = delta(yield, current.value(), prior.value());
            }
        }
        Map<String, Window> windows = windows(row.path("history"), instrument, yield, current, state, asOf);
        return new Quote(asset.id(), asset.name(), instrument.kind(), current.value(), unit(asset, instrument.kind()),
                sessionChange, yield ? "bp" : "pct", current.quoteTime(), current.receivedAt(), current.availableAt(),
                state, instrument.source(), instrument.contract(), basis, windows);
    }

    private static Map<String, Window> windows(JsonNode history, Instrument instrument, boolean yield,
            Point current, String state, long asOf) {
        if (!history.isArray() || history.size() > MAX_HISTORY || !Set.of("LIVE", "DELAYED").contains(state))
            return emptyWindows();
        List<Point> points = new ArrayList<>();
        long lastQuote = 0, lastAvailable = 0;
        for (var row : history) {
            Point prior = point(row, asOf, yield);
            if (prior == null || !instrument.equals(instrument(row)) || !prior.session().equals(current.session())
                    || prior.quoteTime() <= lastQuote || prior.quoteTime() >= current.quoteTime()
                    || prior.availableAt() < lastAvailable) return emptyWindows();
            points.add(prior);
            lastQuote = prior.quoteTime();
            lastAvailable = prior.availableAt();
        }
        var map = new LinkedHashMap<String, Window>();
        for (int minutes : HORIZONS) {
            long cutoff = current.quoteTime() - minutes * 60_000L;
            Point prior = null;
            for (Point candidate : points) {
                if (candidate.quoteTime() > cutoff) break;
                if (candidate.availableAt() <= cutoff) prior = candidate;
            }
            Double change = prior != null && cutoff - prior.quoteTime() <= WINDOW_REFERENCE_TOLERANCE_MS
                    ? delta(yield, current.value(), prior.value()) : null;
            map.put(Integer.toString(minutes), change == null ? new Window(null, "UNKNOWN") : new Window(change, state));
        }
        return Map.copyOf(map);
    }

    private static Quote cached(Asset asset, Map<String, Object> macro, Long cacheTime) {
        if (cacheTime != null && macro.get("factors") instanceof List<?> factors) {
            for (Object f : factors) {
                if (f instanceof Map<?, ?> row && asset.id().equals(row.get("code")) && Boolean.TRUE.equals(row.get("ok"))
                        && row.get("price") instanceof Number n && legitimateValue(n.doubleValue(), asset.id().equals("US10Y"))) {
                    // This cache has no consistently reliable market timestamp/reference lineage. Do not invent
                    // either from updatedAt, infer an hour, or silently equate one provider's futures with spot.
                    return new Quote(asset.id(), asset.name(), "MACRO_CACHE", n.doubleValue(), asset.unit(), null,
                            asset.id().equals("US10Y") ? "bp" : "pct", null, null, null,
                            Boolean.TRUE.equals(macro.get("stale")) ? "STALE" : "DELAYED", "既有宏观缓存", null, null, emptyWindows());
                }
            }
        }
        return missing(asset);
    }

    private static Quote missing(Asset a) {
        return new Quote(a.id(), a.name(), null, null, a.unit(), null, a.id().equals("US10Y") ? "bp" : "pct",
                null, null, null, "UNKNOWN", null, null, null, emptyWindows());
    }

    private static Map<String, Window> emptyWindows() {
        var missing = new Window(null, "UNKNOWN");
        return Map.of("5", missing, "15", missing, "60", missing);
    }

    private static Point point(JsonNode node, long cutoff, boolean yield) {
        var raw = node.path("value");
        double v = raw.isNumber() ? raw.doubleValue() : Double.NaN;
        long quote = millis(node, "quoteTimeUtcMs");
        long received = millis(node, "receivedAtUtcMs");
        long available = millis(node, "availableAtUtcMs");
        String session = key(node, "sessionId");
        if (!legitimateValue(v, yield) || session == null || quote <= 0
                || received < quote || available < received || available > cutoff) return null;
        return new Point(v, quote, received, available, session);
    }

    private static Instrument instrument(JsonNode row) {
        String kind = key(row, "kind"), source = key(row, "source"), contract = key(row, "contract");
        return kind == null || source == null || contract == null ? null : new Instrument(kind, source, contract);
    }

    private static String unit(Asset asset, String kind) {
        if ("ZN_FUTURES".equals(kind)) return "points";
        return asset.unit();
    }

    private static boolean legitimateValue(double v, boolean yield) {
        return Double.isFinite(v) && (yield ? v >= -20.0 && v <= 100.0 : v > 0 && v <= 100_000_000);
    }

    private static Double delta(boolean yield, double current, double prior) {
        double out = yield ? (current - prior) * 100.0 : (current / prior - 1.0) * 100.0;
        return Double.isFinite(out) && Math.abs(out) <= 100_000.0 ? out : null;
    }

    private static String state(String session, String latency, long now, long asOf, Point point, boolean licensedRealtime) {
        if (now - asOf > MAX_PUBLICATION_AGE) return "STALE";
        if ("CLOSED".equals(session)) return "CLOSED";
        if ("UNKNOWN".equals(session) || "UNKNOWN".equals(latency)) return "UNKNOWN";
        if ("REALTIME".equals(latency) && licensedRealtime)
            return now - point.quoteTime() <= LIVE_MAX_AGE ? "LIVE" : "STALE";
        return now - point.quoteTime() <= DELAYED_MAX_AGE ? "DELAYED" : "STALE";
    }

    private static String key(JsonNode n, String field) {
        var value = n.path(field);
        String text = value.isTextual() ? value.textValue() : "";
        return ID.matcher(text).matches() ? text : null;
    }

    private static long millis(JsonNode n, String field) {
        var v = n.path(field);
        return v.isIntegralNumber() && v.canConvertToLong() ? v.longValue() : -1;
    }

    private static Path safeConfiguredPath(String configured) {
        if (configured == null || configured.isBlank()) return null;
        try {
            Path path = Path.of(configured);
            return path.isAbsolute() && path.getFileName().toString().endsWith(".json") ? path.normalize() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
