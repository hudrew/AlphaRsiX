package com.quant.alpharsix.server.framework.cache;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.spi.HotStateStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.cache.support.SimpleValueWrapper;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Two-level Spring {@link Cache} combining L1 local {@link CaffeineCache} with optional L2 {@link HotStateStore} (Redis).
 *
 * <p>Read path: L1 Caffeine -&gt; L2 Redis (hydrating L1 on hit) -&gt; miss.
 * <p>Write/Evict path: updates both L1 and L2; any Redis failure degrades transparently to L1 Caffeine.
 */
@Slf4j
public class TieredHotStateCache implements Cache {

    public static final String CACHE_KEY_PREFIX = "cache:";

    private final CaffeineCache l1;
    private final HotStateStore l2;
    private final Duration l2Ttl;
    private final ObjectMapper mapper;
    private final TypeReference<?> valueType;
    private final Set<String> knownKeys = ConcurrentHashMap.newKeySet();

    public TieredHotStateCache(
            CaffeineCache l1,
            HotStateStore l2,
            Duration l2Ttl,
            ObjectMapper mapper,
            TypeReference<?> valueType,
            Set<String> preloadEvictKeys
    ) {
        this.l1 = l1;
        this.l2 = l2 != null ? l2 : HotStateStore.noop();
        this.l2Ttl = l2Ttl != null ? l2Ttl : Duration.ofMinutes(5);
        this.mapper = mapper;
        this.valueType = valueType;
        if (preloadEvictKeys != null) {
            this.knownKeys.addAll(preloadEvictKeys);
        }
    }

    @Override
    public String getName() {
        return l1.getName();
    }

    @Override
    public Object getNativeCache() {
        return l1.getNativeCache();
    }

    @Override
    public ValueWrapper get(Object key) {
        ValueWrapper local = l1.get(key);
        if (local != null) {
            return local;
        }
        if (key == null || !l2.isAvailable()) {
            return null;
        }
        String keyStr = String.valueOf(key);
        Optional<String> raw = l2.get(redisKey(keyStr));
        if (raw.isEmpty() || raw.get().isBlank()) {
            return null;
        }
        try {
            Object deserialized = deserialize(raw.get());
            if (deserialized != null) {
                knownKeys.add(keyStr);
                l1.put(key, deserialized);
                return new SimpleValueWrapper(deserialized);
            }
        } catch (Exception ex) {
            log.debug("Failed to deserialize L2 cache entry {}:{}: {}", getName(), keyStr, ex.getMessage());
        }
        return null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Class<T> type) {
        ValueWrapper wrapper = get(key);
        if (wrapper == null) {
            return null;
        }
        Object val = wrapper.get();
        if (val != null && type != null && !type.isInstance(val)) {
            throw new IllegalStateException("Cached value is not of required type [" + type.getName() + "]: " + val);
        }
        return (T) val;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        ValueWrapper existing = get(key);
        if (existing != null) {
            return (T) existing.get();
        }
        try {
            T loaded = valueLoader.call();
            put(key, loaded);
            return loaded;
        } catch (Exception ex) {
            throw new ValueRetrievalException(key, valueLoader, ex);
        }
    }

    @Override
    public void put(Object key, Object value) {
        l1.put(key, value);
        if (key == null || value == null || !l2.isAvailable()) {
            return;
        }
        String keyStr = String.valueOf(key);
        knownKeys.add(keyStr);
        try {
            l2.set(redisKey(keyStr), mapper.writeValueAsString(value), l2Ttl);
        } catch (Exception ex) {
            log.debug("Failed to write L2 cache entry {}:{}: {}", getName(), keyStr, ex.getMessage());
        }
    }

    @Override
    public void evict(Object key) {
        l1.evict(key);
        if (key != null && l2.isAvailable()) {
            String keyStr = String.valueOf(key);
            knownKeys.remove(keyStr);
            l2.delete(redisKey(keyStr));
        }
    }

    @Override
    public void clear() {
        l1.clear();
        if (l2.isAvailable()) {
            for (String keyStr : knownKeys) {
                l2.delete(redisKey(keyStr));
            }
        }
    }

    private String redisKey(String keyStr) {
        return CACHE_KEY_PREFIX + getName() + ":" + keyStr;
    }

    private Object deserialize(String json) throws Exception {
        if (valueType != null) {
            return mapper.readValue(json, valueType);
        }
        return mapper.readValue(json, Object.class);
    }
}
