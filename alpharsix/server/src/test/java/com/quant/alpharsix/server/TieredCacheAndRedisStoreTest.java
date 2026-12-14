package com.quant.alpharsix.server;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.server.framework.cache.TieredHotStateCache;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.caffeine.CaffeineCache;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies L1 Caffeine + L2 {@link HotStateStore} tiered cache behavior, typed list deserialization,
 * cross-tier eviction, and fault tolerance.
 */
class TieredCacheAndRedisStoreTest {

    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();

    @Test
    @SuppressWarnings("unchecked")
    void tieredCacheHydratesL1FromL2AndEvictsBoth() {
        FakeStore l2 = new FakeStore();
        TieredHotStateCache writerCache = buildCalendarCache(l2);

        EconomicCalendarService.CalendarItem item = new EconomicCalendarService.CalendarItem(
                "ev1", 1_733_900_000_000L, "2024-12-11T08:00:00Z", "USD", "US", "HIGH", "NFP",
                "210K", "190K", "185K", "EMPLOYMENT", "INVERSE", "HIGH", "POSITIVE",
                1_733_899_100_000L, 1_733_900_900_000L, List.of("XAUUSD"), "TEST", ""
        );
        writerCache.put("events_all", List.of(item));

        // Fresh cache (empty L1 Caffeine) hits L2 and restores strongly-typed CalendarItem list
        TieredHotStateCache readerCache = buildCalendarCache(l2);
        Cache.ValueWrapper hit = readerCache.get("events_all");
        assertNotNull(hit);
        List<EconomicCalendarService.CalendarItem> restored = (List<EconomicCalendarService.CalendarItem>) hit.get();
        assertNotNull(restored);
        assertEquals(1, restored.size());
        assertEquals("NFP", restored.get(0).eventName());
        assertEquals("USD", restored.get(0).currency());

        // clear() evicts both L1 and L2
        readerCache.clear();
        assertNull(buildCalendarCache(l2).get("events_all"));
    }

    @Test
    void tieredCacheDegradesGracefullyWhenL2Unavailable() {
        FakeStore l2 = new FakeStore();
        l2.available = false;
        CaffeineCache l1 = new CaffeineCache("macroContext", Caffeine.newBuilder().maximumSize(16).build());
        TieredHotStateCache cache = new TieredHotStateCache(
                l1, l2, Duration.ofSeconds(60), mapper, new TypeReference<Map<String, Object>>() {}, Set.of("context")
        );
        cache.put("context", Map.of("dxyBias", "BULLISH"));
        assertNotNull(cache.get("context"));
        assertEquals("BULLISH", ((Map<?, ?>) cache.get("context").get()).get("dxyBias"));
    }

    private TieredHotStateCache buildCalendarCache(HotStateStore l2) {
        CaffeineCache l1 = new CaffeineCache("calendarEvents", Caffeine.newBuilder().maximumSize(16).build());
        return new TieredHotStateCache(
                l1,
                l2,
                Duration.ofSeconds(120),
                mapper,
                new TypeReference<List<EconomicCalendarService.CalendarItem>>() {},
                Set.of("events_all")
        );
    }

    private static final class FakeStore implements HotStateStore {
        volatile boolean available = true;
        final Map<String, String> kv = new ConcurrentHashMap<>();

        @Override public String backendName() { return "FAKE_REDIS"; }
        @Override public boolean isAvailable() { return available; }
        @Override public Optional<String> get(String key) { return available ? Optional.ofNullable(kv.get(key)) : Optional.empty(); }
        @Override public void set(String key, String value, Duration ttl) { if (available) kv.put(key, value); }
        @Override public Optional<Boolean> setIfAbsent(String key, String value, Duration ttl) {
            return available ? Optional.of(kv.putIfAbsent(key, value) == null) : Optional.empty();
        }
        @Override public void delete(String key) { if (available) kv.remove(key); }
        @Override public void hset(String key, String field, String value, Duration ttl) {}
        @Override public Optional<String> hget(String key, String field) { return Optional.empty(); }
        @Override public Map<String, String> hgetAll(String key) { return Map.of(); }
        @Override public void zaddAndTrim(String key, double score, String member, int maxEntries, Duration ttl) {}
        @Override public List<String> zrangeAll(String key) { return List.of(); }
        @Override public void lpushAndTrim(String key, String value, int maxEntries, Duration ttl) {}
        @Override public List<String> lrange(String key, int start, int stop) { return List.of(); }
    }
}
