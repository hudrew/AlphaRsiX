package com.quant.alpharsix.backtest;

import com.quant.alpharsix.ai.cache.DeterministicAiResponseCache;
import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.backtest.datasource.KlineBar;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.loader.WebhookAlertNotifier;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.spi.HotStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Redis-compatible {@link HotStateStore} integration across AI deterministic cache,
 * webhook alert deduplication, MT5 local quote store, MT5 strategy control hot state, and event bus.
 */
class HotStateStoreIntegrationTest {

    @AfterEach
    void resetStaticStores() {
        DeterministicAiResponseCache.setSharedHotStateStore(HotStateStore.noop());
        WebhookAlertNotifier.setDedupStore(HotStateStore.noop());
        WebhookAlertNotifier.clearLocalDedupCacheForTest();
    }

    @Test
    void aiCacheSharesEntriesAcrossInstancesViaHotStateStore() {
        InMemoryHotStateStore store = new InMemoryHotStateStore();
        DeterministicAiResponseCache writer = new DeterministicAiResponseCache(null, store);
        AiAlpharsixAssessment sample = new AiAlpharsixAssessment(
                "XAUUSD", Timeframe.H1, 1_700_000_000_000L,
                "MOCK", "mock-v1", "hash_abc123",
                MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH, 0.88,
                true, false, List.of("BREAKOUT"), "Trend confirmed", 120L, false
        );
        writer.put(sample);

        // Fresh cache instance with no JSONL file hydrates directly from L2 HotStateStore
        DeterministicAiResponseCache reader = new DeterministicAiResponseCache(null, store);
        Optional<AiAlpharsixAssessment> hit = reader.get("hash_abc123");
        assertTrue(hit.isPresent());
        assertEquals("XAUUSD", hit.get().symbol());
        assertEquals(MarketAlpharsix.HIGH_VOL_TREND, hit.get().aiAlpharsix());
        assertTrue(hit.get().fromCache());
        assertEquals(0L, hit.get().latencyMs());
    }

    @Test
    void webhookDedupSurvivesLocalRestartAndFallsBackWhenUnavailable() {
        InMemoryHotStateStore store = new InMemoryHotStateStore();
        WebhookAlertNotifier.setDedupStore(store);
        WebhookAlertNotifier.clearLocalDedupCacheForTest();

        assertTrue(WebhookAlertNotifier.tryClaimDelivery("dingtalk-1", "alert-999"));
        // Simulate container restart by clearing JVM local set
        WebhookAlertNotifier.clearLocalDedupCacheForTest();
        // Redis-backed HotStateStore still blocks duplicate delivery
        assertFalse(WebhookAlertNotifier.tryClaimDelivery("dingtalk-1", "alert-999"));
        // Different channel is independent
        assertTrue(WebhookAlertNotifier.tryClaimDelivery("feishu-2", "alert-999"));

        // Unavailable store gracefully degrades to JVM local set
        store.available = false;
        WebhookAlertNotifier.clearLocalDedupCacheForTest();
        assertTrue(WebhookAlertNotifier.tryClaimDelivery("dingtalk-1", "alert-fallback"));
        assertFalse(WebhookAlertNotifier.tryClaimDelivery("dingtalk-1", "alert-fallback"));
    }

    @Test
    void mt5LocalQuoteStoreHydratesBarsQuotesAndCalendarFromHotStateStore(@TempDir Path tempDir) {
        InMemoryHotStateStore store = new InMemoryHotStateStore();
        Mt5LocalQuoteStore writer = new Mt5LocalQuoteStore(null, store);
        long openSec = 1_733_900_400L;
        Map<String, Object> payload = Map.of(
                "accountId", "MT5_LIVE_1001",
                "server", "Broker-Demo",
                "symbols", List.of(Map.of(
                        "symbol", "XAUUSDm",
                        "bid", 2650.25,
                        "ask", 2650.55,
                        "m1", List.of(List.of(openSec, 2649.0, 2651.0, 2648.5, 2650.3, 120))
                )),
                "calendarEvents", List.of(Map.of(
                        "eventId", "ev_cpi_1",
                        "eventUtcMs", 1_733_904_000_000L,
                        "currency", "USD",
                        "importance", "HIGH",
                        "title", "US CPI YoY"
                ))
        );
        Map<String, Object> res = writer.ingest(payload);
        assertEquals(1, res.get("barsAccepted"));
        assertEquals(1, res.get("calendarAccepted"));

        // Hydrate brand new instance with empty disk directory -> should recover fully from HotStateStore
        Mt5LocalQuoteStore hydrated = new Mt5LocalQuoteStore(tempDir, store);
        List<KlineBar> bars = hydrated.getBars("XAUUSD", "1m", 10);
        assertEquals(1, bars.size());
        assertEquals(openSec, bars.get(0).openSec());
        assertEquals(2650.3, bars.get(0).close(), 1e-6);
        assertEquals(1, hydrated.getCalendarEvents().size());
        assertEquals("US CPI YoY", hydrated.getCalendarEvents().get(0).title());
        assertNotNull(hydrated.getQuote("XAUUSD"));
        assertEquals(2650.25, hydrated.getQuote("XAUUSD").bid(), 1e-6);
    }

    @Test
    void mt5ControlServiceMirrorsAccountHotStateAndHydratesEquityCurves(@TempDir Path dir1, @TempDir Path dir2) {
        InMemoryHotStateStore store = new InMemoryHotStateStore();
        try (AdminEventBus bus1 = new AdminEventBus(store);
             Mt5StrategyControlService svc1 = new Mt5StrategyControlService(
                     dir1.resolve("mt5-strategies.yaml"), dir1, bus1, null, store)) {

            Mt5StrategyControlService.HeartbeatPayload hb = new Mt5StrategyControlService.HeartbeatPayload();
            hb.setAccountId("REAL_888");
            hb.setServer("DemoServer");
            hb.setBalance(10_000.0);
            hb.setEquity(10_125.5);
            hb.setFloatingPnl(125.5);
            hb.setTradeAllowed(true);
            Map<String, Object> resp = svc1.processHeartbeat(hb);
            assertEquals(Boolean.TRUE, resp.get("ok"));

            Map<String, String> hotAcc = store.hgetAll(Mt5StrategyControlService.REDIS_ACCOUNT_PREFIX + "REAL_888");
            assertEquals("true", hotAcc.get("online"));
            assertEquals("10125.5", hotAcc.get("equity"));
            assertTrue(store.get(Mt5StrategyControlService.REDIS_EQUITY_CURVES_KEY).isPresent());
        }

        // Brand new control service in clean directory recovers today's equity curve from HotStateStore
        try (AdminEventBus bus2 = new AdminEventBus(store);
             Mt5StrategyControlService svc2 = new Mt5StrategyControlService(
                     dir2.resolve("mt5-strategies.yaml"), dir2, bus2, null, store)) {
            Map<String, Object> overview = svc2.getOverview("REAL_888");
            assertNotNull(overview);
            assertFalse(bus2.recentEvents().isEmpty());
        }
    }

    @Test
    void adminEventBusHydratesRecentEventsInChronologicalOrder() {
        InMemoryHotStateStore store = new InMemoryHotStateStore();
        try (AdminEventBus bus1 = new AdminEventBus(store)) {
            bus1.publish("MT5_PNL_UPDATE", Map.of("seq", 1));
            bus1.publish("LIVE_REFRESH", Map.of("seq", 2));
        }
        try (AdminEventBus bus2 = new AdminEventBus(store)) {
            List<Map<String, Object>> events = bus2.recentEvents();
            assertEquals(2, events.size());
            assertEquals("MT5_PNL_UPDATE", events.get(0).get("type"));
            assertEquals("LIVE_REFRESH", events.get(1).get("type"));
        }
    }

    /**
     * Deterministic in-memory {@link HotStateStore} simulating Redis commands for unit tests.
     */
    static final class InMemoryHotStateStore implements HotStateStore {
        volatile boolean available = true;
        final Map<String, String> values = new ConcurrentHashMap<>();
        final Map<String, Map<String, String>> hashes = new ConcurrentHashMap<>();
        final Map<String, NavigableMap<Double, String>> zsets = new ConcurrentHashMap<>();
        final Map<String, Deque<String>> lists = new ConcurrentHashMap<>();

        @Override
        public String backendName() {
            return "IN_MEMORY_FAKE_REDIS";
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public long pingLatencyMs() {
            return available ? 0L : -1L;
        }

        @Override
        public Optional<String> get(String key) {
            return available ? Optional.ofNullable(values.get(key)) : Optional.empty();
        }

        @Override
        public void set(String key, String value, Duration ttl) {
            if (available) values.put(key, value);
        }

        @Override
        public Optional<Boolean> setIfAbsent(String key, String value, Duration ttl) {
            if (!available) return Optional.empty();
            return Optional.of(values.putIfAbsent(key, value) == null);
        }

        @Override
        public void delete(String key) {
            if (!available) return;
            values.remove(key);
            hashes.remove(key);
            zsets.remove(key);
            lists.remove(key);
        }

        @Override
        public void hset(String key, String field, String value, Duration ttl) {
            if (!available) return;
            hashes.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).put(field, value);
        }

        @Override
        public Optional<String> hget(String key, String field) {
            if (!available) return Optional.empty();
            Map<String, String> map = hashes.get(key);
            return map != null ? Optional.ofNullable(map.get(field)) : Optional.empty();
        }

        @Override
        public Map<String, String> hgetAll(String key) {
            if (!available) return Map.of();
            Map<String, String> map = hashes.get(key);
            return map != null ? new LinkedHashMap<>(map) : Map.of();
        }

        @Override
        public void zaddAndTrim(String key, double score, String member, int maxEntries, Duration ttl) {
            if (!available) return;
            NavigableMap<Double, String> zset = zsets.computeIfAbsent(key, k -> new TreeMap<>(Comparator.naturalOrder()));
            synchronized (zset) {
                zset.put(score, member);
                while (maxEntries > 0 && zset.size() > maxEntries) {
                    zset.pollFirstEntry();
                }
            }
        }

        @Override
        public List<String> zrangeAll(String key) {
            if (!available) return List.of();
            NavigableMap<Double, String> zset = zsets.get(key);
            if (zset == null) return List.of();
            synchronized (zset) {
                return new ArrayList<>(zset.values());
            }
        }

        @Override
        public void lpushAndTrim(String key, String value, int maxEntries, Duration ttl) {
            if (!available) return;
            Deque<String> deque = lists.computeIfAbsent(key, k -> new ArrayDeque<>());
            synchronized (deque) {
                deque.addFirst(value);
                while (maxEntries > 0 && deque.size() > maxEntries) {
                    deque.removeLast();
                }
            }
        }

        @Override
        public List<String> lrange(String key, int start, int stop) {
            if (!available) return List.of();
            Deque<String> deque = lists.get(key);
            if (deque == null) return List.of();
            synchronized (deque) {
                List<String> all = new ArrayList<>(deque);
                if (start >= all.size()) return List.of();
                int end = Math.min(all.size() - 1, stop < 0 ? all.size() - 1 : stop);
                return new ArrayList<>(all.subList(Math.max(0, start), end + 1));
            }
        }
    }
}
