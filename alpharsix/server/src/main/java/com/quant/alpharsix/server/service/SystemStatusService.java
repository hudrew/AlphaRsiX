package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiTaskType;
import com.quant.alpharsix.backtest.admin.InMemoryLogBufferAppender;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.server.framework.cache.RedisHotStateStore;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.web.SseEventGateway;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cohesive service assembling the control-plane system health & runtime telemetry snapshot.
 */
final class SystemStatusService {

    private final AlpharsixPortalContext ctx;
    private final AlpharsixServerProperties properties;
    private final SseEventGateway sseGateway;
    private final long serverStartMs;

    SystemStatusService(
            AlpharsixPortalContext ctx,
            AlpharsixServerProperties properties,
            SseEventGateway sseGateway,
            long serverStartMs
    ) {
        this.ctx = ctx;
        this.properties = properties;
        this.sseGateway = sseGateway;
        this.serverStartMs = serverStartMs;
    }

    Map<String, Object> buildSystemStatus(String bindHost) {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        long heapUsedMb = mem.getHeapMemoryUsage().getUsed() / (1024 * 1024);
        long heapMaxMb = mem.getHeapMemoryUsage().getMax() / (1024 * 1024);

        InstrumentRegistry reg = ctx.loadRegistrySafe();
        AlpharsixEngineConfig engCfg = ctx.loadEngineConfigSafe();
        EngineRunMeta meta = EngineConfigLoader.createRunMeta(engCfg, "ADMIN");
        AiAdvisorConfig aiCfg = ctx.loadAiConfigSafe();
        Map<String, Object> activeManifest = readActiveManifest();

        long cacheLines = AlpharsixPortalContext.countFileLines(ctx.getOutputDir().resolve("ai_cache.jsonl"));
        var taskSnapshot = ctx.listTasksNewestFirst();
        long runningTasks = taskSnapshot.stream().filter(t -> "RUNNING".equals(t.status)).count();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "UP");
        resp.put("framework", "Spring Boot 4.2.0 (Java 25 Virtual Threads)");
        resp.put("bindHost", bindHost);
        resp.put("authEnabled", properties.isAuthEnabled());
        resp.put("utcNowIso", Instant.now().toString());
        resp.put("utcNowMs", System.currentTimeMillis());
        resp.put("uptimeSec", (System.currentTimeMillis() - serverStartMs) / 1000L);
        resp.put("javaVersion", System.getProperty("java.version"));
        resp.put("timezone", System.getProperty("user.timezone"));
        resp.put("engineVersion", engCfg.getEngineVersion());
        resp.put("currentConfigHash", meta.configHash());
        resp.put("heapUsedMb", heapUsedMb);
        resp.put("heapMaxMb", heapMaxMb);
        resp.put("instrumentCount", reg.all().size());
        resp.put("aiMode", aiCfg.getMode());
        resp.put("aiActiveModelId", aiCfg.getActiveModelId());
        resp.put("aiProvider", aiCfg.effectiveProviderName(AiTaskType.ALPHARSIX_REVIEW));
        resp.put("aiModel", aiCfg.effectiveModelName(AiTaskType.ALPHARSIX_REVIEW));
        resp.put("aiCacheEntries", cacheLines);
        resp.put("runningTasks", runningTasks);
        resp.put("totalTasks", taskSnapshot.size());
        resp.put("activeRunId", activeManifest != null ? activeManifest.get("runId") : null);
        resp.put("activeRunSymbols", activeManifest != null ? activeManifest.get("symbols") : List.of());
        resp.put("liveSyncScheduler", ctx.getLiveSyncScheduler() != null ? ctx.getLiveSyncScheduler().getSummary() : Map.of());
        resp.put("activeKlineSource", ctx.getKlineDataSourceManager() != null ? ctx.getKlineDataSourceManager().getActiveSourceSummary() : Map.of());
        resp.put("redis", buildRedisStatus());
        resp.put("notificationPersistence", ctx.getNotificationConfigService() != null
                ? ctx.getNotificationConfigService().describePersistence() : Map.of());
        resp.put("sseClients", sseGateway.activeClientCount());
        resp.put("logCounts", InMemoryLogBufferAppender.levelCounts());
        resp.put("paths", buildPathsMap());
        return resp;
    }

    private Map<String, Object> buildRedisStatus() {
        HotStateStore hotStateStore = ctx.getHotStateStore();
        if (hotStateStore instanceof RedisHotStateStore redisStore) {
            return redisStore.describeStatus();
        }
        Map<String, Object> disabled = new LinkedHashMap<>();
        disabled.put("enabled", false);
        disabled.put("backend", hotStateStore.backendName());
        disabled.put("connected", false);
        disabled.put("fallbackMode", "LOCAL_CAFFEINE_AND_FILE");
        return disabled;
    }

    private Map<String, String> buildPathsMap() {
        Map<String, String> paths = new LinkedHashMap<>();
        paths.put("engineConfig", ctx.getEngineConfigPath().toString());
        paths.put("indicatorConfig", ctx.getIndicatorConfigPath().toString());
        paths.put("schedulerConfig", ctx.getSchedulerConfigPath().toString());
        paths.put("dataSourceConfig", ctx.getDataSourceConfigPath().toString());
        paths.put("externalSourcesConfig", ctx.getExternalSourcesConfigPath().toString());
        paths.put("instruments", ctx.getInstrumentsPath().toString());
        paths.put("researchPlan", ctx.getResearchPlanPath().toString());
        paths.put("aiConfig", ctx.getAiConfigPath().toString());
        paths.put("tickDir", ctx.getTickDir().toString());
        paths.put("warmupDir", ctx.getWarmupDir().toString());
        paths.put("outputDir", ctx.getOutputDir().toString());
        return paths;
    }
    private Map<String, Object> readActiveManifest() {
        try {
            return ctx.readManifestSafe(DashboardGeneration.active(ctx.getOutputDir()).resolve("manifest.json"));
        } catch (java.io.IOException unavailable) {
            return null;
        }
    }

}
