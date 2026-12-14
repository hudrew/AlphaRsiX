package com.quant.alpharsix.common.spi;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Optional hot-state & shared cache SPI (e.g. backed by Redis in {@code alpharsix-server}).
 *
 * <p>Architectural Guardrail:
 * <ul>
 *   <li>Lives in {@code alpharsix-common} with zero external dependencies so {@code alpharsix-engine}
 *       and {@code alpharsix-indicator} remain pure Java 25 with zero IO.</li>
 *   <li>All implementations MUST degrade gracefully (never throw fatal exceptions on transient
 *       network/store outages) so the control plane always falls back safely to local memory/disk.</li>
 * </ul>
 */
public interface HotStateStore {

    /**
     * Human-readable backend identifier (e.g. {@code "NOOP"}, {@code "REDIS"}).
     */
    String backendName();

    /**
     * Whether this store is currently enabled and healthy for read/write operations.
     */
    boolean isAvailable();

    /**
     * Ping latency in milliseconds, or {@code -1} if unavailable/disabled.
     */
    default long pingLatencyMs() {
        return -1L;
    }

    /**
     * Key prefix applied by the store (for diagnostics/observability).
     */
    default String keyPrefix() {
        return "";
    }

    Optional<String> get(String key);

    void set(String key, String value, Duration ttl);

    /**
     * Atomically sets the key only if it does not already exist (e.g. alert deduplication).
     *
     * @return {@code Optional.of(true)} if newly set, {@code Optional.of(false)} if already existed,
     * or {@code Optional.empty()} if the backend is unavailable and the caller should use local fallback.
     */
    Optional<Boolean> setIfAbsent(String key, String value, Duration ttl);

    void delete(String key);

    void hset(String key, String field, String value, Duration ttl);

    Optional<String> hget(String key, String field);

    Map<String, String> hgetAll(String key);

    /**
     * Adds a scored member to a sorted set and trims oldest lowest-score elements beyond {@code maxEntries}.
     */
    void zaddAndTrim(String key, double score, String member, int maxEntries, Duration ttl);

    /**
     * Returns all members of a sorted set ordered from lowest score to highest score.
     */
    List<String> zrangeAll(String key);

    /**
     * Pushes a value onto the head of a bounded list and trims to {@code maxEntries}.
     */
    void lpushAndTrim(String key, String value, int maxEntries, Duration ttl);

    /**
     * Reads elements from a list in {@code [start, stop]} range (0-based, inclusive).
     */
    List<String> lrange(String key, int start, int stop);

    /**
     * Attempts to acquire a short-lived distributed lock.
     *
     * @return {@code true} if acquired (or when backend is noop/unavailable so local lock governs).
     */
    default boolean tryLock(String lockKey, String ownerToken, Duration ttl) {
        return setIfAbsent(lockKey, ownerToken, ttl).orElse(true);
    }

    /**
     * Releases a lock previously acquired with {@link #tryLock(String, String, Duration)}.
     */
    default void unlock(String lockKey, String ownerToken) {
        if (lockKey == null || ownerToken == null) return;
        get(lockKey).ifPresent(current -> {
            if (ownerToken.equals(current)) {
                delete(lockKey);
            }
        });
    }

    /**
     * Safe no-op implementation used when Redis is disabled (default zero-dependency mode).
     */
    static HotStateStore noop() {
        return NoopHotStateStore.INSTANCE;
    }

    enum NoopHotStateStore implements HotStateStore {
        INSTANCE;

        @Override
        public String backendName() {
            return "NOOP";
        }

        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public Optional<String> get(String key) {
            return Optional.empty();
        }

        @Override
        public void set(String key, String value, Duration ttl) {
        }

        @Override
        public Optional<Boolean> setIfAbsent(String key, String value, Duration ttl) {
            return Optional.empty();
        }

        @Override
        public void delete(String key) {
        }

        @Override
        public void hset(String key, String field, String value, Duration ttl) {
        }

        @Override
        public Optional<String> hget(String key, String field) {
            return Optional.empty();
        }

        @Override
        public Map<String, String> hgetAll(String key) {
            return Map.of();
        }

        @Override
        public void zaddAndTrim(String key, double score, String member, int maxEntries, Duration ttl) {
        }

        @Override
        public List<String> zrangeAll(String key) {
            return List.of();
        }

        @Override
        public void lpushAndTrim(String key, String value, int maxEntries, Duration ttl) {
        }

        @Override
        public List<String> lrange(String key, int start, int stop) {
            return List.of();
        }
    }
}
