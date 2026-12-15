package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.spi.HotStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/** Records recent control-plane events and relays them to local subscribers, with optional Redis hot-state mirroring. */
public final class AdminEventBus implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AdminEventBus.class);
    private static final int MAX_RECENT_EVENTS = 60;
    public static final String REDIS_EVENTS_KEY = "events:recent";
    private static final Duration EVENTS_TTL = Duration.ofHours(24);
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();

    private final Set<BiConsumer<String, Map<String, Object>>> publishListeners = new CopyOnWriteArraySet<>();
    private final Deque<Map<String, Object>> recentEvents = new ArrayDeque<>();
    private final AtomicLong seq = new AtomicLong(0L);
    private final HotStateStore hotStateStore;

    public AdminEventBus() {
        this(HotStateStore.noop());
    }

    public AdminEventBus(HotStateStore hotStateStore) {
        this.hotStateStore = hotStateStore != null ? hotStateStore : HotStateStore.noop();
        hydrateRecentEvents();
    }

    private void hydrateRecentEvents() {
        if (!hotStateStore.isAvailable()) return;
        try {
            List<String> raw = hotStateStore.lrange(REDIS_EVENTS_KEY, 0, MAX_RECENT_EVENTS - 1);
            if (raw == null || raw.isEmpty()) return;
            // Stored newest-first via LPUSH; reverse to restore chronological order
            List<String> chronological = new ArrayList<>(raw);
            Collections.reverse(chronological);
            long maxId = 0L;
            synchronized (recentEvents) {
                for (String item : chronological) {
                    if (item == null || item.isBlank()) continue;
                    Map<String, Object> env = JSON.readValue(item, new TypeReference<>() {});
                    if (env != null) {
                        Object idObj = env.get("id");
                        if (idObj instanceof Number n) {
                            maxId = Math.max(maxId, n.longValue());
                        }
                        if (recentEvents.size() >= MAX_RECENT_EVENTS) {
                            recentEvents.pollFirst();
                        }
                        recentEvents.addLast(env);
                    }
                }
            }
            if (maxId > 0) {
                seq.set(maxId);
            }
        } catch (Exception ex) {
            log.debug("Failed to hydrate recent events from {}: {}", hotStateStore.backendName(), ex.getMessage());
        }
    }
    public void addPublishListener(BiConsumer<String, Map<String, Object>> listener) {
        if (listener != null) {
            publishListeners.add(listener);
        }
    }

    public List<Map<String, Object>> recentEvents() {
        synchronized (recentEvents) {
            return new ArrayList<>(recentEvents);
        }
    }

    public void publish(String eventType, Map<String, Object> payload) {
        Map<String, Object> safePayload = payload != null ? payload : Map.of();
        for (BiConsumer<String, Map<String, Object>> listener : publishListeners) {
            try {
                listener.accept(eventType, safePayload);
            } catch (Exception ex) {
                log.warn("Event listener failed for {}: {}", eventType, ex.getMessage());
            }
        }
        long id = seq.incrementAndGet();
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("id", id);
        envelope.put("type", eventType);
        envelope.put("utcMs", System.currentTimeMillis());
        envelope.put("payload", safePayload);

        synchronized (recentEvents) {
            if (recentEvents.size() >= MAX_RECENT_EVENTS) {
                recentEvents.pollFirst();
            }
            recentEvents.addLast(envelope);
        }

        if (hotStateStore.isAvailable()) {
            try {
                hotStateStore.lpushAndTrim(REDIS_EVENTS_KEY, JSON.writeValueAsString(envelope), MAX_RECENT_EVENTS, EVENTS_TTL);
            } catch (Exception ex) {
                log.debug("Failed to mirror event {} to {}: {}", eventType, hotStateStore.backendName(), ex.getMessage());
            }
        }
    }

    @Override
    public void close() {
        publishListeners.clear();
    }
}
