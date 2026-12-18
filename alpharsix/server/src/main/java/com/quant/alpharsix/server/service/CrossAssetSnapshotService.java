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
    private final boolean licensedRealtime;
    private final Supplier<Map<String, Object>> cachedMacro;
    private final Clock clock;

    public record Snapshot(Long asOfUtcMs, String generation, List<Quote> quotes, List<Prediction> predictions) {}
    public record Quote(String id, String name, String kind, Double value, String unit, Double change, String changeUnit,
                        Long quoteTimeUtcMs, Long receivedAtUtcMs, Long availableAtUtcMs, String state,
                        String source, String contract, String reference, Map<String, Window> windows) {}
    public record Window(Double change, String state) {}
    public record Prediction(int horizonMinutes, String state, String bias, Long issuedAtUtcMs,
                             Long maturityUtcMs, String reason, List<String> drivers) {}

    private record Asset(String id, String name, String unit, Set<String> kinds) {}
    private record Instrument(String kind, String source, String contract) {}
    private record Point(double value, long quoteTime, long receivedAt, long availableAt, String session) {}
    private record Batch(long asOf, String generation, Map<String, Quote> quotes) {}

    @Autowired
    public CrossAssetSnapshotService(MacroFactorService macro,
            @Value("${alpharsix.cross-assets.snapshot:${ALPHARSIX_CROSS_ASSET_SNAPSHOT:}}") String file,
            @Value("${alpharsix.cross-assets.realtime-enabled:${ALPHARSIX_CROSS_ASSET_REALTIME_ENABLED:false}}") boolean licensedRealtime) {
        this(file, licensedRealtime, macro::peekCachedContext, Clock.systemUTC());
    }

    CrossAssetSnapshotService(String file, boolean licensedRealtime, Supplier<Map<String, Object>> cachedMacro, Clock clock) {
        this.publication = safeConfiguredPath(file);
        this.licensedRealtime = licensedRealtime;
        this.cachedMacro = cachedMacro;
        this.clock = clock;
    }

    public Snapshot read() {
        long now = clock.millis();
        Batch fresh = readPublication(now);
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
        return new Snapshot(fresh == null ? cacheTime : Long.valueOf(fresh.asOf()),
                fresh == null ? cacheTime == null ? null : "macro-cache-" + cacheTime : fresh.generation(), quotes, predictions);
    }

    private static boolean isLive(List<Quote> quotes, String id, Set<String> kinds) {
        return quotes.stream().anyMatch(q -> id.equals(q.id()) && "LIVE".equals(q.state()) && kinds.contains(q.kind()));
    }

    private Batch readPublication(long now) {
        if (publication == null || !Files.isRegularFile(publication, LinkOption.NOFOLLOW_LINKS)) return null;
        // The publisher is deployment-owned and must rename atomically on the same filesystem.
        // Opening once and reading a bounded immutable publication avoids mixing generations during replacement.
        try (var in = Files.newInputStream(publication, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(MAX_BYTES + 1);
            if (data.length == 0 || data.length > MAX_BYTES) return null;
            JsonNode root = JsonYamlMappers.json().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(data);
            long asOf = millis(root, "asOfUtcMs");
            String generation = key(root, "generation");
            var rows = root.path("quotes");
            if (!SCHEMA.equals(root.path("schema").asText()) || generation == null
                    || asOf <= 0 || asOf > now || !rows.isArray() || rows.size() > ASSETS.size()) return null;
            Map<String, Quote> result = new LinkedHashMap<>();
            for (var row : rows) {
                String id = key(row, "id");
                Asset asset = ASSETS.stream().filter(a -> a.id().equals(id)).findFirst().orElse(null);
                if (asset == null || result.putIfAbsent(id, quote(asset, row, asOf, now)) != null) return null;
            }
            return new Batch(asOf, generation, Map.copyOf(result));
        } catch (IOException | RuntimeException ignored) {
            // Do not surface absolute paths or untrusted provider data in monitoring/error output.
            return null;
        }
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
