package com.quant.alpharsix.ai.advisor;

import com.quant.alpharsix.ai.cache.DeterministicAiResponseCache;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiTaskType;
import com.quant.alpharsix.ai.config.LangChain4jModelFactory;
import com.quant.alpharsix.ai.graph.AlpharsixAnalysisGraphWorkflow;
import com.quant.alpharsix.ai.mask.TemporalPromptMasker;
import com.quant.alpharsix.ai.rag.HistoricalPatternMemoryStore;
import com.quant.alpharsix.ai.service.MarketFeatureTools;
import com.quant.alpharsix.ai.service.AlpharsixStructuredAiService;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiNewsImpact;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.AiAlpharsixAdvisor;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Dual-speed Hybrid AI Alpharsix Advisor implementing AiAlpharsixAdvisor SPI:
 * - Combines Spring AI Alibaba 2.0 StateGraph workflow + LangChain4j AiServices Structured Output & @Tool
 * - Supports multi-model profiles, per-task routing (ALPHARSIX_REVIEW / NEWS_IMPACT / SESSION_BRIEFING), and optional fallback failover
 * - Enforces TemporalPromptMasker (zero calendar dates / zero absolute prices)
 * - Uses SHA-256 DeterministicAiResponseCache keyed by (profile, model, promptVersion, maskedInput)
 * - Supports modes: off | mock | cache-only | live
 * - Enforces bounded timeout degradation (<= timeoutMs -> fallback to pure quant)
 * - Hard Guardrail: AI NEVER lifts or overrides quant HALT!
 */
public final class HybridAiAlpharsixAdvisor implements AiAlpharsixAdvisor, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(HybridAiAlpharsixAdvisor.class);

    private static final long COPILOT_MAX_INFERENCE_MS = 2_000L;
    private static final String MOCK_MODEL = "mock-deterministic-v1.8";

    private final AiAdvisorConfig config;
    private final HistoricalPatternMemoryStore ragStore;
    private final MarketFeatureTools featureTools;
    private final DeterministicAiResponseCache cache;
    private final AlpharsixStructuredAiService customServiceForTest;
    private final AlpharsixAnalysisGraphWorkflow mockWorkflow;
    private final Map<String, Optional<AlpharsixStructuredAiService>> liveServiceCache = new ConcurrentHashMap<>();
    private final Map<String, AlpharsixAnalysisGraphWorkflow> workflowCache = new ConcurrentHashMap<>();
    private final ExecutorService inferenceExecutor;

    public HybridAiAlpharsixAdvisor(AiAdvisorConfig config) {
        this(config, null);
    }

    public HybridAiAlpharsixAdvisor(AiAdvisorConfig config, AlpharsixStructuredAiService customServiceForTest) {
        this.config = config == null ? AiAdvisorConfig.defaults() : config;
        this.config.ensureNormalized();
        this.ragStore = new HistoricalPatternMemoryStore();
        Path cachePath = (this.config.getCacheFilePath() != null && !this.config.getCacheFilePath().isBlank())
                ? Path.of(this.config.getCacheFilePath())
                : null;
        if (cachePath != null && cachePath.getParent() != null) {
            int empCnt = this.ragStore.loadEmpiricalFromJson(cachePath.getParent().resolve("rag_archetypes_is.json"));
            if (empCnt > 0) {
                log.info("Loaded {} In-Sample empirical RAG archetypes into HistoricalPatternMemoryStore", empCnt);
            }
        }
        this.featureTools = new MarketFeatureTools();
        this.customServiceForTest = customServiceForTest;
        this.cache = new DeterministicAiResponseCache(cachePath);
        this.mockWorkflow = new AlpharsixAnalysisGraphWorkflow(
                ragStore,
                featureTools,
                customServiceForTest,
                this.config.isAllowGrayZoneVeto()
        );
        this.inferenceExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    @Override
    public String advisorId() {
        return "HYBRID_SAA2_LC4J_" + config.getMode().toUpperCase(Locale.ROOT);
    }

    public String describeEffectiveModel(AiTaskType taskType) {
        if ("mock".equalsIgnoreCase(config.getMode())) {
            return "MOCK/mock-deterministic-v1.8";
        }
        if ("off".equalsIgnoreCase(config.getMode())) {
            return "OFF/quant-only";
        }
        return config.resolveModelForTask(taskType)
                .map(p -> p.getVendor().toUpperCase(Locale.ROOT) + "/" + p.getModelName())
                .orElse("MOCK/mock-deterministic-v1.8");
    }

    public boolean shouldTriggerForEvent(MultiTimeframeSnapshot snapshot, Timeframe tf, boolean isBarClose) {
        if ("off".equalsIgnoreCase(config.getMode())) {
            return false;
        }
        TimeframeAlpharsixState st = snapshot.states().get(tf);
        if (st == null || !st.warmupComplete()) {
            return false;
        }
        if (isBarClose && config.getTriggerOnHighTimeframeClose() != null
                && config.getTriggerOnHighTimeframeClose().contains(tf)) {
            return true;
        }
        boolean coreAlpharsix = st.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND || st.alpharsix() == MarketAlpharsix.HIGH_VOL_CHOP;
        if (!coreAlpharsix) {
            return false;
        }
        boolean inGrayZone = st.confidence() >= config.getGrayZoneConfidenceMin()
                && st.confidence() <= config.getGrayZoneConfidenceMax();
        boolean macroConflict = config.isTriggerOnMacroConflict()
                && st.direction().sign() != 0
                && Math.abs(snapshot.macroAlignmentScore()) >= 40
                && Integer.signum(snapshot.macroAlignmentScore()) == -st.direction().sign();
        return inGrayZone || macroConflict;
    }

    @Override
    public AiAlpharsixAssessment assessAlpharsix(
            MultiTimeframeSnapshot snapshot,
            Timeframe targetTimeframe,
            List<Bar> recentBars
    ) {
        return assessAlpharsix(snapshot, targetTimeframe, recentBars, null);
    }

    public AiAlpharsixAssessment assessAlpharsix(
            MultiTimeframeSnapshot snapshot, Timeframe targetTimeframe, List<Bar> recentBars,
            MarketFeatureTools.PublishedFeatures features
    ) {
        TimeframeAlpharsixState quant = snapshot.states().get(targetTimeframe);
        if (quant == null) {
            throw new IllegalArgumentException("Snapshot does not contain timeframe " + targetTimeframe);
        }

        Optional<AiAdvisorConfig.ModelProfile> primaryOpt = config.resolveModelForTask(AiTaskType.ALPHARSIX_REVIEW);
        boolean isMockMode = "mock".equalsIgnoreCase(config.getMode());
        String effectiveProvider = isMockMode
                ? "mock"
                : primaryOpt.map(p -> p.getVendor() + ":" + p.getId()).orElse(config.getProvider());
        String effectiveModel = isMockMode
                ? MOCK_MODEL
                : primaryOpt.map(AiAdvisorConfig.ModelProfile::getModelName).orElse(config.effectiveModelName(AiTaskType.ALPHARSIX_REVIEW));

        // Build deterministic masked prompt fingerprint BEFORE any AI call (reused inside StateGraph)
        List<HistoricalPatternMemoryStore.RagMatch> ragMatches = features == null ? ragStore.findTopSimilar(quant, 2) : List.of();
        String ragSummary = ragStore.formatRagSummary(ragMatches);
        String ragTopLabel = ragMatches.isEmpty() ? "常规结构形态" : ragMatches.get(0).archetype().labelCn();
        double ragContWin = ragMatches.isEmpty() ? 0.50 : ragMatches.get(0).archetype().continuationWinRate();
        String maskedInput = TemporalPromptMasker.buildMaskedAlpharsixPrompt(
                snapshot, targetTimeframe, recentBars, ragSummary)
                + (features == null ? "" : features.maskedPromptSuffix());
        TemporalPromptMasker.assertNoTemporalLeakage(maskedInput);
        String inputHash = reviewCacheKey(effectiveProvider, effectiveModel, maskedInput);

        if ("off".equalsIgnoreCase(config.getMode())) {
            return quantFallback(snapshot, targetTimeframe, quant, inputHash, "off", "quant-only", "AI 模式已关闭，直接使用纯量化判定。", 0L);
        }

        // 1. Check SHA-256 deterministic cache first
        Optional<AiAlpharsixAssessment> cached = cache.get(inputHash)
                .filter(hit -> effectiveProvider.equals(hit.provider()) && effectiveModel.equals(hit.model()));
        if (cached.isPresent()) {
            AiAlpharsixAssessment hit = enforceHaltHardGuardrail(cached.get(), snapshot, quant);
            return new AiAlpharsixAssessment(
                    snapshot.symbol(), targetTimeframe, snapshot.utcTimestampMs(),
                    hit.provider(), hit.model(), hit.inputHash(),
                    hit.aiAlpharsix(), hit.aiDirection(), hit.aiConfidence(),
                    hit.agreeWithQuant(), hit.vetoRecommended(),
                    hit.keyPatterns(), hit.reasoningSummary(), 0L, true
            );
        }

        if ("cache-only".equalsIgnoreCase(config.getMode())) {
            return quantFallback(snapshot, targetTimeframe, quant, inputHash, "cache-only", effectiveModel,
                    "cache-only 模式未命中缓存，自动回退纯量化判定。", 0L);
        }

        long primaryTimeoutMs = primaryOpt.map(p -> p.effectiveTimeoutMs(config.getTimeoutMs()))
                .orElse(Math.max(100L, config.getTimeoutMs()));
        boolean contextual = features != null && features.copilotFacts() != null;
        long primaryBudgetMs = contextual ? Math.clamp(primaryTimeoutMs, 100L, COPILOT_MAX_INFERENCE_MS)
                : Math.max(100L, primaryTimeoutMs);
        // Resolve the contextual model within the same deadline. The old path preserves its prior behavior.
        AlpharsixAnalysisGraphWorkflow primaryWorkflow = contextual ? null
                : resolveWorkflow(primaryOpt.orElse(null), primaryTimeoutMs);

        // 2. Execute Spring AI Alibaba 2.0 StateGraph workflow under strict timeout
        long startNs = System.nanoTime();
        boolean mockFallback = "live".equalsIgnoreCase(config.getMode()) && primaryWorkflow == mockWorkflow;
        String usedProvider = mockFallback ? "mock_fallback" : effectiveProvider;
        String usedModel = mockFallback ? MOCK_MODEL : effectiveModel;
        AlpharsixStructuredAiService.StructuredAlpharsixOutput out = null;
        Exception primaryFailure = null;

        Future<ReviewResult> future = inferenceExecutor.submit(() -> {
            AlpharsixAnalysisGraphWorkflow workflow = contextual
                    ? resolveWorkflow(primaryOpt.orElse(null), primaryBudgetMs) : primaryWorkflow;
            boolean mock = "live".equalsIgnoreCase(config.getMode()) && workflow == mockWorkflow;
            return new ReviewResult(workflow.execute(
                    snapshot, targetTimeframe, recentBars, ragSummary, ragTopLabel, ragContWin, maskedInput, features),
                    mock);
        });
        try {
            ReviewResult result = future.get(primaryBudgetMs, TimeUnit.MILLISECONDS);
            out = result.output();
            if (result.mockFallback()) {
                mockFallback = true;
                usedProvider = "mock_fallback";
                usedModel = MOCK_MODEL;
            }
        } catch (Exception ex) {
            future.cancel(true);
            primaryFailure = ex;
        }

        // 3. Optional fallback model failover when live primary fails and budget allows
        if (!contextual && out == null && "live".equalsIgnoreCase(config.getMode()) && customServiceForTest == null) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            Optional<AiAdvisorConfig.ModelProfile> fallbackOpt =
                    config.resolveFallbackModel(primaryOpt.map(AiAdvisorConfig.ModelProfile::getId).orElse(""));
            if (fallbackOpt.isPresent()) {
                AiAdvisorConfig.ModelProfile fb = fallbackOpt.get();
                long fbConfiguredTimeoutMs = fb.effectiveTimeoutMs(config.getTimeoutMs());
                long fbBudgetMs = Math.max(400L, fbConfiguredTimeoutMs - Math.min(elapsedMs, 500L));
                // Key cache by profile configured timeout (never by per-call fbBudgetMs) to prevent unbounded leaks
                AlpharsixAnalysisGraphWorkflow fbWorkflow = resolveWorkflow(fb, fbConfiguredTimeoutMs);
                if (fbWorkflow != mockWorkflow) {
                    Future<AlpharsixStructuredAiService.StructuredAlpharsixOutput> fbFuture =
                            inferenceExecutor.submit(() -> fbWorkflow.execute(
                                    snapshot, targetTimeframe, recentBars, ragSummary, ragTopLabel, ragContWin, maskedInput, features));
                    try {
                        out = fbFuture.get(fbBudgetMs, TimeUnit.MILLISECONDS);
                        usedProvider = fb.getVendor() + ":" + fb.getId();
                        usedModel = fb.getModelName();
                    } catch (Exception fbEx) {
                        fbFuture.cancel(true);
                        log.warn("Fallback AI model [{}] also failed: {}", fb.getId(), fbEx.getClass().getSimpleName());
                    }
                }
            }
        }

        long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
        if (out == null) {
            log.warn("AI alpharsix assessment timed out or failed ({}ms): {}; falling back to pure quant",
                    latencyMs, primaryFailure != null ? primaryFailure.getClass().getSimpleName() : "unknown");
            return quantFallback(snapshot, targetTimeframe, quant, inputHash, effectiveProvider, effectiveModel,
                    "AI 推理超时或异常，已安全降级回退纯量化判定。", latencyMs);
        }

        MarketAlpharsix aiAlpharsix = parseAlpharsix(out.alpharsix(), quant.alpharsix());
        MarketDirection aiDir = parseDirection(out.direction(), quant.direction());
        double aiConf = Math.max(0.05, Math.min(0.99, out.confidence()));

        AiAlpharsixAssessment raw = new AiAlpharsixAssessment(
                snapshot.symbol(),
                targetTimeframe,
                snapshot.utcTimestampMs(),
                usedProvider,
                usedModel,
                reviewCacheKey(usedProvider, usedModel, maskedInput),
                aiAlpharsix,
                aiDir,
                aiConf,
                out.agreeWithQuant(),
                out.vetoRecommended(),
                out.keyPatterns() == null ? List.of() : out.keyPatterns(),
                out.reasoningSummaryCn() == null ? "" : out.reasoningSummaryCn(),
                latencyMs,
                false
        );
        AiAlpharsixAssessment guarded = enforceHaltHardGuardrail(raw, snapshot, quant);
        if (!mockFallback) {
            cache.put(guarded);
        }
        return guarded;
    }

    private record ReviewResult(AlpharsixStructuredAiService.StructuredAlpharsixOutput output,
                                boolean mockFallback) {}

    private String reviewCacheKey(String provider, String model, String maskedInput) {
        // Earlier live entries can contain unmarked mock/failover output; never reuse those keys.
        String version = "mock".equals(provider) ? config.getPromptVersion()
                : "provider-isolation-v2:" + config.getPromptVersion();
        return DeterministicAiResponseCache.sha256Key(provider, model, version, maskedInput);
    }

    @Override
    public AiNewsImpact evaluateNewsImpact(CalendarEvent event, InstrumentSpec instrument) {
        String maskedNews = TemporalPromptMasker.buildMaskedNewsPrompt(event, instrument);
        if ("live".equalsIgnoreCase(config.getMode())) {
            Optional<AiAdvisorConfig.ModelProfile> primaryOpt = config.resolveModelForTask(AiTaskType.NEWS_IMPACT);
            long timeoutMs = primaryOpt.map(p -> p.effectiveTimeoutMs(config.getTimeoutMs()))
                    .orElse(Math.max(100L, config.getTimeoutMs()));
            Optional<AlpharsixStructuredAiService> svc = resolveServiceForTask(primaryOpt.orElse(null), timeoutMs);
            if (svc.isPresent()) {
                AlpharsixStructuredAiService.StructuredNewsOutput out = callNewsWithTimeout(svc.get(), maskedNews, timeoutMs, event.eventName());
                if (out == null && customServiceForTest == null) {
                    Optional<AiAdvisorConfig.ModelProfile> fbOpt =
                            config.resolveFallbackModel(primaryOpt.map(AiAdvisorConfig.ModelProfile::getId).orElse(""));
                    if (fbOpt.isPresent()) {
                        long fbTimeout = fbOpt.get().effectiveTimeoutMs(config.getTimeoutMs());
                        Optional<AlpharsixStructuredAiService> fbSvc = resolveLiveService(fbOpt.get(), fbTimeout);
                        if (fbSvc.isPresent()) {
                            out = callNewsWithTimeout(fbSvc.get(), maskedNews, fbTimeout, event.eventName());
                        }
                    }
                }
                if (out != null) {
                    return new AiNewsImpact(
                            event.eventId(),
                            instrument.symbol(),
                            out.severity() == null ? event.importance() : out.severity().toUpperCase(Locale.ROOT),
                            Math.max(60, out.recommendedBlackoutBeforeSec()),
                            Math.max(60, out.recommendedBlackoutAfterSec()),
                            parseDirection(out.macroBias(), MarketDirection.NEUTRAL),
                            out.impactSummaryCn() == null ? event.eventName() : out.impactSummaryCn()
                    );
                }
            }
        }

        // Deterministic heuristic fallback for mock / offline / degraded mode
        String titleUpper = event.eventName() == null ? "" : event.eventName().toUpperCase(Locale.ROOT);
        boolean extreme = titleUpper.contains("NFP") || titleUpper.contains("NON-FARM")
                || titleUpper.contains("CPI") || titleUpper.contains("FOMC")
                || titleUpper.contains("RATE DECISION");
        String severity = extreme ? "EXTREME" : (event.isHighImportance() ? "HIGH" : "MEDIUM");
        int before = extreme ? 300 : 180;
        int after = extreme ? 600 : 300;
        return new AiNewsImpact(
                event.eventId(),
                instrument.symbol(),
                severity,
                before,
                after,
                MarketDirection.NEUTRAL,
                String.format(Locale.ROOT, "关联币种 %s 高关注事件「%s」，冲击等级 %s，建议维持前后 %ds/%ds 黑窗保护。",
                        event.currency(), event.eventName(), severity, before, after)
        );
    }

    /**
     * Generates a structured Asia / London / New York session briefing using an isolated
     * long-timeout (25s+) inference channel so it never interferes with low-latency alpharsix checks.
     * Supports per-task SESSION_BRIEFING model routing and optional fallback failover.
     */
    public AlpharsixStructuredAiService.StructuredSessionBriefingOutput generateSessionBriefing(
            String sessionLabelCn,
            String briefingContext,
            AlpharsixStructuredAiService.StructuredSessionBriefingOutput fallbackOutput
    ) {
        if ("live".equalsIgnoreCase(config.getMode())) {
            Optional<AiAdvisorConfig.ModelProfile> primaryOpt = config.resolveModelForTask(AiTaskType.SESSION_BRIEFING);
            long baseTimeout = primaryOpt.map(p -> p.effectiveTimeoutMs(config.getTimeoutMs()))
                    .orElse(config.getTimeoutMs());
            long longTimeoutMs = Math.max(25_000L, baseTimeout * 6L);
            Optional<AlpharsixStructuredAiService> svc = resolveServiceForTask(primaryOpt.orElse(null), longTimeoutMs);
            if (svc.isPresent()) {
                AlpharsixStructuredAiService.StructuredSessionBriefingOutput out =
                        callBriefingWithTimeout(svc.get(), briefingContext, longTimeoutMs, sessionLabelCn);
                if (out != null) {
                    return out;
                }
            }
            if (customServiceForTest == null) {
                Optional<AiAdvisorConfig.ModelProfile> fbOpt =
                        config.resolveFallbackModel(primaryOpt.map(AiAdvisorConfig.ModelProfile::getId).orElse(""));
                if (fbOpt.isPresent()) {
                    long fbTimeout = Math.max(25_000L, fbOpt.get().effectiveTimeoutMs(config.getTimeoutMs()) * 6L);
                    Optional<AlpharsixStructuredAiService> fbSvc = resolveLiveService(fbOpt.get(), fbTimeout);
                    if (fbSvc.isPresent()) {
                        AlpharsixStructuredAiService.StructuredSessionBriefingOutput out =
                                callBriefingWithTimeout(fbSvc.get(), briefingContext, fbTimeout, sessionLabelCn);
                        if (out != null) {
                            return out;
                        }
                    }
                }
            }
        }
        return fallbackOutput;
    }

    private AlpharsixStructuredAiService.StructuredNewsOutput callNewsWithTimeout(
            AlpharsixStructuredAiService svc,
            String maskedNews,
            long timeoutMs,
            String eventName
    ) {
        Future<AlpharsixStructuredAiService.StructuredNewsOutput> fut =
                inferenceExecutor.submit(() -> svc.assessNewsImpact(maskedNews));
        try {
            return fut.get(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            fut.cancel(true);
            log.warn("AI news evaluation fallback for {}: {}", eventName, ex.getMessage());
            return null;
        }
    }

    private AlpharsixStructuredAiService.StructuredSessionBriefingOutput callBriefingWithTimeout(
            AlpharsixStructuredAiService svc,
            String briefingContext,
            long longTimeoutMs,
            String sessionLabelCn
    ) {
        Future<AlpharsixStructuredAiService.StructuredSessionBriefingOutput> fut =
                inferenceExecutor.submit(() -> svc.generateSessionBriefing(briefingContext));
        try {
            AlpharsixStructuredAiService.StructuredSessionBriefingOutput out =
                    fut.get(longTimeoutMs, TimeUnit.MILLISECONDS);
            if (out != null && out.headline() != null && !out.headline().isBlank()) {
                return out;
            }
        } catch (Exception ex) {
            fut.cancel(true);
            log.warn("AI session briefing fallback for {}: {}", sessionLabelCn, ex.getMessage());
        }
        return null;
    }

    private Optional<AlpharsixStructuredAiService> resolveServiceForTask(
            AiAdvisorConfig.ModelProfile profile,
            long timeoutMs
    ) {
        if (customServiceForTest != null) {
            return Optional.of(customServiceForTest);
        }
        return resolveLiveService(profile, timeoutMs);
    }

    private Optional<AlpharsixStructuredAiService> resolveLiveService(
            AiAdvisorConfig.ModelProfile profile,
            long timeoutMs
    ) {
        if (profile == null || !"live".equalsIgnoreCase(config.getMode())) {
            return Optional.empty();
        }
        String cacheKey = profile.getId() + "|" + timeoutMs;
        return liveServiceCache.computeIfAbsent(cacheKey, k -> {
            Optional<ChatModel> chatModel = LangChain4jModelFactory.createChatModelForProfile(config, profile, timeoutMs);
            return chatModel.map(model -> AiServices.builder(AlpharsixStructuredAiService.class)
                    .chatModel(model)
                    .tools(featureTools)
                    .build());
        });
    }

    private AlpharsixAnalysisGraphWorkflow resolveWorkflow(
            AiAdvisorConfig.ModelProfile profile,
            long timeoutMs
    ) {
        if (customServiceForTest != null || !"live".equalsIgnoreCase(config.getMode()) || profile == null) {
            return mockWorkflow;
        }
        Optional<AlpharsixStructuredAiService> liveSvc = resolveLiveService(profile, timeoutMs);
        if (liveSvc.isEmpty()) {
            return mockWorkflow;
        }
        String key = profile.getId() + "|" + timeoutMs;
        return workflowCache.computeIfAbsent(key, k -> new AlpharsixAnalysisGraphWorkflow(
                ragStore,
                featureTools,
                liveSvc.get(),
                config.isAllowGrayZoneVeto()
        ));
    }

    /**
     * Hard Guardrail: AI is NEVER permitted to lift or override quant HALT!
     */
    private AiAlpharsixAssessment enforceHaltHardGuardrail(
            AiAlpharsixAssessment assessment,
            MultiTimeframeSnapshot snapshot,
            TimeframeAlpharsixState quant
    ) {
        if (quant.alpharsix() == MarketAlpharsix.HALT) {
            return new AiAlpharsixAssessment(
                    assessment.symbol(),
                    assessment.timeframe(),
                    assessment.utcTimestampMs(),
                    assessment.provider(),
                    assessment.model(),
                    assessment.inputHash(),
                    MarketAlpharsix.HALT,
                    MarketDirection.NEUTRAL,
                    1.0,
                    true,
                    false,
                    assessment.keyPatterns(),
                    "【硬风控锁】量化层已触发 HALT 硬熔断(" + quant.reasonCode() + ")，AI 无权解除熔断。",
                    assessment.latencyMs(),
                    assessment.fromCache()
            );
        }
        return assessment;
    }

    private AiAlpharsixAssessment quantFallback(
            MultiTimeframeSnapshot snapshot,
            Timeframe tf,
            TimeframeAlpharsixState quant,
            String inputHash,
            String provider,
            String model,
            String reasonCn,
            long latencyMs
    ) {
        return new AiAlpharsixAssessment(
                snapshot.symbol(), tf, snapshot.utcTimestampMs(),
                provider, model, inputHash,
                quant.alpharsix(), quant.direction(), quant.confidence(),
                true, false, List.of("纯量化回退"), reasonCn, latencyMs, false
        );
    }

    private static MarketAlpharsix parseAlpharsix(String text, MarketAlpharsix fallback) {
        if (text == null || text.isBlank()) return fallback;
        try {
            return MarketAlpharsix.valueOf(text.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static MarketDirection parseDirection(String text, MarketDirection fallback) {
        if (text == null || text.isBlank()) return fallback;
        try {
            return MarketDirection.valueOf(text.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    public DeterministicAiResponseCache cache() {
        return cache;
    }

    @Override
    public void close() {
        inferenceExecutor.shutdownNow();
    }
}
