package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.LangChain4jModelFactory;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceConfig;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import com.quant.alpharsix.server.service.ResilientMarketOpsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Tag(name = "Data Sources & External Hub", description = "K 线多源故障切换、宏观/日历/代理与多通道外部接口中心")
@RestController
@RequiredArgsConstructor
public class DataSourceController {

    private final AlpharsixPortalContext ctx;
    private final ResilientMarketOpsService resilientOps;

    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();

    @Operation(summary = "查询 K 线多源配置与健康状态")
    @GetMapping("/api/datasources")
    public Object getDataSources() {
        Map<String, Object> state = new LinkedHashMap<>(ctx.getKlineDataSourceManager().getFullState());
        state.put("healthCheckScheduler", ctx.getLiveSyncScheduler().getHealthCheckStatus());
        return state;
    }

    @Operation(summary = "更新 K 线数据源故障切换与探活策略")
    @PutMapping("/api/datasources/settings")
    @AuditLog(module = "DATASOURCE", action = "putDataSourceSettings")
    public Object putDataSourceSettings(@Valid @RequestBody(required = false) ControlPlaneDtos.DataSourceSettingsRequest req) throws IOException {
        Map<String, Object> state = new LinkedHashMap<>(ctx.getKlineDataSourceManager().updateSettings(
                req != null ? req.autoSwitchEnabled() : null,
                req != null ? req.autoFailbackEnabled() : null,
                req != null ? req.autoHealthCheckEnabled() : null,
                req != null ? req.healthCheckIntervalSec() : null,
                req != null ? req.failureThreshold() : null,
                req != null ? req.recoveryThreshold() : null,
                req != null ? req.maxStaleSec() : null,
                req != null ? req.perSymbolFallbackEnabled() : null,
                req != null ? req.healthCheckSymbol() : null));
        if (ctx.getLiveSyncScheduler() != null) {
            KlineDataSourceConfig snap = ctx.getKlineDataSourceManager().getConfigSnapshot();
            ctx.getLiveSyncScheduler().updateHealthCheckSchedule(snap.isAutoHealthCheckEnabled(), snap.getHealthCheckIntervalSec());
            state.put("healthCheckScheduler", ctx.getLiveSyncScheduler().getHealthCheckStatus());
        }
        return state;
    }

    @Operation(summary = "启停 K 线数据源自动故障切换")
    @PostMapping("/api/datasources/auto-switch")
    @AuditLog(module = "DATASOURCE", action = "toggleDataSourceAutoSwitch")
    public Object toggleDataSourceAutoSwitch(@Valid @RequestBody ControlPlaneDtos.ToggleEnabledRequest req) throws IOException {
        Map<String, Object> state = new LinkedHashMap<>(ctx.getKlineDataSourceManager().setAutoSwitchEnabled(req.enabled()));
        state.put("healthCheckScheduler", ctx.getLiveSyncScheduler().getHealthCheckStatus());
        return state;
    }

    @Operation(summary = "手动实时切换当前活跃 K 线数据源")
    @PostMapping("/api/datasources/switch")
    @AuditLog(module = "DATASOURCE", action = "switchDataSource")
    public Object switchDataSource(@Valid @RequestBody ControlPlaneDtos.SwitchDataSourceRequest req) throws IOException {
        String sourceId = req.sourceId().trim();
        String reason = req.reason() != null && !req.reason().isBlank()
                ? req.reason().trim()
                : "管理员在控制台实时手动切换";
        boolean triggerSync = Boolean.TRUE.equals(req.triggerSync());

        Map<String, Object> switchRes = new LinkedHashMap<>(
                ctx.getKlineDataSourceManager().switchActiveSource(sourceId, "MANUAL", reason));

        if (triggerSync) {
            List<String> syms = new ArrayList<>();
            if (req.symbols() != null) {
                for (String item : req.symbols()) {
                    if (item != null && !item.isBlank()) {
                        syms.add(item.trim().toUpperCase(Locale.ROOT));
                    }
                }
            }
            if (syms.isEmpty() && ctx.getLiveSyncScheduler() != null) {
                syms.addAll(ctx.getLiveSyncScheduler().getConfig().getLiveMarketSync().getSymbols());
            }
            if (syms.isEmpty()) {
                syms.addAll(List.of("XAUUSD", "EURUSD", "USDJPY", "GBPJPY"));
            }
            String aiMode = req.aiMode() != null && !req.aiMode().isBlank() ? req.aiMode() : "mock";
            try {
                Map<String, Object> syncRes = ctx.executeLiveSyncAndRefreshInternal(syms, 720, 0, aiMode, 4, null, true);
                switchRes.put("syncResult", syncRes);
            } catch (Exception syncEx) {
                switchRes.put("syncWarning", syncEx.getMessage());
            }
        }
        switchRes.put("state", ctx.getKlineDataSourceManager().getFullState());
        return switchRes;
    }

    @Operation(summary = "全量探活所有 K 线数据源")
    @PostMapping("/api/datasources/health-check")
    @AuditLog(module = "DATASOURCE", action = "healthCheckAllDataSources")
    public Object healthCheckAllDataSources(@RequestBody(required = false) ControlPlaneDtos.HealthCheckRequest req) {
        boolean allowAutoSwitch = req == null || !Boolean.FALSE.equals(req.allowAutoSwitch());
        Map<String, Object> report = new LinkedHashMap<>(ctx.getKlineDataSourceManager().checkAllSourcesHealth(allowAutoSwitch));
        Map<String, Object> state = new LinkedHashMap<>(ctx.getKlineDataSourceManager().getFullState());
        state.put("healthCheckScheduler", ctx.getLiveSyncScheduler().getHealthCheckStatus());
        report.put("state", state);
        return report;
    }

    @Operation(summary = "新增自定义 K 线数据源")
    @PostMapping("/api/datasources")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "DATASOURCE", action = "createDataSource")
    public Object createDataSource(@RequestBody Map<String, Object> req) throws IOException {
        KlineDataSourceConfig.SourceEntry entry = jsonMapper.convertValue(req, KlineDataSourceConfig.SourceEntry.class);
        if (entry.getId() != null && ctx.getKlineDataSourceManager().getConfigSnapshot().findSource(entry.getId()) != null) {
            throw new IllegalArgumentException("数据源 ID 已存在: " + entry.getId());
        }
        ctx.snapshotConfigBeforeWrite("datasources", "create_ds");
        Map<String, Object> state = new LinkedHashMap<>(ctx.getKlineDataSourceManager().upsertSource(entry, false));
        state.put("healthCheckScheduler", ctx.getLiveSyncScheduler().getHealthCheckStatus());
        return state;
    }

    @Operation(summary = "测试单个 K 线数据源连通性（Resilience4j 保护）")
    @PostMapping("/api/datasources/{sourceId}/test")
    @AuditLog(module = "DATASOURCE", action = "testDataSource")
    public Object testDataSource(@PathVariable String sourceId) {
        String safeId = SafePathUtils.sanitizeSegment(sourceId);
        return resilientOps.testKlineSourceResilient(safeId);
    }

    @PutMapping("/api/datasources/{sourceId}")
    @AuditLog(module = "DATASOURCE", action = "updateDataSource")
    public Object updateDataSource(@PathVariable String sourceId, @RequestBody String rawBody) throws IOException {
        String safeId = SafePathUtils.sanitizeSegment(sourceId);
        String body = rawBody;
        Map<String, Object> req = jsonMapper.readValue(body, new TypeReference<>() {});
        boolean clearApiKey = Boolean.TRUE.equals(req.get("clearApiKey"));
        KlineDataSourceConfig.SourceEntry entry = jsonMapper.convertValue(req, KlineDataSourceConfig.SourceEntry.class);
        entry.setId(safeId);
        ctx.snapshotConfigBeforeWrite("datasources", "update_ds");
        Map<String, Object> state = new LinkedHashMap<>(ctx.getKlineDataSourceManager().upsertSource(entry, clearApiKey));
        state.put("healthCheckScheduler", ctx.getLiveSyncScheduler().getHealthCheckStatus());
        return state;
    }

    @DeleteMapping("/api/datasources/{sourceId}")
    @AuditLog(module = "DATASOURCE", action = "deleteDataSource")
    public Object deleteDataSource(@PathVariable String sourceId) throws IOException {
        String safeId = SafePathUtils.sanitizeSegment(sourceId);
        ctx.snapshotConfigBeforeWrite("datasources", "delete_ds");
        Map<String, Object> state = new LinkedHashMap<>(ctx.getKlineDataSourceManager().deleteSource(safeId));
        state.put("healthCheckScheduler", ctx.getLiveSyncScheduler().getHealthCheckStatus());
        return state;
    }

    @GetMapping({"/api/external-sources", "/api/external-sources/overview"})
    public Object getOverview() throws IOException {
        var klineSched = ctx.getLiveSyncScheduler().getHealthCheckStatus();
        return ctx.getExternalDataSourceHub().buildOverview(ctx.getKlineDataSourceManager(), klineSched, ctx.loadAiConfigSafe());
    }

    @PostMapping("/api/external-sources/health-check")
    @AuditLog(module = "DATASOURCE", action = "postHealthCheck")
    public Object postHealthCheck(@RequestBody(required = false) String rawBody) throws IOException {
        var klineSched = ctx.getLiveSyncScheduler().getHealthCheckStatus();
        String body = rawBody;
        Map<String, Object> req = (body != null && !body.isBlank())
                ? jsonMapper.readValue(body, new TypeReference<>() {}) : Map.of();
        boolean allowAutoSwitch = !Boolean.FALSE.equals(req.get("allowAutoSwitch"));
        Map<String, Object> report = new LinkedHashMap<>(ctx.getExternalDataSourceHub().runFullHealthCheck(
                ctx.getKlineDataSourceManager(), ctx.getMacroFactorService(), ctx.createCalendarService(),
                ctx.loadRegistrySafe(), ctx.loadAiConfigSafe(), allowAutoSwitch));
        report.put("overview", ctx.getExternalDataSourceHub().buildOverview(ctx.getKlineDataSourceManager(), klineSched, ctx.loadAiConfigSafe()));
        return report;
    }

    @GetMapping("/api/external-sources/proxy")
    public Object getProxy() throws IOException {
        return ctx.getExternalDataSourceHub().getProxyState();
    }

    @PutMapping("/api/external-sources/proxy")
    @AuditLog(module = "DATASOURCE", action = "putProxy")
    public Object putProxy(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "put");
        ExternalSourcesConfig.ProxyConfig updated = jsonMapper.readValue(rawBody, ExternalSourcesConfig.ProxyConfig.class);
        return ctx.getExternalDataSourceHub().updateProxy(updated);
    }

    @PostMapping("/api/external-sources/proxy/test")
    @AuditLog(module = "DATASOURCE", action = "postProxyTest")
    public Object postProxyTest(@RequestBody(required = false) String rawBody) throws IOException {
        String body = rawBody;
        Map<String, Object> req = (body != null && !body.isBlank())
                ? jsonMapper.readValue(body, new TypeReference<>() {}) : Map.of();
        String customUrl = req.get("testUrl") != null ? String.valueOf(req.get("testUrl")) : null;
        return ctx.getExternalDataSourceHub().testProxy(customUrl);
    }

    @GetMapping("/api/external-sources/macro")
    public Object getMacro() throws IOException {
        return ctx.getExternalDataSourceHub().getMacroState();
    }

    @PutMapping("/api/external-sources/macro/settings")
    @AuditLog(module = "DATASOURCE", action = "putMacroSettings")
    public Object putMacroSettings(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "put");
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        Boolean autoSw = req.get("autoSwitchEnabled") instanceof Boolean b ? b : null;
        Integer ttl = req.get("cacheTtlSec") instanceof Number n ? n.intValue() : null;
        return ctx.getExternalDataSourceHub().updateMacroSettings(autoSw, ttl);
    }

    @PostMapping("/api/external-sources/macro/switch")
    @AuditLog(module = "DATASOURCE", action = "postMacroSwitch")
    public Object postMacroSwitch(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "post");
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        String sourceId = req.get("sourceId") != null ? String.valueOf(req.get("sourceId")) : "";
        String reason = req.get("reason") != null ? String.valueOf(req.get("reason")) : "管理员在统一外部数据源中心实时切换";
        Map<String, Object> res = new LinkedHashMap<>(ctx.getExternalDataSourceHub().switchMacroSource(sourceId, "MANUAL", reason));
        resilientOps.evictMacroCache();
        if (Boolean.TRUE.equals(req.get("triggerRefresh"))) {
            res.put("macroContext", resilientOps.refreshMacroContext());
        }
        return res;
    }

    @PostMapping("/api/external-sources/macro/sources")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "DATASOURCE", action = "postMacroSources")
    public Object postMacroSources(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "post");
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        ExternalSourcesConfig.MacroSourceEntry entry = jsonMapper.convertValue(req, ExternalSourcesConfig.MacroSourceEntry.class);
        String apiKey = req.get("apiKey") != null ? String.valueOf(req.get("apiKey")) : "";
        return ctx.getExternalDataSourceHub().upsertMacroSource(entry, apiKey, false);
    }

    @PostMapping("/api/external-sources/macro/sources/{id}/test")
    @AuditLog(module = "DATASOURCE", action = "postMacroSourcesTest")
    public Object postMacroSourcesTest(@PathVariable("id") String pathId) throws IOException {
        String id = SafePathUtils.sanitizeSegment(pathId);
        return ctx.getExternalDataSourceHub().testMacroSource(id, ctx.getMacroFactorService());
    }

    @PutMapping("/api/external-sources/macro/sources/{id}")
    @AuditLog(module = "DATASOURCE", action = "putMacroSources")
    public Object putMacroSources(@PathVariable("id") String pathId, @RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "put");
        String id = SafePathUtils.sanitizeSegment(pathId);
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        ExternalSourcesConfig.MacroSourceEntry entry = jsonMapper.convertValue(req, ExternalSourcesConfig.MacroSourceEntry.class);
        entry.setId(id);
        String apiKey = req.get("apiKey") != null ? String.valueOf(req.get("apiKey")) : "";
        boolean clearKey = Boolean.TRUE.equals(req.get("clearApiKey"));
        return ctx.getExternalDataSourceHub().upsertMacroSource(entry, apiKey, clearKey);
    }

    @DeleteMapping("/api/external-sources/macro/sources/{id}")
    @AuditLog(module = "DATASOURCE", action = "deleteMacroSources")
    public Object deleteMacroSources(@PathVariable("id") String pathId) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "delete");
        String id = SafePathUtils.sanitizeSegment(pathId);
        return ctx.getExternalDataSourceHub().deleteMacroSource(id);
    }

    @GetMapping("/api/external-sources/calendar")
    public Object getCalendar() throws IOException {
        return ctx.getExternalDataSourceHub().getCalendarState();
    }

    @PutMapping("/api/external-sources/calendar/settings")
    @AuditLog(module = "DATASOURCE", action = "putCalendarSettings")
    public Object putCalendarSettings(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "put");
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        Boolean autoSw = req.get("autoSwitchEnabled") instanceof Boolean b ? b : null;
        Boolean fallback = req.get("fallbackToSeedOnFailure") instanceof Boolean b ? b : null;
        return ctx.getExternalDataSourceHub().updateCalendarSettings(autoSw, fallback);
    }

    @PostMapping("/api/external-sources/calendar/switch")
    @AuditLog(module = "DATASOURCE", action = "postCalendarSwitch")
    public Object postCalendarSwitch(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "post");
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        String sourceId = req.get("sourceId") != null ? String.valueOf(req.get("sourceId")) : "";
        String reason = req.get("reason") != null ? String.valueOf(req.get("reason")) : "管理员在统一外部数据源中心实时切换";
        resilientOps.evictCalendarCache();
        return ctx.getExternalDataSourceHub().switchCalendarSource(sourceId, "MANUAL", reason);
    }

    @PostMapping("/api/external-sources/calendar/sources")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "DATASOURCE", action = "postCalendarSources")
    public Object postCalendarSources(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "post");
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        ExternalSourcesConfig.CalendarSourceEntry entry = jsonMapper.convertValue(req, ExternalSourcesConfig.CalendarSourceEntry.class);
        String apiKey = req.get("apiKey") != null ? String.valueOf(req.get("apiKey")) : "";
        return ctx.getExternalDataSourceHub().upsertCalendarSource(entry, apiKey, false);
    }

    @PostMapping("/api/external-sources/calendar/sources/{id}/test")
    @AuditLog(module = "DATASOURCE", action = "postCalendarSourcesTest")
    public Object postCalendarSourcesTest(@PathVariable("id") String pathId) throws IOException {
        String id = SafePathUtils.sanitizeSegment(pathId);
        return ctx.getExternalDataSourceHub().testCalendarSource(id, ctx.createCalendarService(), ctx.loadRegistrySafe());
    }

    @PutMapping("/api/external-sources/calendar/sources/{id}")
    @AuditLog(module = "DATASOURCE", action = "putCalendarSources")
    public Object putCalendarSources(@PathVariable("id") String pathId, @RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "put");
        String id = SafePathUtils.sanitizeSegment(pathId);
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        ExternalSourcesConfig.CalendarSourceEntry entry = jsonMapper.convertValue(req, ExternalSourcesConfig.CalendarSourceEntry.class);
        entry.setId(id);
        String apiKey = req.get("apiKey") != null ? String.valueOf(req.get("apiKey")) : "";
        boolean clearKey = Boolean.TRUE.equals(req.get("clearApiKey"));
        return ctx.getExternalDataSourceHub().upsertCalendarSource(entry, apiKey, clearKey);
    }

    @DeleteMapping("/api/external-sources/calendar/sources/{id}")
    @AuditLog(module = "DATASOURCE", action = "deleteCalendarSources")
    public Object deleteCalendarSources(@PathVariable("id") String pathId) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "delete");
        String id = SafePathUtils.sanitizeSegment(pathId);
        return ctx.getExternalDataSourceHub().deleteCalendarSource(id);
    }

    @GetMapping("/api/external-sources/webhooks")
    public Object getWebhooks() throws IOException {
        return ctx.getExternalDataSourceHub().getWebhooksState();
    }

    @PutMapping("/api/external-sources/webhooks/settings")
    @AuditLog(module = "DATASOURCE", action = "putWebhooksSettings")
    public Object putWebhooksSettings(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "put");
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        Boolean notifyFailover = req.get("notifyOnDataSourceFailover") instanceof Boolean b ? b : null;
        return ctx.getExternalDataSourceHub().updateWebhookSettings(notifyFailover);
    }

    @PostMapping("/api/external-sources/webhooks/channels")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "DATASOURCE", action = "postWebhooksChannels")
    public Object postWebhooksChannels(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "post");
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        ExternalSourcesConfig.WebhookChannelEntry entry = jsonMapper.convertValue(req, ExternalSourcesConfig.WebhookChannelEntry.class);
        String secret = req.get("secret") != null ? String.valueOf(req.get("secret")) : "";
        return ctx.getExternalDataSourceHub().upsertWebhookChannel(entry, secret, false);
    }

    @PostMapping("/api/external-sources/webhooks/channels/{id}/test")
    @AuditLog(module = "DATASOURCE", action = "postWebhooksChannelsTest")
    public Object postWebhooksChannelsTest(@PathVariable("id") String pathId) throws IOException {
        String id = SafePathUtils.sanitizeSegment(pathId);
        return ctx.getExternalDataSourceHub().testWebhookChannel(id);
    }

    @PutMapping("/api/external-sources/webhooks/channels/{id}")
    @AuditLog(module = "DATASOURCE", action = "putWebhooksChannels")
    public Object putWebhooksChannels(@PathVariable("id") String pathId, @RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "put");
        String id = SafePathUtils.sanitizeSegment(pathId);
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        ExternalSourcesConfig.WebhookChannelEntry entry = jsonMapper.convertValue(req, ExternalSourcesConfig.WebhookChannelEntry.class);
        entry.setId(id);
        String secret = req.get("secret") != null ? String.valueOf(req.get("secret")) : "";
        boolean clearSecret = Boolean.TRUE.equals(req.get("clearSecret"));
        return ctx.getExternalDataSourceHub().upsertWebhookChannel(entry, secret, clearSecret);
    }

    @DeleteMapping("/api/external-sources/webhooks/channels/{id}")
    @AuditLog(module = "DATASOURCE", action = "deleteWebhooksChannels")
    public Object deleteWebhooksChannels(@PathVariable("id") String pathId) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "delete");
        String id = SafePathUtils.sanitizeSegment(pathId);
        return ctx.getExternalDataSourceHub().deleteWebhookChannel(id);
    }

    @PostMapping("/api/external-sources/ai/switch")
    @AuditLog(module = "DATASOURCE", action = "postAiSwitch")
    public Object postAiSwitch(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("external_sources", "post");
        var klineSched = ctx.getLiveSyncScheduler().getHealthCheckStatus();
        Map<String, Object> req = jsonMapper.readValue(rawBody, new TypeReference<>() {});
        AiAdvisorConfig aiCfg = ctx.loadAiConfigSafe();
        aiCfg.ensureNormalized();
        if (req.get("mode") != null && !String.valueOf(req.get("mode")).isBlank()) {
            aiCfg.setMode(String.valueOf(req.get("mode")).trim().toLowerCase(Locale.ROOT));
        }
        if (req.get("activeModelId") != null && !String.valueOf(req.get("activeModelId")).isBlank()) {
            String targetId = String.valueOf(req.get("activeModelId")).trim();
            if (aiCfg.findModel(targetId).isEmpty()) {
                throw new IllegalArgumentException("AI 模型档案不存在: " + targetId);
            }
            aiCfg.setActiveModelId(targetId);
        }
        if (req.containsKey("fallbackModelId")) {
            String fb = req.get("fallbackModelId") == null ? "" : String.valueOf(req.get("fallbackModelId")).trim();
            aiCfg.setFallbackModelId(fb);
        }
        aiCfg.ensureNormalized();
        AiAdvisorConfig.saveYamlAtomic(ctx.getAiConfigPath(), aiCfg);
        return ctx.getExternalDataSourceHub().buildOverview(ctx.getKlineDataSourceManager(), klineSched, ctx.loadAiConfigSafe());
    }

    @PostMapping("/api/external-sources/ai/models/{id}/test")
    @AuditLog(module = "DATASOURCE", action = "postAiModelsTest")
    public Object postAiModelsTest(@PathVariable("id") String pathId) throws IOException {
        String modelId = SafePathUtils.sanitizeSegment(pathId);
        AiAdvisorConfig aiCfg = ctx.loadAiConfigSafe();
        aiCfg.ensureNormalized();
        AiAdvisorConfig.ModelProfile prof = aiCfg.findModel(modelId)
                .orElseThrow(() -> new IllegalArgumentException("AI 模型档案不存在: " + modelId));
        LangChain4jModelFactory.ModelConnectionTestResult res =
                LangChain4jModelFactory.testModelConnection(prof, aiCfg.resolveApiKeyFor(prof));
        return res;
    }
}
