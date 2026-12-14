package com.quant.alpharsix.server.framework.cache;

import com.quant.alpharsix.common.spi.HotStateStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Resilient Redis-backed {@link HotStateStore} implementation using {@link StringRedisTemplate}.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Applies a consistent key prefix (default {@code alpharsix:}) for clean namespace isolation.</li>
 *   <li>Uses an atomic Lua compare-and-delete script for distributed lock release.</li>
 *   <li>Protects the control plane with a short 5-second failure backoff circuit so transient Redis
 *       outages degrade immediately to local Caffeine/memory/disk without stalling HTTP requests.</li>
 * </ul>
 */
@Slf4j
public class RedisHotStateStore implements HotStateStore {

    private static final long FAILURE_BACKOFF_MS = 5_000L;
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redis;
    private final String prefix;
    private final String host;
    private final int port;
    private final int database;

    private final AtomicLong totalOperations = new AtomicLong(0L);
    private final AtomicLong totalErrors = new AtomicLong(0L);
    private volatile long unhealthyUntilMs = 0L;
    private volatile String lastErrorMessage = "";
    private volatile long lastErrorUtcMs = 0L;

    public RedisHotStateStore(StringRedisTemplate redis, String keyPrefix, String host, int port, int database) {
        this.redis = redis;
        String cleanPrefix = (keyPrefix == null || keyPrefix.isBlank()) ? "alpharsix:" : keyPrefix.trim();
        this.prefix = cleanPrefix.endsWith(":") ? cleanPrefix : (cleanPrefix + ":");
        this.host = host != null ? host : "127.0.0.1";
        this.port = port;
        this.database = database;
    }

    @Override
    public String backendName() {
        return "REDIS";
    }

    @Override
    public String keyPrefix() {
        return prefix;
    }

    @Override
    public boolean isAvailable() {
        return redis != null && System.currentTimeMillis() >= unhealthyUntilMs;
    }

    @Override
    public long pingLatencyMs() {
        if (redis == null) return -1L;
        long start = System.currentTimeMillis();
        try {
            String pong = redis.execute((RedisConnection conn) -> conn.ping());
            if (pong != null) {
                unhealthyUntilMs = 0L;
                return Math.max(0L, System.currentTimeMillis() - start);
            }
            return -1L;
        } catch (Exception ex) {
            recordFailure("PING", ex);
            return -1L;
        }
    }

    @Override
    public Optional<String> get(String key) {
        if (!isAvailable() || key == null || key.isBlank()) return Optional.empty();
        totalOperations.incrementAndGet();
        try {
            return Optional.ofNullable(redis.opsForValue().get(k(key)));
        } catch (Exception ex) {
            recordFailure("GET " + key, ex);
            return Optional.empty();
        }
    }

    @Override
    public void set(String key, String value, Duration ttl) {
        if (!isAvailable() || key == null || key.isBlank() || value == null) return;
        totalOperations.incrementAndGet();
        try {
            if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
                redis.opsForValue().set(k(key), value, ttl);
            } else {
                redis.opsForValue().set(k(key), value);
            }
        } catch (Exception ex) {
            recordFailure("SET " + key, ex);
        }
    }

    @Override
    public Optional<Boolean> setIfAbsent(String key, String value, Duration ttl) {
        if (!isAvailable() || key == null || key.isBlank() || value == null) return Optional.empty();
        totalOperations.incrementAndGet();
        try {
            Boolean res = (ttl != null && !ttl.isZero() && !ttl.isNegative())
                    ? redis.opsForValue().setIfAbsent(k(key), value, ttl)
                    : redis.opsForValue().setIfAbsent(k(key), value);
            return Optional.of(Boolean.TRUE.equals(res));
        } catch (Exception ex) {
            recordFailure("SETNX " + key, ex);
            return Optional.empty();
        }
    }

    @Override
    public void delete(String key) {
        if (!isAvailable() || key == null || key.isBlank()) return;
        totalOperations.incrementAndGet();
        try {
            redis.delete(k(key));
        } catch (Exception ex) {
            recordFailure("DEL " + key, ex);
        }
    }

    @Override
    public void hset(String key, String field, String value, Duration ttl) {
        if (!isAvailable() || key == null || key.isBlank() || field == null || value == null) return;
        totalOperations.incrementAndGet();
        try {
            String fullKey = k(key);
            redis.opsForHash().put(fullKey, field, value);
            if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
                redis.expire(fullKey, ttl);
            }
        } catch (Exception ex) {
            recordFailure("HSET " + key, ex);
        }
    }

    @Override
    public Optional<String> hget(String key, String field) {
        if (!isAvailable() || key == null || key.isBlank() || field == null) return Optional.empty();
        totalOperations.incrementAndGet();
        try {
            Object val = redis.opsForHash().get(k(key), field);
            return val != null ? Optional.of(String.valueOf(val)) : Optional.empty();
        } catch (Exception ex) {
            recordFailure("HGET " + key, ex);
            return Optional.empty();
        }
    }

    @Override
    public Map<String, String> hgetAll(String key) {
        if (!isAvailable() || key == null || key.isBlank()) return Map.of();
        totalOperations.incrementAndGet();
        try {
            Map<Object, Object> raw = redis.opsForHash().entries(k(key));
            if (raw == null || raw.isEmpty()) return Map.of();
            Map<String, String> out = new LinkedHashMap<>(raw.size());
            for (Map.Entry<Object, Object> e : raw.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
            return out;
        } catch (Exception ex) {
            recordFailure("HGETALL " + key, ex);
            return Map.of();
        }
    }

    @Override
    public void zaddAndTrim(String key, double score, String member, int maxEntries, Duration ttl) {
        if (!isAvailable() || key == null || key.isBlank() || member == null) return;
        totalOperations.incrementAndGet();
        try {
            String fullKey = k(key);
            // Remove previous entry at the exact same timestamp score (e.g. live bar update) before inserting
            redis.opsForZSet().removeRangeByScore(fullKey, score, score);
            redis.opsForZSet().add(fullKey, member, score);
            if (maxEntries > 0) {
                Long size = redis.opsForZSet().zCard(fullKey);
                if (size != null && size > maxEntries) {
                    redis.opsForZSet().removeRange(fullKey, 0, size - maxEntries - 1);
                }
            }
            if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
                redis.expire(fullKey, ttl);
            }
        } catch (Exception ex) {
            recordFailure("ZADD " + key, ex);
        }
    }

    @Override
    public List<String> zrangeAll(String key) {
        if (!isAvailable() || key == null || key.isBlank()) return List.of();
        totalOperations.incrementAndGet();
        try {
            Set<String> items = redis.opsForZSet().range(k(key), 0, -1);
            return items != null ? new ArrayList<>(items) : List.of();
        } catch (Exception ex) {
            recordFailure("ZRANGE " + key, ex);
            return List.of();
        }
    }

    @Override
    public void lpushAndTrim(String key, String value, int maxEntries, Duration ttl) {
        if (!isAvailable() || key == null || key.isBlank() || value == null) return;
        totalOperations.incrementAndGet();
        try {
            String fullKey = k(key);
            redis.opsForList().leftPush(fullKey, value);
            if (maxEntries > 0) {
                redis.opsForList().trim(fullKey, 0, maxEntries - 1L);
            }
            if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
                redis.expire(fullKey, ttl);
            }
        } catch (Exception ex) {
            recordFailure("LPUSH " + key, ex);
        }
    }

    @Override
    public List<String> lrange(String key, int start, int stop) {
        if (!isAvailable() || key == null || key.isBlank()) return List.of();
        totalOperations.incrementAndGet();
        try {
            List<String> list = redis.opsForList().range(k(key), start, stop);
            return list != null ? list : List.of();
        } catch (Exception ex) {
            recordFailure("LRANGE " + key, ex);
            return List.of();
        }
    }

    @Override
    public void unlock(String lockKey, String ownerToken) {
        if (!isAvailable() || lockKey == null || lockKey.isBlank() || ownerToken == null) return;
        totalOperations.incrementAndGet();
        try {
            redis.execute(UNLOCK_SCRIPT, Collections.singletonList(k(lockKey)), ownerToken);
        } catch (Exception ex) {
            recordFailure("UNLOCK " + lockKey, ex);
        }
    }

    public Map<String, Object> describeStatus() {
        long latency = pingLatencyMs();
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", true);
        status.put("backend", backendName());
        status.put("connected", latency >= 0);
        status.put("host", host);
        status.put("port", port);
        status.put("database", database);
        status.put("keyPrefix", prefix);
        status.put("latencyMs", latency);
        status.put("totalOperations", totalOperations.get());
        status.put("totalErrors", totalErrors.get());
        if (!lastErrorMessage.isBlank()) {
            status.put("lastError", lastErrorMessage);
            status.put("lastErrorUtcMs", lastErrorUtcMs);
        }
        return status;
    }

    private String k(String rawKey) {
        return rawKey.startsWith(prefix) ? rawKey : (prefix + rawKey);
    }

    private void recordFailure(String op, Exception ex) {
        totalErrors.incrementAndGet();
        long now = System.currentTimeMillis();
        boolean wasHealthy = now >= unhealthyUntilMs;
        unhealthyUntilMs = now + FAILURE_BACKOFF_MS;
        lastErrorMessage = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        lastErrorUtcMs = now;
        if (wasHealthy) {
            log.warn("Redis hot-state operation [{}] failed ({}); degrading to local fallback for {}ms",
                    op, lastErrorMessage, FAILURE_BACKOFF_MS);
        }
    }
}
