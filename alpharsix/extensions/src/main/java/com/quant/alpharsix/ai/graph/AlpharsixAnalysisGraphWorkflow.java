package com.quant.alpharsix.ai.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.quant.alpharsix.ai.mask.TemporalPromptMasker;
import com.quant.alpharsix.ai.rag.HistoricalPatternMemoryStore;
import com.quant.alpharsix.ai.service.MarketFeatureTools;
import com.quant.alpharsix.ai.service.AlpharsixStructuredAiService;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * Spring AI Alibaba 2.0 multi-node StateGraph cognitive workflow:
 * 1. quantStructureNode  -> Analyze 8-TF resonance, conflict & gray-zone status
 * 2. ragSimilarityNode   -> Retrieve similar historical dimensionless pattern archetypes
 * 3. macroRiskNode       -> Inspect execution HALT / news / spread toxicity flags
 * 4. verdictSynthesisNode -> Produce final structured decision via LangChain4j AiServices (live) or deterministic synthesis (mock)
 */
public final class AlpharsixAnalysisGraphWorkflow {

    private static final String K_SNAPSHOT = "snapshot";
    private static final String K_TARGET_TF = "targetTf";
    private static final String K_RECENT_BARS = "recentBars";
    private static final String K_STRUCT_SUMMARY = "structSummary";
    private static final String K_RAG_SUMMARY = "ragSummary";
    private static final String K_RAG_TOP_LABEL = "ragTopLabel";
    private static final String K_RAG_CONT_WIN = "ragContWin";
    private static final String K_MACRO_RISK = "macroRisk";
    private static final String K_MASKED_PROMPT = "maskedPrompt";
    private static final String K_TOOL_MAP = "toolMap";
    private static final String K_MACRO_FLAG = "macroFlag";
    private static final String K_PUBLISHED_FEATURES = "publishedFeatures";
    private static final String K_OUTPUT = "structuredOutput";

    private final HistoricalPatternMemoryStore ragStore;
    private final MarketFeatureTools featureTools;
    private final AlpharsixStructuredAiService liveAiService; // nullable in mock/cache-only mode
    private final boolean allowGrayZoneVeto;
    private final CompiledGraph compiledGraph;

    public AlpharsixAnalysisGraphWorkflow(
            HistoricalPatternMemoryStore ragStore,
            MarketFeatureTools featureTools,
            AlpharsixStructuredAiService liveAiService,
            boolean allowGrayZoneVeto
    ) {
        this.ragStore = ragStore;
        this.featureTools = featureTools;
        this.liveAiService = liveAiService;
        this.allowGrayZoneVeto = allowGrayZoneVeto;
        this.compiledGraph = buildAndCompile();
    }

    private CompiledGraph buildAndCompile() {
        try {
            KeyStrategyFactory keyStrategyFactory = () -> {
                Map<String, KeyStrategy> strategies = new HashMap<>();
                strategies.put(K_SNAPSHOT, new ReplaceStrategy());
                strategies.put(K_TARGET_TF, new ReplaceStrategy());
                strategies.put(K_RECENT_BARS, new ReplaceStrategy());
                strategies.put(K_STRUCT_SUMMARY, new ReplaceStrategy());
                strategies.put(K_RAG_SUMMARY, new ReplaceStrategy());
                strategies.put(K_RAG_TOP_LABEL, new ReplaceStrategy());
                strategies.put(K_RAG_CONT_WIN, new ReplaceStrategy());
                strategies.put(K_MACRO_RISK, new ReplaceStrategy());
                strategies.put(K_MASKED_PROMPT, new ReplaceStrategy());
                strategies.put(K_TOOL_MAP, new ReplaceStrategy());
                strategies.put(K_MACRO_FLAG, new ReplaceStrategy());
                strategies.put(K_PUBLISHED_FEATURES, new ReplaceStrategy());
                strategies.put(K_OUTPUT, new ReplaceStrategy());
                return strategies;
            };

            StateGraph graph = new StateGraph(keyStrategyFactory);

            // Node 1: Quant multi-timeframe structure parser
            graph.addNode("quantStructureNode", node_async(state -> {
                MultiTimeframeSnapshot snap = (MultiTimeframeSnapshot) state.value(K_SNAPSHOT).orElseThrow();
                Timeframe targetTf = (Timeframe) state.value(K_TARGET_TF).orElseThrow();
                TimeframeAlpharsixState target = snap.states().get(targetTf);

                Map<String, String> toolMap = new HashMap<>();
                for (Map.Entry<Timeframe, TimeframeAlpharsixState> e : snap.states().entrySet()) {
                    TimeframeAlpharsixState s = e.getValue();
                    toolMap.put(e.getKey().name(), String.format(Locale.ROOT,
                            "alpharsix=%s dir=%s conf=%.2f R_ATR=%.2f volPct=%.2f ER=%.2f Pos=%.2f",
                            s.alpharsix(), s.direction(), s.confidence(), s.atrRatio(), s.volPercentile(), s.efficiencyRatio(), s.rangePosition()));
                }
                String macroFlag = snap.executionHaltActive()
                        ? "EXECUTION_HALT_ACTIVE(" + snap.haltReason() + ")"
                        : "NO_ACTIVE_HALT";

                boolean macroAligned = target != null && target.direction().sign() != 0
                        && Integer.signum(snap.macroAlignmentScore()) == target.direction().sign();
                boolean macroConflict = target != null && target.direction().sign() != 0
                        && Math.abs(snap.macroAlignmentScore()) >= 35
                        && Integer.signum(snap.macroAlignmentScore()) == -target.direction().sign();

                String structSummary = String.format(Locale.ROOT,
                        "TF=%s quantAlpharsix=%s dir=%s macroAligned=%s macroConflict=%s overallAlign=%d",
                        targetTf, target != null ? target.alpharsix() : "NA",
                        target != null ? target.direction() : "NA",
                        macroAligned, macroConflict, snap.overallAlignmentScore());

                return Map.of(
                        K_STRUCT_SUMMARY, structSummary,
                        K_TOOL_MAP, Map.copyOf(toolMap),
                        K_MACRO_FLAG, macroFlag
                );
            }));

            // Node 2: RAG similar historical pattern lookup (reuses precomputed values when provided)
            graph.addNode("ragSimilarityNode", node_async(state -> {
                if (state.value(K_RAG_SUMMARY).isPresent()
                        && state.value(K_RAG_TOP_LABEL).isPresent()
                        && state.value(K_RAG_CONT_WIN).isPresent()) {
                    return Map.of();
                }
                MultiTimeframeSnapshot snap = (MultiTimeframeSnapshot) state.value(K_SNAPSHOT).orElseThrow();
                Timeframe targetTf = (Timeframe) state.value(K_TARGET_TF).orElseThrow();
                TimeframeAlpharsixState target = snap.states().get(targetTf);
                List<HistoricalPatternMemoryStore.RagMatch> matches = ragStore.findTopSimilar(target, 2);
                String ragText = ragStore.formatRagSummary(matches);
                String topLabel = matches.isEmpty() ? "常规结构形态" : matches.get(0).archetype().labelCn();
                double contWin = matches.isEmpty() ? 0.50 : matches.get(0).archetype().continuationWinRate();

                return Map.of(
                        K_RAG_SUMMARY, ragText,
                        K_RAG_TOP_LABEL, topLabel,
                        K_RAG_CONT_WIN, contWin
                );
            }));

            // Node 3: Macro & Execution Risk Guardrail node (reuses precomputed masked prompt when provided)
            graph.addNode("macroRiskNode", node_async(state -> {
                MultiTimeframeSnapshot snap = (MultiTimeframeSnapshot) state.value(K_SNAPSHOT).orElseThrow();
                Timeframe targetTf = (Timeframe) state.value(K_TARGET_TF).orElseThrow();
                String maskedPrompt = state.value(K_MASKED_PROMPT, String.class).orElse("");
                if (maskedPrompt.isEmpty()) {
                    @SuppressWarnings("unchecked")
                    List<Bar> bars = (List<Bar>) state.value(K_RECENT_BARS).orElse(List.of());
                    String ragSummary = state.value(K_RAG_SUMMARY, String.class).orElse("");
                    maskedPrompt = TemporalPromptMasker.buildMaskedAlpharsixPrompt(snap, targetTf, bars, ragSummary);
                }
                String risk = snap.executionHaltActive()
                        ? "HALT_LOCKED:" + snap.haltReason()
                        : "NORMAL_RISK";
                return Map.of(
                        K_MACRO_RISK, risk,
                        K_MASKED_PROMPT, maskedPrompt
                );
            }));

            // Node 4: Final Verdict Synthesis (Live LangChain4j Structured Output or Deterministic Synthesis)
            graph.addNode("verdictSynthesisNode", node_async(state -> {
                MultiTimeframeSnapshot snap = (MultiTimeframeSnapshot) state.value(K_SNAPSHOT).orElseThrow();
                Timeframe targetTf = (Timeframe) state.value(K_TARGET_TF).orElseThrow();
                TimeframeAlpharsixState quant = snap.states().get(targetTf);
                String maskedPrompt = state.value(K_MASKED_PROMPT, String.class).orElse("");
                String topLabel = state.value(K_RAG_TOP_LABEL, String.class).orElse("常规结构");
                double ragContWin = state.value(K_RAG_CONT_WIN, Double.class).orElse(0.50);

                AlpharsixStructuredAiService.StructuredAlpharsixOutput output;
                if (liveAiService != null) {
                    @SuppressWarnings("unchecked")
                    Map<String, String> toolMap = (Map<String, String>) state.value(K_TOOL_MAP).orElse(Map.of());
                    String macroFlag = state.value(K_MACRO_FLAG, String.class).orElse("NO_ACTIVE_HALT");
                    featureTools.setThreadContext(toolMap, macroFlag,
                            state.value(K_PUBLISHED_FEATURES, MarketFeatureTools.PublishedFeatures.class).orElse(null));
                    try {
                        output = liveAiService.reviewAlpharsix(maskedPrompt);
                    } finally {
                        featureTools.clearThreadContext();
                    }
                } else {
                    output = deterministicCognitiveReview(snap, targetTf, quant, topLabel, ragContWin);
                }
                return Map.of(K_OUTPUT, output);
            }));

            graph.addEdge(StateGraph.START, "quantStructureNode");
            graph.addEdge("quantStructureNode", "ragSimilarityNode");
            graph.addEdge("ragSimilarityNode", "macroRiskNode");
            graph.addEdge("macroRiskNode", "verdictSynthesisNode");
            graph.addEdge("verdictSynthesisNode", StateGraph.END);

            return graph.compile();
        } catch (GraphStateException e) {
            throw new IllegalStateException("Failed to compile Spring AI Alibaba StateGraph workflow", e);
        }
    }

    public AlpharsixStructuredAiService.StructuredAlpharsixOutput execute(
            MultiTimeframeSnapshot snapshot,
            Timeframe targetTimeframe,
            List<Bar> recentBars
    ) {
        return execute(snapshot, targetTimeframe, recentBars, null, null, null, null);
    }

    public AlpharsixStructuredAiService.StructuredAlpharsixOutput execute(
            MultiTimeframeSnapshot snapshot,
            Timeframe targetTimeframe,
            List<Bar> recentBars,
            String precomputedRagSummary,
            String precomputedTopLabel,
            Double precomputedContWin,
            String precomputedMaskedPrompt
    ) {
        return execute(snapshot, targetTimeframe, recentBars, precomputedRagSummary,
                precomputedTopLabel, precomputedContWin, precomputedMaskedPrompt, null);
    }

    public AlpharsixStructuredAiService.StructuredAlpharsixOutput execute(
            MultiTimeframeSnapshot snapshot, Timeframe targetTimeframe, List<Bar> recentBars,
            String precomputedRagSummary, String precomputedTopLabel, Double precomputedContWin,
            String precomputedMaskedPrompt, MarketFeatureTools.PublishedFeatures features
    ) {
        Map<String, Object> inputs = new HashMap<>();
        inputs.put(K_SNAPSHOT, snapshot);
        inputs.put(K_TARGET_TF, targetTimeframe);
        if (features != null) inputs.put(K_PUBLISHED_FEATURES, features);
        inputs.put(K_RECENT_BARS, recentBars == null ? List.of() : recentBars);
        if (precomputedRagSummary != null && precomputedTopLabel != null && precomputedContWin != null) {
            inputs.put(K_RAG_SUMMARY, precomputedRagSummary);
            inputs.put(K_RAG_TOP_LABEL, precomputedTopLabel);
            inputs.put(K_RAG_CONT_WIN, precomputedContWin);
        }
        if (precomputedMaskedPrompt != null && !precomputedMaskedPrompt.isEmpty()) {
            inputs.put(K_MASKED_PROMPT, precomputedMaskedPrompt);
        }

        Optional<OverAllState> finalState = compiledGraph.invoke(inputs);
        if (finalState.isEmpty()) {
            throw new IllegalStateException("StateGraph workflow returned empty state");
        }
        return (AlpharsixStructuredAiService.StructuredAlpharsixOutput) finalState.get().value(K_OUTPUT)
                .orElseThrow(() -> new IllegalStateException("Missing structuredOutput in StateGraph result"));
    }

    /**
     * Deterministic cognitive review used in offline mock mode & CI verification.
     * Evaluates multi-TF conflict, RAG archetype win rate, and HALT hard lock.
     */
    private AlpharsixStructuredAiService.StructuredAlpharsixOutput deterministicCognitiveReview(
            MultiTimeframeSnapshot snap,
            Timeframe tf,
            TimeframeAlpharsixState quant,
            String topRagLabel,
            double ragContWin
    ) {
        // Hard Guardrail: AI NEVER lifts HALT!
        if (quant.alpharsix() == MarketAlpharsix.HALT) {
            return new AlpharsixStructuredAiService.StructuredAlpharsixOutput(
                    MarketAlpharsix.HALT.name(),
                    MarketDirection.NEUTRAL.name(),
                    1.0,
                    true,
                    false,
                    List.of("硬风控熔断保护", topRagLabel),
                    "量化层已触发硬熔断(" + quant.reasonCode() + ")，AI 严格维持禁开仓风控状态。"
            );
        }

        List<String> patterns = new ArrayList<>();
        patterns.add(topRagLabel);

        boolean macroConflict = quant.direction().sign() != 0
                && Math.abs(snap.macroAlignmentScore()) >= 40
                && Integer.signum(snap.macroAlignmentScore()) == -quant.direction().sign();
        boolean intradayAligned = quant.direction().sign() != 0
                && Integer.signum(snap.intradayAlignmentScore()) == quant.direction().sign();

        if (macroConflict) {
            patterns.add("高周期逆风冲突");
        } else if (intradayAligned) {
            patterns.add("多周期同向共振");
        }

        // Gray-zone false breakout / trap veto heuristic
        boolean weakTrendTrap = quant.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND
                && quant.confidence() < 0.62
                && (macroConflict || ragContWin < 0.45);

        if (weakTrendTrap && allowGrayZoneVeto) {
            patterns.add("灰区假突破降级");
            return new AlpharsixStructuredAiService.StructuredAlpharsixOutput(
                    MarketAlpharsix.HIGH_VOL_CHOP.name(),
                    quant.rangePosition() > 0.75 ? MarketDirection.BEARISH.name()
                            : (quant.rangePosition() < 0.25 ? MarketDirection.BULLISH.name() : MarketDirection.NEUTRAL.name()),
                    0.74,
                    false,
                    true,
                    patterns,
                    String.format(Locale.ROOT,
                            "%s 周期趋势切态处于置信度灰区(%.2f)且与宏观方向背离，RAG 匹配「%s」(延续胜率%.0f%%)，建议否决追单降级为洗盘观察。",
                            tf.name(), quant.confidence(), topRagLabel, ragContWin * 100.0)
            );
        }

        double boostedConf = Math.min(0.96, quant.confidence() + (intradayAligned ? 0.08 : 0.0));
        String dirCn = switch (quant.direction()) {
            case BULLISH -> "偏多";
            case BEARISH -> "偏空";
            case NEUTRAL -> "中性";
        };
        String summary = String.format(Locale.ROOT,
                "%s 周期维持 %s(%s)，多周期总共振 %+d，匹配历史形态「%s」(延续参考 %.0f%%)%s。",
                tf.name(), quant.alpharsix().name(), dirCn, snap.overallAlignmentScore(),
                topRagLabel, ragContWin * 100.0,
                snap.executionHaltActive() ? "；注意微观执行层正处于熔断保护" : "");

        return new AlpharsixStructuredAiService.StructuredAlpharsixOutput(
                quant.alpharsix().name(),
                quant.direction().name(),
                boostedConf,
                true,
                false,
                patterns,
                summary
        );
    }
}
