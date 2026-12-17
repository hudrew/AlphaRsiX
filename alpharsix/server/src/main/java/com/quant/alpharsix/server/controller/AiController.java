package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.LangChain4jModelFactory;
import com.quant.alpharsix.ai.rag.HistoricalPatternMemoryStore;
import com.quant.alpharsix.backtest.BatchExperimentRunner;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.Mt5CsvTickFeed;
import com.quant.alpharsix.backtest.loader.SyntheticTickFeed;
import com.quant.alpharsix.backtest.metrics.AiAttributionAnalyzer;
import com.quant.alpharsix.backtest.metrics.EmpiricalRagBuilder;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import com.quant.alpharsix.server.service.ResilientMarketOpsService;
import com.quant.alpharsix.server.service.ResearchTaskService;
import jakarta.servlet.http.HttpServletRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

@Tag(name = "AI Cognitive", description = "多模型激活/探活、IS 实证 RAG、灰区归因与按需 AI 诊断")
@RestController
@RequiredArgsConstructor
public class AiController {

    private final AlpharsixPortalContext ctx;
    private final ResilientMarketOpsService resilientOps;
    private final ResearchTaskService researchTasks;
    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();

    @Operation(summary = "激活主模型、降级模型或任务专属模型路由")
    @PostMapping("/api/ai/models/activate")
    @AuditLog(module = "AI", action = "activateAiModel")
    public Map<String, Object> activateAiModel(@Valid @RequestBody ControlPlaneDtos.ActivateAiModelRequest req) throws IOException {
        String modelId = req.modelId() == null ? "" : req.modelId().trim().toLowerCase(Locale.ROOT);
        String target = req.target() == null || req.target().isBlank() ? "ACTIVE" : req.target().trim().toUpperCase(Locale.ROOT);

        AiAdvisorConfig cfg = ctx.loadAiConfigSafe();
        if (!modelId.isBlank() && cfg.findModel(modelId).isEmpty()) {
            throw new IllegalArgumentException("未找到指定的模型配置 ID: " + modelId);
        }
        switch (target) {
            case "ACTIVE" -> {
                if (modelId.isBlank()) {
                    throw new IllegalArgumentException("激活主模型 ID 不能为空");
                }
                cfg.findModel(modelId).ifPresent(m -> m.setEnabled(true));
                cfg.setActiveModelId(modelId);
            }
            case "FALLBACK" -> cfg.setFallbackModelId(modelId);
            case "ALPHARSIX_REVIEW" -> cfg.getTaskRoutes().setAlpharsixReviewModelId(modelId);
            case "NEWS_IMPACT" -> cfg.getTaskRoutes().setNewsImpactModelId(modelId);
            case "SESSION_BRIEFING" -> cfg.getTaskRoutes().setSessionBriefingModelId(modelId);
            default -> throw new IllegalArgumentException("不支持的切换目标: " + target);
        }
        ctx.snapshotConfigBeforeWrite("ai", "activate_model");
        AiAdvisorConfig.saveYamlAtomic(ctx.getAiConfigPath(), cfg);
        ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "ai"));
        AiAdvisorConfig reloaded = ctx.loadAiConfigSafe();
        Map<String, Object> resp = new LinkedHashMap<>(ctx.buildAiConfigResponse(reloaded));
        resp.put("activated", true);
        return resp;
    }

    @Operation(summary = "测试指定或草稿 AI 模型连通性")
    @PostMapping("/api/ai/models/test")
    @AuditLog(module = "AI", action = "testAiModel")
    public Object testAiModel(@RequestBody Map<String, Object> req) {
        AiAdvisorConfig cfg = ctx.loadAiConfigSafe();
        String apiKeyInput = req.get("apiKeyInput") == null ? "" : String.valueOf(req.get("apiKeyInput")).trim();

        AiAdvisorConfig.ModelProfile profile;
        if (req.containsKey("profile") && req.get("profile") != null) {
            profile = jsonMapper.convertValue(req.get("profile"), AiAdvisorConfig.ModelProfile.class);
        } else {
            String modelId = req.get("modelId") == null ? cfg.getActiveModelId() : String.valueOf(req.get("modelId")).trim();
            profile = cfg.findModel(modelId)
                    .orElseThrow(() -> new IllegalArgumentException("未找到指定的模型配置 ID: " + modelId));
        }

        String resolvedKey = !apiKeyInput.isBlank() ? apiKeyInput : cfg.resolveApiKeyFor(profile);
        return LangChain4jModelFactory.testModelConnection(profile, resolvedKey);
    }

    @Operation(summary = "自动发现远端 OpenAI 兼容或 Ollama 可用模型清单")
    @PostMapping("/api/ai/models/discover")
    @AuditLog(module = "AI", action = "discoverAiModels")
    public Object discoverAiModels(@RequestBody ControlPlaneDtos.DiscoverAiModelsRequest req) {
        AiAdvisorConfig cfg = ctx.loadAiConfigSafe();

        String modelId = req.modelId() == null ? "" : req.modelId().trim().toLowerCase(Locale.ROOT);
        AiAdvisorConfig.ModelProfile savedProfile = modelId.isBlank() ? null : cfg.findModel(modelId).orElse(null);

        String protocol = req.protocol() != null && !req.protocol().isBlank()
                ? req.protocol().trim()
                : (savedProfile != null ? savedProfile.getProtocol() : "OPENAI_COMPATIBLE");
        String baseUrl = req.baseUrl() != null && !req.baseUrl().isBlank()
                ? req.baseUrl().trim()
                : (savedProfile != null ? savedProfile.getBaseUrl() : "");
        String baseUrlEnv = req.baseUrlEnv() != null
                ? req.baseUrlEnv().trim()
                : (savedProfile != null ? savedProfile.getBaseUrlEnv() : "");
        if (!baseUrlEnv.isBlank()) {
            String envUrl = System.getenv(baseUrlEnv);
            if (envUrl != null && !envUrl.isBlank()) {
                baseUrl = envUrl.trim();
            }
        }

        String resolvedKey = req.apiKeyInput() == null ? "" : req.apiKeyInput().trim();
        String apiKeyEnv = req.apiKeyEnv() != null
                ? req.apiKeyEnv().trim()
                : (savedProfile != null ? savedProfile.getApiKeyEnv() : "");
        if (resolvedKey.isBlank() && savedProfile != null) {
            resolvedKey = cfg.resolveApiKeyFor(savedProfile);
        }
        if (resolvedKey.isBlank() && !apiKeyEnv.isBlank()) {
            String envKey = System.getenv(apiKeyEnv);
            if (envKey != null) resolvedKey = envKey.trim();
        }

        return LangChain4jModelFactory.discoverRemoteModels(protocol, baseUrl, resolvedKey);
    }

    @Operation(summary = "获取 AI 灰区否决归因审计报告")
    @GetMapping("/api/ai/attribution")
    public Map<String, Object> getAiAttribution() throws IOException {
        Path file = ctx.getOutputDir().resolve("dashboard_data/ai_attribution.json");
        if (Files.exists(file)) {
            return jsonMapper.readValue(file.toFile(), new TypeReference<>() {});
        }
        return Map.of("attribution", AiAttributionAnalyzer.analyze(List.of()));
    }

    @Operation(summary = "查询 IS 实证 RAG 相似历史形态原型库")
    @GetMapping("/api/ai/rag")
    public Map<String, Object> getRagArchetypes() {
        HistoricalPatternMemoryStore store = new HistoricalPatternMemoryStore();
        int empiricalCount = store.loadEmpiricalFromJson(ctx.getOutputDir().resolve("rag_archetypes_is.json"));
        if (empiricalCount == 0) {
            empiricalCount = store.loadEmpiricalFromJson(ctx.getOutputDir().resolve("dashboard_data/rag_archetypes_is.json"));
        }
        return Map.of(
                "totalCount", store.listArchetypes().size(),
                "empiricalCount", empiricalCount,
                "archetypes", store.listArchetypes()
        );
    }

    @Operation(summary = "基于样本内历史数据重建 RAG 原型库")
    @PostMapping("/api/ai/rag/rebuild")
    @AuditLog(module = "AI", action = "rebuildRagArchetypes")
    public Map<String, Object> rebuildRagArchetypes() throws IOException {
        AlpharsixEngineConfig engCfg = ctx.loadEngineConfigSafe();
        InstrumentRegistry reg = ctx.loadRegistrySafe();
        BrokerTimeConverter conv = new BrokerTimeConverter(
                engCfg.getBrokerTimeZoneMode(), engCfg.getBrokerFixedOffsetHours(), engCfg.getBrokerCustomZoneId());
        List<BatchExperimentRunner.SymbolTask> tasks = new ArrayList<>();
        if (Files.isDirectory(ctx.getTickDir())) {
            try (Stream<Path> s = Files.list(ctx.getTickDir())) {
                for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                    String fn = p.getFileName().toString();
                    if (fn.toLowerCase(Locale.ROOT).endsWith(".csv") && !fn.toLowerCase(Locale.ROOT).contains("news")) {
                        String sym = fn.substring(0, fn.length() - 4).toUpperCase(Locale.ROOT);
                        InstrumentSpec spec = reg.find(sym);
                        if (spec != null) {
                            List<Bar> warmup = ctx.loadWarmupBarsForSymbol(sym, conv);
                            tasks.add(new BatchExperimentRunner.SymbolTask(
                                    spec, () -> new Mt5CsvTickFeed(p, spec, conv, engCfg.getMarketGapResetSec()), warmup, List.of()
                            ));
                        }
                    }
                }
            }
        }
        if (tasks.isEmpty()) {
            InstrumentSpec fallbackSpec = reg.find("XAUUSD");
            if (fallbackSpec == null) {
                fallbackSpec = reg.all().stream().findFirst()
                        .orElseThrow(() -> new IllegalStateException("InstrumentRegistry is empty"));
            }
            InstrumentSpec specForDemo = fallbackSpec;
            tasks.add(new BatchExperimentRunner.SymbolTask(
                    specForDemo, () -> SyntheticTickFeed.defaultDemo(specForDemo, 48), SyntheticTickFeed.generateWarmupBars(specForDemo), List.of()
            ));
        }
        IndicatorConfig disabledInd = IndicatorConfig.defaults();
        disabledInd.setEnabled(false);
        EngineRunMeta meta = EngineConfigLoader.createRunMeta(engCfg, "RAG_BUILD");
        List<SymbolBacktestPipeline.SymbolRunResult> results =
                BatchExperimentRunner.runMultiSymbol(meta, engCfg, disabledInd, List.of(), tasks, null, 2, 600);
        Path ragFile = ctx.getOutputDir().resolve("rag_archetypes_is.json");
        List<HistoricalPatternMemoryStore.PatternArchetype> built = EmpiricalRagBuilder.buildAndPersist(results, ragFile);
        if (!built.isEmpty()) {
            HistoricalPatternMemoryStore.saveEmpiricalToJson(ctx.getOutputDir().resolve("dashboard_data/rag_archetypes_is.json"), built);
        }
        HistoricalPatternMemoryStore store = new HistoricalPatternMemoryStore();
        int empiricalCount = store.loadEmpiricalFromJson(ragFile);
        return Map.of(
                "rebuilt", true,
                "builtCount", built.size(),
                "totalCount", store.listArchetypes().size(),
                "empiricalCount", empiricalCount,
                "archetypes", store.listArchetypes()
        );
    }

    @Operation(summary = "清空 SHA-256 确定性 AI 响应缓存")
    @DeleteMapping("/api/ai/cache")
    @AuditLog(module = "AI", action = "clearAiCache")
    public Map<String, Object> clearAiCache() throws IOException {
        Path cachePath = ctx.getOutputDir().resolve("ai_cache.jsonl");
        boolean deleted = Files.deleteIfExists(cachePath);
        return Map.of("cleared", true, "hadExistingFile", deleted);
    }

    @Operation(summary = "按需对指定周期 K 线快照执行 AI 认知诊断（Resilience4j 熔断保护）")
    @PostMapping("/api/ai/diagnose")
    @AuditLog(module = "AI", action = "onDemandAiDiagnose")
    public Object onDemandAiDiagnose(@Valid @RequestBody AlpharsixPortalContext.DiagnoseRequest req,
                                     HttpServletRequest request) throws IOException {
        String sym = req.symbol().trim().toUpperCase(Locale.ROOT);
        Timeframe targetTf = Timeframe.valueOf(req.timeframe().trim().toUpperCase(Locale.ROOT));
        long now = System.currentTimeMillis();
        long ts = req.utcTimestampMs() != null && req.utcTimestampMs() > 0 ? req.utcTimestampMs() : now;
        if (ts > now) throw new IllegalArgumentException("Diagnosis timestamp cannot be in the future");
        if (req.pageContext() != null) {
            return contextualDiagnosis(req.pageContext(), sym, targetTf, ts,
                    (String) request.getAttribute("research.key"));
        }
        var market = new PublishedDiagnosisContext(ctx, jsonMapper).load(sym, targetTf, ts);

        return resilientOps.assessAlpharsixResilient(diagnosisConfig(), market.snapshot(), targetTf,
                market.bars(), market.features());
    }

    private Map<String, Object> contextualDiagnosis(AlpharsixPortalContext.CopilotPageContext request,
                                                    String symbol, Timeframe tf, long timestamp, String actor) throws IOException {
        var page = CopilotEvidence.validate(request);
        var evidence = CopilotEvidence.load(page, symbol, tf.name(), actor, ctx.getMt5BacktestService(), researchTasks);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("disposition", "HUMAN_REVIEW_ONLY");
        response.put("hints", evidence.hints());
        if (evidence.facts() != null) response.put("facts", evidence.facts());
        if (!evidence.available()) {
            response.put("status", "EVIDENCE_UNAVAILABLE");
            return response;
        }
        try {
            var market = new PublishedDiagnosisContext(ctx, jsonMapper).load(symbol, tf, timestamp);
            var facts = evidence.facts() == null
                    ? new com.quant.alpharsix.ai.service.MarketFeatureTools.CopilotFacts(null, null) : evidence.facts();
            var assessment = resilientOps.assessAlpharsixResilient(diagnosisConfig(), market.snapshot(), tf,
                    market.bars(), market.features().withCopilotFacts(facts));
            // Old endpoint retains its exact response. Copilot does not return execution fields or act on them.
            response.put("assessment", Map.of("reasoningSummary", java.util.Objects.toString(assessment.reasoningSummary(), "")));
            response.put("status", "REVIEW_ONLY");
        } catch (IllegalArgumentException | com.quant.alpharsix.common.exception.BizException
                 | io.github.resilience4j.circuitbreaker.CallNotPermittedException ex) {
            response.put("status", "EVIDENCE_ONLY");
        }
        return response;
    }

    private AiAdvisorConfig diagnosisConfig() {
        AiAdvisorConfig aiCfg = ctx.loadAiConfigSafe();
        if ("off".equalsIgnoreCase(aiCfg.getMode())) aiCfg.setMode("mock");
        aiCfg.setCacheFilePath(ctx.getOutputDir().resolve("ai_cache.jsonl").toString());
        return aiCfg;
    }

    @Operation(summary = "评估宏观财经新闻语义冲击等级（Resilience4j 熔断保护）")
    @PostMapping("/api/ai/news-impact")
    @AuditLog(module = "AI", action = "aiNewsImpact")
    public Object aiNewsImpact(@Valid @RequestBody AlpharsixPortalContext.NewsImpactRequest req) {
        InstrumentSpec spec = ctx.loadRegistrySafe().require(req.symbol());
        long eventMs = req.eventUtcMs() > 0 ? req.eventUtcMs() : System.currentTimeMillis();
        CalendarEvent event = new CalendarEvent(
                "NEWS_" + UUID.randomUUID().toString().substring(0, 8),
                req.currency() == null || req.currency().isBlank() ? "USD" : req.currency().trim().toUpperCase(Locale.ROOT),
                req.country() == null ? "US" : req.country(),
                req.importance() == null ? "HIGH" : req.importance().toUpperCase(Locale.ROOT),
                req.eventName().trim(),
                eventMs,
                eventMs - 300_000L,
                eventMs + 300_000L,
                req.actual(),
                req.forecast(),
                req.previous()
        );
        AiAdvisorConfig aiCfg = ctx.loadAiConfigSafe();
        aiCfg.setCacheFilePath(ctx.getOutputDir().resolve("ai_cache.jsonl").toString());
        return resilientOps.evaluateNewsImpactResilient(aiCfg, event, spec);
    }
}
