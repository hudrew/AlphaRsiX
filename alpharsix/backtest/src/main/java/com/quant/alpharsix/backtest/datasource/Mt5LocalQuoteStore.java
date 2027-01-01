package com.quant.alpharsix.backtest.datasource;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.spi.HotStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Local MT5 Read-Only Market Data & Native Calendar Cache Store.
 *
 * <p>Receives periodic read-only OHLC bar pushes (M1 / H1 / D1) and optional MT5 native
 * economic calendar events from the local Windows MT5 terminal ({@code AlpharsixBridgeEA.mq5})
 * via {@code POST /api/kline/mt5-ingest}. Zero proxy dependency, zero rate-limits, and 100%
 * broker price alignment.
 */
public final class Mt5LocalQuoteStore {
    private static final Logger log = LoggerFactory.getLogger(Mt5LocalQuoteStore.class);
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();

    private static final int MAX_M1_BARS = 2400;
    private static final int MAX_H1_BARS = 400;
    private static final int MAX_D1_BARS = 120;

    public static final String REDIS_QUOTE_PREFIX = "mt5:quote:";
    public static final String REDIS_BARS_PREFIX = "mt5:bars:";
    public static final String REDIS_META_KEY = "mt5:ingest:meta";
    public static final String REDIS_CALENDAR_KEY = "mt5:calendar";
    private static final Duration HOT_BARS_TTL = Duration.ofDays(7);
    private static final Duration HOT_QUOTE_TTL = Duration.ofHours(6);
    private static final Duration HOT_CALENDAR_TTL = Duration.ofDays(2);

    private static volatile Set<String> canonicalSymbols = defaultCanonicalSymbols();

    private static Set<String> defaultCanonicalSymbols() {
        return com.quant.alpharsix.backtest.loader.InstrumentRegistry.builtInDefaults().all().stream()
                .map(s -> s.symbol().toUpperCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public static void registerCanonicalSymbols(java.util.Collection<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return;
        java.util.Set<String> merged = new java.util.LinkedHashSet<>(canonicalSymbols);
        for (String s : symbols) {
            if (s != null && !s.isBlank()) {
                merged.add(s.trim().toUpperCase(Locale.ROOT));
            }
        }
        canonicalSymbols = Set.copyOf(merged);
    }

    public record QuoteSnapshot(double bid, double ask, double spreadPrice, long updatedAtUtcMs) {}

    public record Mt5CalendarEvent(
            String eventId,
            long eventUtcMs,
            String currency,
            String country,
            String importance,
            String title,
            String actual,
            String forecast,
            String previous
    ) {}

    private final Path barsCachePath;
    private final Path calendarCachePath;
    private final HotStateStore hotStateStore;
    private final Object lock = new Object();

    // symbol -> interval("1m"|"1h"|"1d") -> sorted TreeMap<openSec, KlineBar>
    private final Map<String, Map<String, TreeMap<Long, KlineBar>>> barsBySymbol = new ConcurrentHashMap<>();
    private final Map<String, QuoteSnapshot> quotesBySymbol = new ConcurrentHashMap<>();
    private volatile List<Mt5CalendarEvent> calendarEvents = List.of();
    private volatile long lastIngestUtcMs = 0L;
    private volatile long lastCalendarIngestUtcMs = 0L;
    private volatile String lastAccountId = "";
    private volatile String lastServer = "";
    private volatile long totalIngestRequests = 0L;

    public Mt5LocalQuoteStore(Path outputDir) {
        this(outputDir, HotStateStore.noop());
    }

    public Mt5LocalQuoteStore(Path outputDir, HotStateStore hotStateStore) {
        this.barsCachePath = outputDir != null ? outputDir.resolve("mt5_local_bars_cache.json") : null;
        this.calendarCachePath = outputDir != null ? outputDir.resolve("mt5_local_calendar_cache.json") : null;
        this.hotStateStore = hotStateStore != null ? hotStateStore : HotStateStore.noop();
        if (!hydrateFromHotStateStoreQuietly()) {
            loadDiskCacheQuietly();
        }
    }

    /**
     * Normalizes broker symbol names (e.g. XAUUSDm, XAUUSD.a, EURUSDpro, GOLD) to canonical 6-char symbols.
     */
    public static String normalizeSymbol(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if ("GOLD".equals(upper) || upper.startsWith("GOLD.") || upper.startsWith("GOLD_")) {
            return "XAUUSD";
        }
        if ("SILVER".equals(upper) || upper.startsWith("SILVER.")) {
            return "XAGUSD";
        }
        Set<String> known = canonicalSymbols;
        String alphaOnly = upper.replaceAll("[^A-Z0-9]", "");
        if (known.contains(alphaOnly)) {
            return alphaOnly;
        }
        if (alphaOnly.length() >= 6) {
            String prefix6 = alphaOnly.substring(0, 6);
            if (known.contains(prefix6)) {
                return prefix6;
            }
        }
        for (String canonical : known) {
            if (alphaOnly.contains(canonical)) {
                return canonical;
            }
        }
        return alphaOnly;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> ingest(Map<String, Object> payload) {
        if (payload == null) {
            throw new IllegalArgumentException("MT5 行情上报载荷不能为空");
        }
        long nowMs = System.currentTimeMillis();
        int barsAccepted = 0;
        int symbolsUpdated = 0;
        int calendarAccepted = 0;

        synchronized (lock) {
            if (payload.get("accountId") != null) {
                lastAccountId = String.valueOf(payload.get("accountId")).trim();
            }
            if (payload.get("server") != null) {
                lastServer = String.valueOf(payload.get("server")).trim();
            }

            Object symsObj = payload.get("symbols");
            if (symsObj instanceof List<?> symList) {
                for (Object item : symList) {
                    if (item instanceof Map<?, ?> sm) {
                        int n = ingestSymbolMap((Map<String, Object>) sm, nowMs);
                        if (n > 0) {
                            symbolsUpdated++;
                            barsAccepted += n;
                        }
                    }
                }
            } else if (symsObj instanceof Map<?, ?> symMap) {
                for (Map.Entry<?, ?> e : symMap.entrySet()) {
                    if (e.getKey() != null && e.getValue() instanceof Map<?, ?> rawSm) {
                        Map<String, Object> sm = new LinkedHashMap<>((Map<String, Object>) rawSm);
                        sm.putIfAbsent("symbol", String.valueOf(e.getKey()));
                        int n = ingestSymbolMap(sm, nowMs);
                        if (n > 0) {
                            symbolsUpdated++;
                            barsAccepted += n;
                        }
                    }
                }
            } else if (payload.get("symbol") != null) {
                int n = ingestSymbolMap(payload, nowMs);
                if (n > 0) {
                    symbolsUpdated++;
                    barsAccepted += n;
                }
            }

            if (payload.get("calendarEvents") instanceof List<?> calList && !calList.isEmpty()) {
                List<Mt5CalendarEvent> parsed = new ArrayList<>();
                for (Object obj : calList) {
                    if (obj instanceof Map<?, ?> cm) {
                        Mt5CalendarEvent ev = parseCalendarEvent((Map<String, Object>) cm);
                        if (ev != null) parsed.add(ev);
                    }
                }
                if (!parsed.isEmpty()) {
                    this.calendarEvents = List.copyOf(parsed);
                    this.lastCalendarIngestUtcMs = nowMs;
                    calendarAccepted = parsed.size();
                    saveCalendarCacheQuietly();
                }
            }

            if (barsAccepted > 0 || calendarAccepted > 0) {
                this.lastIngestUtcMs = nowMs;
            }
            this.totalIngestRequests++;
            if (barsAccepted > 0) {
                saveBarsCacheQuietly();
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("serverUtcMs", nowMs);
        out.put("symbolsUpdated", symbolsUpdated);
        out.put("barsAccepted", barsAccepted);
        out.put("calendarAccepted", calendarAccepted);
        out.put("storedSymbols", barsBySymbol.size());
        return out;
    }

    private int ingestSymbolMap(Map<String, Object> sm, long nowMs) {
        String sym = normalizeSymbol(sm.get("symbol") != null ? String.valueOf(sm.get("symbol")) : "");
        if (sym.isBlank()) return 0;

        double bid = toDouble(sm.get("bid"), Double.NaN);
        double ask = toDouble(sm.get("ask"), Double.NaN);
        double spread = toDouble(sm.get("spreadPrice"), Double.NaN);
        if (Double.isFinite(bid) && Double.isFinite(ask) && bid > 0 && ask >= bid) {
            double effSpread = Double.isFinite(spread) && spread > 0 ? spread : (ask - bid);
            QuoteSnapshot q = new QuoteSnapshot(bid, ask, effSpread, nowMs);
            quotesBySymbol.put(sym, q);
            mirrorQuoteToHotStore(sym, q);
        }

        int count = 0;
        count += mergeIntervalBars(sym, "1m", sm.get("m1"), MAX_M1_BARS);
        count += mergeIntervalBars(sym, "1m", sm.get("1m"), MAX_M1_BARS);
        count += mergeIntervalBars(sym, "1h", sm.get("h1"), MAX_H1_BARS);
        count += mergeIntervalBars(sym, "1h", sm.get("1h"), MAX_H1_BARS);
        count += mergeIntervalBars(sym, "1d", sm.get("d1"), MAX_D1_BARS);
        count += mergeIntervalBars(sym, "1d", sm.get("1d"), MAX_D1_BARS);
        return count;
    }

    private int mergeIntervalBars(String sym, String interval, Object rawBars, int maxKeep) {
        if (!(rawBars instanceof List<?> list) || list.isEmpty()) {
            return 0;
        }
        Map<String, TreeMap<Long, KlineBar>> byTf = barsBySymbol.computeIfAbsent(sym, k -> new ConcurrentHashMap<>());
        TreeMap<Long, KlineBar> map = byTf.computeIfAbsent(interval, k -> new TreeMap<>());
        int added = 0;
        for (Object item : list) {
            KlineBar bar = parseBar(item);
            if (bar == null) continue;
            map.put(bar.openSec(), bar);
            added++;
        }
        while (map.size() > maxKeep) {
            map.pollFirstEntry();
        }
        if (added > 0) {
            mirrorBarsToHotStore(sym, interval, list, maxKeep);
        }
        return added;
    }

    private static KlineBar parseBar(Object item) {
        if (item instanceof List<?> arr && arr.size() >= 5) {
            long sec = toEpochSec(arr.get(0));
            double o = toDouble(arr.get(1), Double.NaN);
            double h = toDouble(arr.get(2), Double.NaN);
            double l = toDouble(arr.get(3), Double.NaN);
            double c = toDouble(arr.get(4), Double.NaN);
            long v = arr.size() >= 6 ? Math.max(0L, toLong(arr.get(5), 0L)) : 0L;
            return validBar(sec, o, h, l, c, v);
        }
        if (item instanceof Map<?, ?> m) {
            long sec = toEpochSec(firstNonNull(m, "openSec", "t", "time", "timestamp"));
            double o = toDouble(firstNonNull(m, "open", "o"), Double.NaN);
            double h = toDouble(firstNonNull(m, "high", "h"), Double.NaN);
            double l = toDouble(firstNonNull(m, "low", "l"), Double.NaN);
            double c = toDouble(firstNonNull(m, "close", "c"), Double.NaN);
            long v = Math.max(0L, toLong(firstNonNull(m, "volume", "vol", "v", "tickVol"), 0L));
            return validBar(sec, o, h, l, c, v);
        }
        return null;
    }

    private static KlineBar validBar(long sec, double o, double h, double l, double c, long v) {
        if (sec <= 0 || !Double.isFinite(o) || !Double.isFinite(h) || !Double.isFinite(l) || !Double.isFinite(c)) {
            return null;
        }
        if (o <= 0 || h <= 0 || l <= 0 || c <= 0) return null;
        double hi = Math.max(Math.max(o, c), Math.max(h, l));
        double lo = Math.min(Math.min(o, c), Math.min(h, l));
        return new KlineBar(sec, o, hi, lo, c, v);
    }

    private static Mt5CalendarEvent parseCalendarEvent(Map<String, Object> m) {
        String title = str(firstNonNull(m, "title", "eventName", "name"));
        if (title.isBlank()) return null;
        long utcMs = toEpochMs(firstNonNull(m, "eventUtcMs", "utcMs", "timeUtcMs", "timestampMs", "date"));
        if (utcMs <= 0) return null;
        String currency = str(firstNonNull(m, "currency", "ccy")).toUpperCase(Locale.ROOT);
        if (currency.isBlank()) currency = "USD";
        String country = str(firstNonNull(m, "country"));
        String importance = str(firstNonNull(m, "importance", "impact")).toUpperCase(Locale.ROOT);
        if (importance.isBlank()) importance = "MEDIUM";
        String id = str(firstNonNull(m, "eventId", "id"));
        if (id.isBlank()) {
            id = "MT5_" + currency + "_" + (utcMs / 60_000L) + "_" + Math.abs(title.hashCode() % 100_000);
        }
        return new Mt5CalendarEvent(
                id,
                utcMs,
                currency,
                country,
                importance,
                title,
                str(firstNonNull(m, "actual")),
                str(firstNonNull(m, "forecast")),
                str(firstNonNull(m, "previous"))
        );
    }

    public List<KlineBar> getBars(String symbol, String interval, int limit) {
        String sym = normalizeSymbol(symbol);
        String tf = normalizeInterval(interval);
        synchronized (lock) {
            Map<String, TreeMap<Long, KlineBar>> byTf = barsBySymbol.get(sym);
            if (byTf == null) return List.of();
            TreeMap<Long, KlineBar> map = byTf.get(tf);
            if (map == null || map.isEmpty()) {
                // Fallback: derive H1 from M1 if H1 wasn't pushed separately
                if ("1h".equals(tf) && byTf.containsKey("1m")) {
                    return deriveHigherInterval(byTf.get("1m"), 3600L, limit);
                }
                return List.of();
            }
            List<KlineBar> all = new ArrayList<>(map.values());
            if (limit > 0 && all.size() > limit) {
                return List.copyOf(all.subList(all.size() - limit, all.size()));
            }
            return List.copyOf(all);
        }
    }

    private static List<KlineBar> deriveHigherInterval(TreeMap<Long, KlineBar> m1, long bucketSec, int limit) {
        if (m1 == null || m1.isEmpty()) return List.of();
        TreeMap<Long, KlineBar> agg = new TreeMap<>();
        for (KlineBar b : m1.values()) {
            long key = (b.openSec() / bucketSec) * bucketSec;
            KlineBar cur = agg.get(key);
            if (cur == null) {
                agg.put(key, new KlineBar(key, b.open(), b.high(), b.low(), b.close(), b.volume()));
            } else {
                agg.put(key, new KlineBar(
                        key, cur.open(), Math.max(cur.high(), b.high()), Math.min(cur.low(), b.low()),
                        b.close(), cur.volume() + b.volume()));
            }
        }
        List<KlineBar> list = new ArrayList<>(agg.values());
        return (limit > 0 && list.size() > limit) ? List.copyOf(list.subList(list.size() - limit, list.size())) : List.copyOf(list);
    }

    public QuoteSnapshot getQuote(String symbol) {
        return quotesBySymbol.get(normalizeSymbol(symbol));
    }

    public List<Mt5CalendarEvent> getCalendarEvents() {
        return calendarEvents;
    }

    public long getLastIngestUtcMs() {
        return lastIngestUtcMs;
    }

    public long getLastCalendarIngestUtcMs() {
        return lastCalendarIngestUtcMs;
    }

    public Map<String, Object> getStatus() {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            Map<String, Object> symDetails = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, TreeMap<Long, KlineBar>>> e : barsBySymbol.entrySet()) {
                String sym = e.getKey();
                TreeMap<Long, KlineBar> m1 = e.getValue().get("1m");
                TreeMap<Long, KlineBar> h1 = e.getValue().get("1h");
                TreeMap<Long, KlineBar> d1 = e.getValue().get("1d");
                KlineBar latestM1 = (m1 != null && !m1.isEmpty()) ? m1.lastEntry().getValue() : null;
                QuoteSnapshot q = quotesBySymbol.get(sym);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("m1Count", m1 != null ? m1.size() : 0);
                item.put("h1Count", h1 != null ? h1.size() : 0);
                item.put("d1Count", d1 != null ? d1.size() : 0);
                item.put("lastBarUtcIso", latestM1 != null ? Instant.ofEpochSecond(latestM1.openSec()).toString() : null);
                item.put("lastClose", latestM1 != null ? latestM1.close() : null);
                if (q != null) {
                    item.put("bid", q.bid());
                    item.put("ask", q.ask());
                    item.put("spreadPrice", q.spreadPrice());
                }
                symDetails.put(sym, item);
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("online", lastIngestUtcMs > 0 && (now - lastIngestUtcMs) <= 180_000L);
            out.put("lastAccountId", lastAccountId);
            out.put("lastServer", lastServer);
            out.put("lastIngestUtcMs", lastIngestUtcMs);
            out.put("lastIngestUtcIso", lastIngestUtcMs > 0 ? Instant.ofEpochMilli(lastIngestUtcMs).toString() : null);
            out.put("ageSec", lastIngestUtcMs > 0 ? Math.max(0L, (now - lastIngestUtcMs) / 1000L) : -1L);
            out.put("totalIngestRequests", totalIngestRequests);
            out.put("symbolCount", symDetails.size());
            out.put("calendarCount", calendarEvents.size());
            out.put("lastCalendarIngestUtcMs", lastCalendarIngestUtcMs);
            out.put("symbols", symDetails);
            return out;
        }
    }

    private void saveBarsCacheQuietly() {
        mirrorMetaToHotStore();
        if (barsCachePath == null) return;
        try {
            if (barsCachePath.getParent() != null) Files.createDirectories(barsCachePath.getParent());
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("lastIngestUtcMs", lastIngestUtcMs);
            root.put("lastAccountId", lastAccountId);
            root.put("lastServer", lastServer);
            Map<String, Object> syms = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, TreeMap<Long, KlineBar>>> e : barsBySymbol.entrySet()) {
                Map<String, Object> tfMap = new LinkedHashMap<>();
                for (Map.Entry<String, TreeMap<Long, KlineBar>> tfe : e.getValue().entrySet()) {
                    List<List<Object>> compact = new ArrayList<>();
                    // Persist up to latest 900 bars per TF so disk cache stays fast & compact
                    NavigableMap<Long, KlineBar> map = tfe.getValue();
                    List<KlineBar> vals = new ArrayList<>(map.values());
                    int start = Math.max(0, vals.size() - 900);
                    for (int i = start; i < vals.size(); i++) {
                        KlineBar b = vals.get(i);
                        compact.add(List.of(b.openSec(), b.open(), b.high(), b.low(), b.close(), b.volume()));
                    }
                    tfMap.put(tfe.getKey(), compact);
                }
                syms.put(e.getKey(), tfMap);
            }
            root.put("symbols", syms);
            writeAtomic(barsCachePath, JSON.writeValueAsString(root));
        } catch (Exception ex) {
            log.debug("Failed to persist MT5 local bars cache: {}", ex.getMessage());
        }
    }

    private void saveCalendarCacheQuietly() {
        try {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("lastCalendarIngestUtcMs", lastCalendarIngestUtcMs);
            root.put("events", calendarEvents);
            String payload = JSON.writeValueAsString(root);
            if (hotStateStore.isAvailable()) {
                hotStateStore.set(REDIS_CALENDAR_KEY, payload, HOT_CALENDAR_TTL);
            }
            if (calendarCachePath != null) {
                if (calendarCachePath.getParent() != null) Files.createDirectories(calendarCachePath.getParent());
                writeAtomic(calendarCachePath, payload);
            }
        } catch (Exception ex) {
            log.debug("Failed to persist MT5 local calendar cache: {}", ex.getMessage());
        }
    }

    private void mirrorQuoteToHotStore(String sym, QuoteSnapshot q) {
        if (!hotStateStore.isAvailable()) return;
        try {
            String key = REDIS_QUOTE_PREFIX + sym;
            hotStateStore.hset(key, "bid", String.valueOf(q.bid()), HOT_QUOTE_TTL);
            hotStateStore.hset(key, "ask", String.valueOf(q.ask()), HOT_QUOTE_TTL);
            hotStateStore.hset(key, "spreadPrice", String.valueOf(q.spreadPrice()), HOT_QUOTE_TTL);
            hotStateStore.hset(key, "updatedAtUtcMs", String.valueOf(q.updatedAtUtcMs()), HOT_QUOTE_TTL);
        } catch (Exception ex) {
            log.debug("Failed to mirror quote {} to {}: {}", sym, hotStateStore.backendName(), ex.getMessage());
        }
    }

    private void mirrorBarsToHotStore(String sym, String interval, List<?> rawBars, int maxKeep) {
        if (!hotStateStore.isAvailable() || rawBars == null || rawBars.isEmpty()) return;
        try {
            String key = REDIS_BARS_PREFIX + sym + ":" + interval;
            for (Object item : rawBars) {
                KlineBar b = parseBar(item);
                if (b == null) continue;
                String compact = JSON.writeValueAsString(List.of(b.openSec(), b.open(), b.high(), b.low(), b.close(), b.volume()));
                hotStateStore.zaddAndTrim(key, b.openSec(), compact, maxKeep, HOT_BARS_TTL);
            }
        } catch (Exception ex) {
            log.debug("Failed to mirror bars {}:{} to {}: {}", sym, interval, hotStateStore.backendName(), ex.getMessage());
        }
    }

    private void mirrorMetaToHotStore() {
        if (!hotStateStore.isAvailable()) return;
        try {
            hotStateStore.hset(REDIS_META_KEY, "lastIngestUtcMs", String.valueOf(lastIngestUtcMs), HOT_BARS_TTL);
            hotStateStore.hset(REDIS_META_KEY, "lastAccountId", lastAccountId != null ? lastAccountId : "", HOT_BARS_TTL);
            hotStateStore.hset(REDIS_META_KEY, "lastServer", lastServer != null ? lastServer : "", HOT_BARS_TTL);
            hotStateStore.hset(REDIS_META_KEY, "symbols", String.join(",", barsBySymbol.keySet()), HOT_BARS_TTL);
        } catch (Exception ex) {
            log.debug("Failed to mirror MT5 meta to {}: {}", hotStateStore.backendName(), ex.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private boolean hydrateFromHotStateStoreQuietly() {
        if (!hotStateStore.isAvailable()) return false;
        boolean hydratedAny = false;
        try {
            Map<String, String> meta = hotStateStore.hgetAll(REDIS_META_KEY);
            if (meta != null && !meta.isEmpty()) {
                this.lastIngestUtcMs = toLong(meta.get("lastIngestUtcMs"), 0L);
                this.lastAccountId = str(meta.get("lastAccountId"));
                this.lastServer = str(meta.get("lastServer"));
                String symsCsv = str(meta.get("symbols"));
                if (!symsCsv.isBlank()) {
                    for (String rawSym : symsCsv.split(",")) {
                        String sym = normalizeSymbol(rawSym);
                        if (sym.isBlank()) continue;
                        hydratedAny |= hydrateIntervalFromHotStore(sym, "1m", MAX_M1_BARS);
                        hydratedAny |= hydrateIntervalFromHotStore(sym, "1h", MAX_H1_BARS);
                        hydratedAny |= hydrateIntervalFromHotStore(sym, "1d", MAX_D1_BARS);
                        Map<String, String> qMap = hotStateStore.hgetAll(REDIS_QUOTE_PREFIX + sym);
                        if (qMap != null && !qMap.isEmpty()) {
                            double bid = toDouble(qMap.get("bid"), Double.NaN);
                            double ask = toDouble(qMap.get("ask"), Double.NaN);
                            double spread = toDouble(qMap.get("spreadPrice"), Double.NaN);
                            long ts = toLong(qMap.get("updatedAtUtcMs"), 0L);
                            if (Double.isFinite(bid) && Double.isFinite(ask) && bid > 0 && ask >= bid) {
                                quotesBySymbol.put(sym, new QuoteSnapshot(bid, ask, Double.isFinite(spread) ? spread : (ask - bid), ts));
                            }
                        }
                    }
                }
            }
            Optional<String> rawCal = hotStateStore.get(REDIS_CALENDAR_KEY);
            if (rawCal.isPresent() && !rawCal.get().isBlank()) {
                Map<String, Object> root = JSON.readValue(rawCal.get(), new TypeReference<>() {});
                if (root != null) {
                    this.lastCalendarIngestUtcMs = toLong(root.get("lastCalendarIngestUtcMs"), 0L);
                    if (root.get("events") instanceof List<?> evs) {
                        List<Mt5CalendarEvent> parsed = new ArrayList<>();
                        for (Object o : evs) {
                            if (o instanceof Map<?, ?> cm) {
                                Mt5CalendarEvent ev = parseCalendarEvent((Map<String, Object>) cm);
                                if (ev != null) parsed.add(ev);
                            }
                        }
                        if (!parsed.isEmpty()) {
                            this.calendarEvents = List.copyOf(parsed);
                            hydratedAny = true;
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("Failed to hydrate MT5 local store from {}: {}", hotStateStore.backendName(), ex.getMessage());
            return false;
        }
        return hydratedAny;
    }

    private boolean hydrateIntervalFromHotStore(String sym, String interval, int maxKeep) {
        List<String> members = hotStateStore.zrangeAll(REDIS_BARS_PREFIX + sym + ":" + interval);
        if (members == null || members.isEmpty()) return false;
        Map<String, TreeMap<Long, KlineBar>> byTf = barsBySymbol.computeIfAbsent(sym, k -> new ConcurrentHashMap<>());
        TreeMap<Long, KlineBar> map = byTf.computeIfAbsent(interval, k -> new TreeMap<>());
        int loaded = 0;
        for (String m : members) {
            try {
                List<Object> arr = JSON.readValue(m, new TypeReference<>() {});
                KlineBar b = parseBar(arr);
                if (b != null) {
                    map.put(b.openSec(), b);
                    loaded++;
                }
            } catch (Exception ex) {
                log.debug("Skipping malformed cached K-line bar for {} {}: {}", sym, interval, ex.getMessage());
            }
        }
        while (map.size() > maxKeep) {
            map.pollFirstEntry();
        }
        return loaded > 0;
    }

    @SuppressWarnings("unchecked")
    private void loadDiskCacheQuietly() {
        if (barsCachePath != null && Files.exists(barsCachePath)) {
            try {
                Map<String, Object> root = JSON.readValue(
                        Files.readString(barsCachePath, StandardCharsets.UTF_8), new TypeReference<>() {});
                if (root != null) {
                    this.lastIngestUtcMs = toLong(root.get("lastIngestUtcMs"), 0L);
                    this.lastAccountId = str(root.get("lastAccountId"));
                    this.lastServer = str(root.get("lastServer"));
                    if (root.get("symbols") instanceof Map<?, ?> syms) {
                        for (Map.Entry<?, ?> e : syms.entrySet()) {
                            String sym = normalizeSymbol(String.valueOf(e.getKey()));
                            if (sym.isBlank() || !(e.getValue() instanceof Map<?, ?> tfMap)) continue;
                            mergeIntervalBars(sym, "1m", tfMap.get("1m"), MAX_M1_BARS);
                            mergeIntervalBars(sym, "1h", tfMap.get("1h"), MAX_H1_BARS);
                            mergeIntervalBars(sym, "1d", tfMap.get("1d"), MAX_D1_BARS);
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("Failed to load MT5 local bars cache: {}", ex.getMessage());
            }
        }
        if (calendarCachePath != null && Files.exists(calendarCachePath)) {
            try {
                Map<String, Object> root = JSON.readValue(
                        Files.readString(calendarCachePath, StandardCharsets.UTF_8), new TypeReference<>() {});
                if (root != null) {
                    this.lastCalendarIngestUtcMs = toLong(root.get("lastCalendarIngestUtcMs"), 0L);
                    if (root.get("events") instanceof List<?> evs) {
                        List<Mt5CalendarEvent> parsed = new ArrayList<>();
                        for (Object o : evs) {
                            if (o instanceof Map<?, ?> cm) {
                                Mt5CalendarEvent ev = parseCalendarEvent((Map<String, Object>) cm);
                                if (ev != null) parsed.add(ev);
                            }
                        }
                        this.calendarEvents = List.copyOf(parsed);
                    }
                }
            } catch (Exception ex) {
                log.debug("Failed to load MT5 local calendar cache: {}", ex.getMessage());
            }
        }
    }

    private static void writeAtomic(Path path, String content) throws IOException {
        Path tmp = path.getParent().resolve("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String normalizeInterval(String interval) {
        if (interval == null) return "1m";
        return switch (interval.trim().toLowerCase(Locale.ROOT)) {
            case "1h", "h1", "60m" -> "1h";
            case "1d", "d1", "1day" -> "1d";
            default -> "1m";
        };
    }

    private static Object firstNonNull(Map<?, ?> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v != null) return v;
        }
        return null;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static double toDouble(Object o, double def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(o).trim()); } catch (Exception e) { return def; }
    }

    private static long toLong(Object o, long def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(o).trim()); } catch (Exception e) { return def; }
    }

    private static long toEpochSec(Object o) {
        if (o == null) return -1L;
        if (o instanceof Number n) {
            long val = n.longValue();
            return val > 10_000_000_000L ? val / 1000L : val;
        }
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) return -1L;
        try {
            long val = Long.parseLong(s);
            return val > 10_000_000_000L ? val / 1000L : val;
        } catch (NumberFormatException ignored) {}
        try {
            return Instant.parse(s).getEpochSecond();
        } catch (Exception ignored) {}
        return -1L;
    }

    private static long toEpochMs(Object o) {
        if (o == null) return -1L;
        if (o instanceof Number n) {
            long val = n.longValue();
            return val > 10_000_000_000L ? val : val * 1000L;
        }
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) return -1L;
        try {
            long val = Long.parseLong(s);
            return val > 10_000_000_000L ? val : val * 1000L;
        } catch (NumberFormatException ignored) {}
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (Exception ignored) {}
        return -1L;
    }
}
