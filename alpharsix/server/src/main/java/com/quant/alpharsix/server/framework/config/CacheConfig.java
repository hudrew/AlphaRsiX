package com.quant.alpharsix.server.framework.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.server.framework.cache.TieredHotStateCache;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.cache.support.SimpleCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-region L1 Caffeine + optional L2 Redis ({@link HotStateStore}) cache configuration
 * with tailored TTLs and Micrometer stats recording.
 */
@Configuration
public class CacheConfig {

    public static final String CACHE_MACRO = "macroContext";
    public static final String CACHE_CALENDAR = "calendarEvents";
    public static final String CACHE_SYSTEM = "systemMetadata";
    public static final String CACHE_DEFAULT = "defaultCache";

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<EconomicCalendarService.CalendarItem>> CALENDAR_LIST_TYPE = new TypeReference<>() {};

    @Bean
    public CacheManager cacheManager(HotStateStore hotStateStore) {
        ObjectMapper mapper = JsonYamlUtils.jsonMapper();
        SimpleCacheManager manager = new SimpleCacheManager();
        manager.setCaches(List.of(
                buildTieredCache(CACHE_MACRO, 64, Duration.ofSeconds(60), hotStateStore, mapper, MAP_TYPE, Set.of("context")),
                buildTieredCache(CACHE_CALENDAR, 64, Duration.ofSeconds(120), hotStateStore, mapper, CALENDAR_LIST_TYPE, Set.of("events_all")),
                buildTieredCache(CACHE_SYSTEM, 128, Duration.ofMinutes(30), hotStateStore, mapper, MAP_TYPE, Set.of("sqlSchema")),
                buildTieredCache(CACHE_DEFAULT, 2_000, Duration.ofMinutes(5), hotStateStore, mapper, null, Set.of())
        ));
        return manager;
    }

    private static Cache buildTieredCache(
            String name,
            long maxSize,
            Duration ttl,
            HotStateStore hotStateStore,
            ObjectMapper mapper,
            TypeReference<?> valueType,
            Set<String> preloadEvictKeys
    ) {
        CaffeineCache l1 = new CaffeineCache(name, Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(ttl)
                .recordStats()
                .build());
        if (hotStateStore == null || "NOOP".equalsIgnoreCase(hotStateStore.backendName())) {
            return l1;
        }
        return new TieredHotStateCache(l1, hotStateStore, ttl, mapper, valueType, preloadEvictKeys);
    }
}
