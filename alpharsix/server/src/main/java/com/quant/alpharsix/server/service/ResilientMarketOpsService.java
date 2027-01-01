package com.quant.alpharsix.server.service;

import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.service.MarketFeatureTools;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.WebhookAlertNotifier;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiNewsImpact;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.server.framework.config.CacheConfig;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Resilience4j + Caffeine protected facade for external market/calendar/macro APIs,
 * webhook notifications, on-demand AI diagnosis, and cached metadata reads.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ResilientMarketOpsService {

    private final AlpharsixPortalContext ctx;

    @Cacheable(cacheNames = CacheConfig.CACHE_SYSTEM, key = "'sqlSchema'")
    public Map<String, Object> readSqlSchemaCached() throws IOException {
        Path schemaPath = ctx.getSqlSchemaPath();
        if (!Files.exists(schemaPath)
                && schemaPath.equals(Path.of(AlpharsixServerProperties.DEFAULT_SQL_SCHEMA_PATH))) {
            ClassPathResource bundledSchema = new ClassPathResource("db/schema.sql");
            return Map.of("path", "classpath:db/schema.sql",
                    "sql", bundledSchema.getContentAsString(StandardCharsets.UTF_8));
        }
        String sql = Files.exists(schemaPath)
                ? Files.readString(schemaPath, StandardCharsets.UTF_8)
                : "-- schema.sql not found at " + schemaPath;
        return Map.of("path", schemaPath.toString(), "sql", sql);
    }

    @Cacheable(cacheNames = CacheConfig.CACHE_MACRO, key = "'context'")
    @CircuitBreaker(name = "externalMarketApi")
    public Map<String, Object> getMacroContextCached() {
        return ctx.getMacroFactorService().getContext(false);
    }

    @CacheEvict(cacheNames = CacheConfig.CACHE_MACRO, allEntries = true)
    @CircuitBreaker(name = "externalMarketApi")
    @Retry(name = "externalMarketApi")
    public Map<String, Object> refreshMacroContext() {
        return ctx.getMacroFactorService().getContext(true);
    }

    @CacheEvict(cacheNames = CacheConfig.CACHE_MACRO, allEntries = true)
    public void evictMacroCache() {
        // Triggered when active macro source switches
    }

    @Cacheable(cacheNames = CacheConfig.CACHE_CALENDAR, key = "'events_all'")
    public List<EconomicCalendarService.CalendarItem> listCalendarEventsCached() throws IOException {
        InstrumentRegistry reg = ctx.loadRegistrySafe();
        EconomicCalendarService svc = ctx.createCalendarService();
        return svc.listEvents(reg, true);
    }

    @CacheEvict(cacheNames = CacheConfig.CACHE_CALENDAR, allEntries = true)
    public void evictCalendarCache() {
        // Triggered on calendar create/update/delete/sync/seed
    }

    @CacheEvict(cacheNames = CacheConfig.CACHE_CALENDAR, allEntries = true)
    @CircuitBreaker(name = "externalMarketApi")
    @Retry(name = "externalMarketApi")
    public Map<String, Object> syncCalendarWithFailover(Boolean fallbackToSeed) throws IOException {
        EconomicCalendarService svc = ctx.createCalendarService();
        ExternalSourcesConfig extCfg = ctx.getExternalDataSourceHub() != null
                ? ctx.getExternalDataSourceHub().getConfigSnapshot() : ExternalSourcesConfig.builtInDefaults();
        return svc.syncFromConfiguredSources(
                ctx.loadRegistrySafe(),
                extCfg,
                fallbackToSeed,
                (toId, reason) -> {
                    if (ctx.getExternalDataSourceHub() != null) {
                        try {
                            String fromId = extCfg.getCalendar().getActiveSourceId();
                            ctx.getExternalDataSourceHub().switchCalendarSource(toId, "AUTO_SYNC_FAILOVER", reason);
                            ctx.getExternalDataSourceHub().notifyDataSourceFailoverAsync("CALENDAR", fromId, toId, "AUTO_SYNC_FAILOVER", reason);
                        } catch (Exception ex) {
                            log.warn("Automatic calendar failover to {} failed: {}", toId, ex.getMessage());
                        }
                    }
                }
        );
    }

    @CircuitBreaker(name = "externalMarketApi")
    @Retry(name = "externalMarketApi")
    public Map<String, Object> testKlineSourceResilient(String sourceId) {
        return ctx.getKlineDataSourceManager().testSource(sourceId);
    }

    @Retry(name = "webhookNotify")
    public int sendTestWebhookResilient(String url, AlertSignal signal) {
        WebhookAlertNotifier notifier = new WebhookAlertNotifier(url, 0L);
        return notifier.sendSync(signal);
    }

    @CircuitBreaker(name = "aiAdvisor")
    public AiAlpharsixAssessment assessAlpharsixResilient(
            AiAdvisorConfig aiCfg,
            MultiTimeframeSnapshot snapshot,
            Timeframe targetTf,
            List<Bar> bars,
            MarketFeatureTools.PublishedFeatures features
    ) {
        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(aiCfg)) {
            return advisor.assessAlpharsix(snapshot, targetTf, bars, features);
        }
    }

    @CircuitBreaker(name = "aiAdvisor")
    public AiNewsImpact evaluateNewsImpactResilient(
            AiAdvisorConfig aiCfg,
            CalendarEvent event,
            InstrumentSpec spec
    ) {
        try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(aiCfg)) {
            return advisor.evaluateNewsImpact(event, spec);
        }
    }
}
