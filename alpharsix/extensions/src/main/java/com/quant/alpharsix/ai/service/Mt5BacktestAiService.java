package com.quant.alpharsix.ai.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiTaskType;
import com.quant.alpharsix.ai.config.LangChain4jModelFactory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * LangChain4j Structured Output service + deterministic fallback analyzer
 * for MT5 EA backtest archive diagnosis and multi-version A/B comparison.
 */
public final class Mt5BacktestAiService {
    private static final Logger log = LoggerFactory.getLogger(Mt5BacktestAiService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final String PROMPT_VERSION = "mt5-bt-review-v1.0";
    private static final long MIN_BACKTEST_AI_TIMEOUT_MS = 45_000L;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ParameterSuggestion(
            String paramName,
            String currentValue,
            String suggestedValue,
            String suggestedOptRange,
            String priority,
            String expectedImpact,
            String rationaleCn
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AlpharsixFilterSuggestion(
            String recommendedTimeframe,
            List<String> recommendedAllowedAlpharsixs,
            boolean enableHaltAutoPause,
            double recommendedDailyLossUsd,
            String rationaleCn
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StructuredBacktestReviewOutput(
            String overallGrade,
            String overfittingRisk,
            String liveReadiness,
            String executiveSummaryCn,
            List<String> strengths,
            List<String> weaknesses,
            List<ParameterSuggestion> parameterSuggestions,
            AlpharsixFilterSuggestion alpharsixFilterSuggestion,
            List<String> riskControlSuggestions,
            List<String> codeLogicSuggestions,
            String nextExperimentPlanCn
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StructuredBacktestCompareOutput(
            String winnerArchiveId,
            String verdictCn,
            String overfittingCheckCn,
            List<String> keyImprovements,
            List<String> keyRegressions,
            String nextStepRecommendationCn
    ) {}

    public record ReviewExecutionResult(
            String reviewId,
            String inputHash,
            String provider,
            String model,
            String modeUsed,
            long latencyMs,
            long createdAtUtcMs,
            boolean fromCache,
            String customFocus,
            StructuredBacktestReviewOutput review
    ) {}

    public record CompareExecutionResult(
            String inputHash,
            String provider,
            String model,
            String modeUsed,
            long latencyMs,
            long createdAtUtcMs,
            StructuredBacktestCompareOutput comparison
    ) {}

    public interface DeclarativeBacktestAgent {
        @SystemMessage("""
                你是一名拥有 15 年实战经验的外汇与贵金属 MetaTrader 5 (MQL5) 量化策略评审总监。
                请基于输入的量化诊断摘要（绩效指标、蒙特卡洛回撤、IS/Forward 衰减、多空/时段/尾部亏损切片、行情状态归因、当前 .set 参数与可选 .mq5 代码片段），输出严谨、可执行、数据驱动的中文评审报告。
                必须严格遵守以下纪律：
                1. 严禁编造输入中不存在的指标、交易数字或参数名；引用的参数名必须来自输入 .set 参数列表（或明确标注为“建议新增风控参数”）；
                2. overallGrade 仅限 A / B / C / D / F；overfittingRisk 仅限 LOW / MEDIUM / HIGH；liveReadiness 仅限 READY / NEEDS_TUNING / NOT_RECOMMENDED；
                3. parameterSuggestions 给出 2~5 条具体、可回填复跑的参数建议，priority 仅限 P0 / P1 / P2；
                4. alpharsixFilterSuggestion 结合行情状态归因给出推荐观察周期（M15/M30/H1/H4/D1）、推荐允许行情状态（从 HIGH_VOL_TREND, NORMAL_MOMENTUM, LOW_VOL_RANGE, HIGH_VOL_CHOP 中选，严禁包含 HALT）、是否开启 MICRO HALT 熔断与建议单策略日亏上限；
                5. riskControlSuggestions 与 codeLogicSuggestions 务必具体可执行，直击核心回撤源头。
                """)
        @UserMessage("请对以下 MT5 策略回测存档的量化诊断数据进行深度评审并给出修改建议：\n{{diagnosticDigest}}")
        StructuredBacktestReviewOutput reviewArchive(@V("diagnosticDigest") String diagnosticDigest);

        @SystemMessage("""
                你是外汇与贵金属 MT5 策略迭代评审专家。
                请对比多个版本的 MT5 回测存档（核心指标、回撤、前向验证表现、.set 参数差异），判断哪个版本具备更强的样本外稳健性，排查是否存在曲线拟合，并给出下一步迭代方向。
                严禁编造输入中不存在的数字。
                """)
        @UserMessage("请对比以下多个版本的 MT5 回测存档：\n{{compareDigest}}")
        StructuredBacktestCompareOutput compareArchives(@V("compareDigest") String compareDigest);
    }

    private Mt5BacktestAiService() {}

    public static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception ex) {
            return Integer.toHexString(input == null ? 0 : input.hashCode());
        }
    }

    /**
     * Executes AI diagnosis for a single archived MT5 backtest with optional model override
     * and automatic deterministic rule-based fallback.
     */
    public static ReviewExecutionResult analyzeArchive(
            String diagnosticDigestJson,
            String customFocus,
            String requestedModelId,
            AiAdvisorConfig aiConfig
    ) {
        long startNs = System.nanoTime();
        long nowMs = System.currentTimeMillis();
        String focus = customFocus == null ? "" : customFocus.trim();
        AiAdvisorConfig cfg = aiConfig != null ? aiConfig : AiAdvisorConfig.defaults();

        AiAdvisorConfig.ModelProfile primaryProfile = resolveRequestedOrRoutedProfile(cfg, requestedModelId);
        String resolvedModelId = primaryProfile != null ? primaryProfile.getId() : "deterministic-rule";
        String inputHash = sha256(PROMPT_VERSION + "|" + resolvedModelId + "|" + focus + "|" + diagnosticDigestJson);
        String reviewId = "rev_" + inputHash.substring(0, 12) + "_" + (nowMs % 100_000L);

        String promptText = diagnosticDigestJson
                + (focus.isEmpty() ? "" : "\n\n【用户特别关注的诊断方向】\n" + focus);

        boolean canTryLive = "live".equalsIgnoreCase(cfg.getMode()) && primaryProfile != null;
        if (canTryLive) {
            Optional<ReviewExecutionResult> liveRes = tryLiveReview(
                    cfg, primaryProfile, promptText, reviewId, inputHash, focus, startNs, nowMs
            );
            if (liveRes.isPresent()) {
                return liveRes.get();
            }
            // Try fallback model profile if configured
            Optional<AiAdvisorConfig.ModelProfile> fallbackProfile = cfg.resolveFallbackModel(primaryProfile.getId());
            if (fallbackProfile.isPresent()) {
                Optional<ReviewExecutionResult> fbRes = tryLiveReview(
                        cfg, fallbackProfile.get(), promptText, reviewId, inputHash, focus, startNs, nowMs
                );
                if (fbRes.isPresent()) {
                    return fbRes.get();
                }
            }
        }

        // Deterministic quantitative rule-based analyzer (zero external dependency, CI/mock-safe)
        StructuredBacktestReviewOutput deterministic = buildDeterministicReview(diagnosticDigestJson, focus);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        String modeLabel = "live".equalsIgnoreCase(cfg.getMode()) ? "fallback-rule" : "mock-rule";
        return new ReviewExecutionResult(
                reviewId,
                inputHash,
                "quant-diagnostic-engine",
                "deterministic-mt5-auditor-v1",
                modeLabel,
                latencyMs,
                nowMs,
                false,
                focus,
                deterministic
        );
    }

    /**
     * Executes AI A/B comparison across 2..4 archived backtests.
     */
    public static CompareExecutionResult compareArchives(
            String compareDigestJson,
            String requestedModelId,
            AiAdvisorConfig aiConfig
    ) {
        long startNs = System.nanoTime();
        long nowMs = System.currentTimeMillis();
        AiAdvisorConfig cfg = aiConfig != null ? aiConfig : AiAdvisorConfig.defaults();
        AiAdvisorConfig.ModelProfile primaryProfile = resolveRequestedOrRoutedProfile(cfg, requestedModelId);
        String resolvedModelId = primaryProfile != null ? primaryProfile.getId() : "deterministic-rule";
        String inputHash = sha256(PROMPT_VERSION + "|compare|" + resolvedModelId + "|" + compareDigestJson);

        if ("live".equalsIgnoreCase(cfg.getMode()) && primaryProfile != null) {
            Optional<CompareExecutionResult> liveRes = tryLiveCompare(cfg, primaryProfile, compareDigestJson, inputHash, startNs, nowMs);
            if (liveRes.isPresent()) {
                return liveRes.get();
            }
            Optional<AiAdvisorConfig.ModelProfile> fallbackProfile = cfg.resolveFallbackModel(primaryProfile.getId());
            if (fallbackProfile.isPresent()) {
                Optional<CompareExecutionResult> fbRes = tryLiveCompare(cfg, fallbackProfile.get(), compareDigestJson, inputHash, startNs, nowMs);
                if (fbRes.isPresent()) {
                    return fbRes.get();
                }
            }
        }

        StructuredBacktestCompareOutput fallback = buildDeterministicCompare(compareDigestJson);
        long latencyMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        String modeLabel = "live".equalsIgnoreCase(cfg.getMode()) ? "fallback-rule" : "mock-rule";
        return new CompareExecutionResult(
                inputHash,
                "quant-diagnostic-engine",
                "deterministic-mt5-auditor-v1",
                modeLabel,
                latencyMs,
                nowMs,
                fallback
        );
    }

    private static AiAdvisorConfig.ModelProfile resolveRequestedOrRoutedProfile(AiAdvisorConfig cfg, String requestedModelId) {
        if (requestedModelId != null && !requestedModelId.isBlank()) {
            Optional<AiAdvisorConfig.ModelProfile> explicit = cfg.findModel(requestedModelId).filter(AiAdvisorConfig.ModelProfile::isEnabled);
            if (explicit.isPresent()) {
                return explicit.get();
            }
        }
        return cfg.resolveModelForTask(AiTaskType.MT5_BACKTEST_REVIEW).orElse(null);
    }

    private static Optional<ReviewExecutionResult> tryLiveReview(
            AiAdvisorConfig cfg,
            AiAdvisorConfig.ModelProfile profile,
            String promptText,
            String reviewId,
            String inputHash,
            String focus,
            long startNs,
            long nowMs
    ) {
        long timeoutMs = Math.max(MIN_BACKTEST_AI_TIMEOUT_MS, profile.effectiveTimeoutMs(cfg.getTimeoutMs()));
        Optional<ChatModel> chatOpt = LangChain4jModelFactory.createChatModelForProfile(cfg, profile, timeoutMs);
        if (chatOpt.isEmpty()) {
            return Optional.empty();
        }
        try {
            DeclarativeBacktestAgent agent = AiServices.create(DeclarativeBacktestAgent.class, chatOpt.get());
            StructuredBacktestReviewOutput out = normalizeReviewOutput(agent.reviewArchive(promptText));
            long latencyMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            return Optional.of(new ReviewExecutionResult(
                    reviewId,
                    inputHash,
                    profile.getVendor(),
                    profile.getModelName(),
                    "live",
                    latencyMs,
                    nowMs,
                    false,
                    focus,
                    out
            ));
        } catch (Exception ex) {
            log.warn("Live AI review failed on profile [{}]: {}; will try fallback", profile.getId(), ex.getMessage());
            return Optional.empty();
        }
    }

    private static Optional<CompareExecutionResult> tryLiveCompare(
            AiAdvisorConfig cfg,
            AiAdvisorConfig.ModelProfile profile,
            String compareDigestJson,
            String inputHash,
            long startNs,
            long nowMs
    ) {
        long timeoutMs = Math.max(MIN_BACKTEST_AI_TIMEOUT_MS, profile.effectiveTimeoutMs(cfg.getTimeoutMs()));
        Optional<ChatModel> chatOpt = LangChain4jModelFactory.createChatModelForProfile(cfg, profile, timeoutMs);
        if (chatOpt.isEmpty()) {
            return Optional.empty();
        }
        try {
            DeclarativeBacktestAgent agent = AiServices.create(DeclarativeBacktestAgent.class, chatOpt.get());
            StructuredBacktestCompareOutput raw = agent.compareArchives(compareDigestJson);
            StructuredBacktestCompareOutput normalized = new StructuredBacktestCompareOutput(
                    nonBlank(raw != null ? raw.winnerArchiveId() : null, ""),
                    nonBlank(raw != null ? raw.verdictCn() : null, "已完成多版本回测对比分析。"),
                    nonBlank(raw != null ? raw.overfittingCheckCn() : null, "建议结合前向验证段继续确认样本外稳定性。"),
                    safeList(raw != null ? raw.keyImprovements() : null),
                    safeList(raw != null ? raw.keyRegressions() : null),
                    nonBlank(raw != null ? raw.nextStepRecommendationCn() : null, "固定获胜版本核心参数并进行更长周期前向盲测。")
            );
            long latencyMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            return Optional.of(new CompareExecutionResult(
                    inputHash,
                    profile.getVendor(),
                    profile.getModelName(),
                    "live",
                    latencyMs,
                    nowMs,
                    normalized
            ));
        } catch (Exception ex) {
            log.warn("Live AI compare failed on profile [{}]: {}", profile.getId(), ex.getMessage());
            return Optional.empty();
        }
    }

    private static StructuredBacktestReviewOutput normalizeReviewOutput(StructuredBacktestReviewOutput raw) {
        if (raw == null) {
            return buildDeterministicReview("{}", "");
        }
        String grade = nonBlank(raw.overallGrade(), "C").toUpperCase(Locale.ROOT);
        if (!List.of("A", "B", "C", "D", "F").contains(grade)) grade = "C";

        String overfit = nonBlank(raw.overfittingRisk(), "MEDIUM").toUpperCase(Locale.ROOT);
        if (!List.of("LOW", "MEDIUM", "HIGH").contains(overfit)) overfit = "MEDIUM";

        String readiness = nonBlank(raw.liveReadiness(), "NEEDS_TUNING").toUpperCase(Locale.ROOT);
        if (!List.of("READY", "NEEDS_TUNING", "NOT_RECOMMENDED").contains(readiness)) readiness = "NEEDS_TUNING";

        AlpharsixFilterSuggestion rfs = raw.alpharsixFilterSuggestion();
        if (rfs == null) {
            rfs = new AlpharsixFilterSuggestion("H1", List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM"), true, 200.0,
                    "默认启用 MICRO HALT 熔断保护并过滤极端洗盘噪音。");
        } else {
            List<String> cleanAlpharsixs = safeList(rfs.recommendedAllowedAlpharsixs()).stream()
                    .map(s -> s.trim().toUpperCase(Locale.ROOT))
                    .filter(s -> List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM", "LOW_VOL_RANGE", "HIGH_VOL_CHOP").contains(s))
                    .distinct()
                    .toList();
            if (cleanAlpharsixs.isEmpty()) {
                cleanAlpharsixs = List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM");
            }
            rfs = new AlpharsixFilterSuggestion(
                    nonBlank(rfs.recommendedTimeframe(), "H1"),
                    cleanAlpharsixs,
                    true, // Guardrail: always recommend keeping HALT protection enabled
                    Math.max(0.0, rfs.recommendedDailyLossUsd()),
                    nonBlank(rfs.rationaleCn(), "结合行情状态归因启用护盾门控。")
            );
        }

        return new StructuredBacktestReviewOutput(
                grade,
                overfit,
                readiness,
                nonBlank(raw.executiveSummaryCn(), "已完成 MT5 回测诊断。"),
                safeList(raw.strengths()),
                safeList(raw.weaknesses()),
                raw.parameterSuggestions() == null ? List.of() : raw.parameterSuggestions(),
                rfs,
                safeList(raw.riskControlSuggestions()),
                safeList(raw.codeLogicSuggestions()),
                nonBlank(raw.nextExperimentPlanCn(), "建议在独立前向区间验证 P0 参数修改后的净值回撤与恢复因子变化。")
        );
    }

    /**
     * Quantitative rule-based fallback auditor that inspects real metrics, trade pathology,
     * alpharsix attribution, and .set parameters to generate grounded actionable advice.
     */
    static StructuredBacktestReviewOutput buildDeterministicReview(String digestJson, String customFocus) {
        JsonNode root;
        try {
            root = MAPPER.readTree(digestJson == null || digestJson.isBlank() ? "{}" : digestJson);
        } catch (Exception ex) {
            root = MAPPER.createObjectNode();
        }

        JsonNode m = root.path("metrics");
        JsonNode diag = root.path("diagnostics");
        JsonNode params = root.path("parameters");
        JsonNode alpharsixAttr = root.path("alpharsixAttribution");

        String eaName = root.path("eaName").asText("EA 策略");
        String symbol = root.path("symbol").asText("XAUUSD");
        String timeframe = root.path("timeframe").asText("H1");
        double deposit = m.path("initialDeposit").asDouble(10000.0);
        double netProfit = m.path("netProfit").asDouble(0.0);
        double pf = m.path("profitFactor").asDouble(0.0);
        double maxDdPct = m.path("maxEquityDrawdownPct").asDouble(m.path("maxBalanceDrawdownPct").asDouble(0.0));
        double sharpe = m.path("sharpeRatio").asDouble(0.0);
        double recovery = m.path("recoveryFactor").asDouble(0.0);
        int totalTrades = m.path("totalTrades").asInt(0);
        double winRatePct = m.path("winRatePct").asDouble(0.0);
        double payoffRatio = m.path("payoffRatio").asDouble(0.0);
        int maxConsecLosses = m.path("maxConsecutiveLosses").asInt(0);

        double mcDd95 = diag.path("monteCarloDd95Pct").asDouble(maxDdPct * 1.25);
        double tailLossShare = diag.path("top5LossSharePct").asDouble(0.0);
        double avgWinHoldMin = diag.path("avgWinHoldMinutes").asDouble(0.0);
        double avgLossHoldMin = diag.path("avgLossHoldMinutes").asDouble(0.0);
        double longPf = diag.path("longProfitFactor").asDouble(pf);
        double shortPf = diag.path("shortProfitFactor").asDouble(pf);
        String worstSession = diag.path("worstSession").asText("");
        double worstSessionPnl = diag.path("worstSessionPnl").asDouble(0.0);
        boolean hasForward = root.path("hasForward").asBoolean(false);
        double forwardPf = root.path("forwardProfitFactor").asDouble(0.0);

        // 1. Score & Grade
        int score = 50;
        if (pf >= 1.6) score += 20;
        else if (pf >= 1.3) score += 12;
        else if (pf >= 1.05) score += 4;
        else score -= 20;

        if (maxDdPct <= 10.0) score += 15;
        else if (maxDdPct <= 20.0) score += 6;
        else if (maxDdPct >= 30.0) score -= 18;

        if (sharpe >= 1.5) score += 10;
        else if (sharpe < 0.5) score -= 8;

        if (totalTrades >= 100) score += 8;
        else if (totalTrades < 30) score -= 15;

        if (tailLossShare > 45.0) score -= 10;
        if (hasForward && forwardPf > 0 && pf > 0 && forwardPf < pf * 0.65) score -= 12;

        String grade = score >= 82 ? "A" : (score >= 68 ? "B" : (score >= 52 ? "C" : (score >= 38 ? "D" : "F")));
        String overfitRisk = (!hasForward && totalTrades < 80) || (hasForward && pf > 0 && forwardPf < pf * 0.65)
                ? "HIGH"
                : ((totalTrades < 120 || tailLossShare > 40.0) ? "MEDIUM" : "LOW");
        String liveReadiness = ("A".equals(grade) || "B".equals(grade)) && !"HIGH".equals(overfitRisk) && maxDdPct <= 20.0
                ? "READY"
                : (("F".equals(grade) || pf < 1.0 || maxDdPct > 35.0) ? "NOT_RECOMMENDED" : "NEEDS_TUNING");

        // 2. Strengths & Weaknesses
        List<String> strengths = new ArrayList<>();
        List<String> weaknesses = new ArrayList<>();

        if (pf >= 1.35) {
            strengths.add(String.format(Locale.ROOT, "整体盈利因子 PF=%.2f、净利润 %.2f，策略具备正向统计期望。", pf, netProfit));
        }
        if (recovery >= 2.0) {
            strengths.add(String.format(Locale.ROOT, "恢复因子达到 %.2f，回撤后资金曲线修复效率良好。", recovery));
        }
        if (sharpe >= 1.2) {
            strengths.add(String.format(Locale.ROOT, "夏普比率 %.2f，收益波动风险比处于健康区间。", sharpe));
        }
        if (totalTrades >= 100) {
            strengths.add(String.format(Locale.ROOT, "样本量充足（共 %d 笔交易），统计结论具备一定显著性。", totalTrades));
        }
        if (strengths.isEmpty()) {
            strengths.add(String.format(Locale.ROOT, "%s 在 %s/%s 已形成可复现的回测基线（总交易 %d 笔），适合以此为基准做受控迭代。", eaName, symbol, timeframe, totalTrades));
        }

        if (pf < 1.15) {
            weaknesses.add(String.format(Locale.ROOT, "盈利因子偏低（PF=%.2f），实盘叠加点差与滑点后极易被交易成本吞噬。", pf));
        }
        if (maxDdPct > 18.0 || mcDd95 > 25.0) {
            weaknesses.add(String.format(Locale.ROOT, "回撤风险偏高：历史最大净值回撤 %.1f%%，蒙特卡洛 95%% 分位潜在回撤达 %.1f%%。", maxDdPct, mcDd95));
        }
        if (totalTrades < 50) {
            weaknesses.add(String.format(Locale.ROOT, "交易样本量偏小（仅 %d 笔），参数结论易受偶然行情主导，存在较高过拟合风险。", totalTrades));
        }
        if (tailLossShare >= 38.0) {
            weaknesses.add(String.format(Locale.ROOT, "尾部单笔亏损高度集中：前 5 大亏损单占总毛损 %.1f%%，存在止损过宽或极端行情扛单隐患。", tailLossShare));
        }
        if (avgWinHoldMin > 0 && avgLossHoldMin > avgWinHoldMin * 1.8) {
            weaknesses.add(String.format(Locale.ROOT, "存在明显处置效应：亏损单平均持仓 %.0f 分钟显著长于盈利单（%.0f 分钟），赢单过早平仓而亏单死扛。", avgLossHoldMin, avgWinHoldMin));
        }
        if (longPf > 0 && shortPf > 0 && (Math.max(longPf, shortPf) / Math.max(0.05, Math.min(longPf, shortPf)) > 1.8)) {
            String weakerSide = longPf < shortPf ? "多头" : "空头";
            weaknesses.add(String.format(Locale.ROOT, "多空绩效严重失衡（多头 PF=%.2f vs 空头 PF=%.2f），%s方向拖累整体收益。", longPf, shortPf, weakerSide));
        }
        if (!worstSession.isBlank() && worstSessionPnl < 0) {
            weaknesses.add(String.format(Locale.ROOT, "%s 时段表现最弱（累计亏损 %.2f），建议排查该时段流动性与假突破噪音。", worstSession, worstSessionPnl));
        }
        if (!hasForward) {
            weaknesses.add("本次回测未开启 Forward 前向验证（样本外盲测），无法排除参数过度拟合。");
        }

        // 3. Parameter Suggestions derived from actual .set parameters
        List<ParameterSuggestion> paramSuggestions = new ArrayList<>();
        Map<String, String> paramMap = new LinkedHashMap<>();
        if (params.isArray()) {
            for (JsonNode p : params) {
                String k = p.path("name").asText("");
                String v = p.path("value").asText("");
                if (!k.isBlank()) paramMap.put(k, v);
            }
        }
        for (Map.Entry<String, String> entry : paramMap.entrySet()) {
            String name = entry.getKey();
            String val = entry.getValue();
            String lower = name.toLowerCase(Locale.ROOT);
            Double num = tryParseDouble(val);
            if (num == null) continue;

            if ((lower.contains("sl") || lower.contains("stoploss") || lower.contains("stop_loss")) && (tailLossShare >= 35.0 || maxDdPct > 15.0)) {
                double tighter = roundNice(num * 0.8);
                paramSuggestions.add(new ParameterSuggestion(
                        name, val, formatNum(tighter),
                        formatNum(roundNice(num * 0.65)) + " .. " + formatNum(num) + " (步长 " + formatNum(Math.max(1.0, roundNice(num * 0.05))) + ")",
                        "P0", "预计压缩尾部最大单笔亏损 15%~25%，降低净值回撤",
                        String.format(Locale.ROOT, "前 5 大亏损占总亏损 %.1f%% 且最大回撤 %.1f%%，建议收紧止损并做参数高原验证。", tailLossShare, maxDdPct)
                ));
            } else if ((lower.contains("tp") || lower.contains("takeprofit") || lower.contains("take_profit")) && payoffRatio > 0 && payoffRatio < 1.1) {
                double wider = roundNice(num * 1.25);
                paramSuggestions.add(new ParameterSuggestion(
                        name, val, formatNum(wider),
                        formatNum(num) + " .. " + formatNum(roundNice(num * 1.6)) + " (步长 " + formatNum(Math.max(1.0, roundNice(num * 0.1))) + ")",
                        "P1", "提升平均盈亏比至 1.2 以上，缓解高胜率依赖",
                        String.format(Locale.ROOT, "当前盈亏比仅 %.2f，建议适当放宽止盈目标或改用分段移盈让趋势利润奔跑。", payoffRatio)
                ));
            } else if ((lower.contains("lot") || lower.contains("risk")) && maxDdPct > 18.0 && num > 0) {
                double reduced = roundNice(num * 0.7);
                paramSuggestions.add(new ParameterSuggestion(
                        name, val, formatNum(reduced),
                        formatNum(roundNice(num * 0.5)) + " .. " + formatNum(num),
                        "P0", "将蒙特卡洛 95% 极端回撤控制在 15%~18% 安全线内",
                        String.format(Locale.ROOT, "当前历史回撤 %.1f%%（蒙特卡洛 95%% 分位 %.1f%%），需先降仓位/风险比例保住资金曲线。", maxDdPct, mcDd95)
                ));
            } else if ((lower.contains("spread") || lower.contains("maxspread")) && num > 0) {
                double tighterSpread = roundNice(num * 0.85);
                paramSuggestions.add(new ParameterSuggestion(
                        name, val, formatNum(tighterSpread),
                        formatNum(roundNice(num * 0.7)) + " .. " + formatNum(num),
                        "P2", "过滤展期与数据公布瞬间高点差滑点损耗",
                        "建议收紧最大允许点差门限，配合平台 MICRO HALT 自动护盾规避流动性枯竭时段。"
                ));
            }
            if (paramSuggestions.size() >= 4) break;
        }
        if (paramSuggestions.isEmpty()) {
            paramSuggestions.add(new ParameterSuggestion(
                    "InpMaxSpreadPoints (建议新增/校验)", "未配置", "35", "20 .. 50 (步长 5)",
                    "P1", "拦截盘口切换及新闻黑窗高点差成交",
                    "未在 .set 中检测到显式点差保护参数，建议增加最大点差与 ATR 波动过滤。"
            ));
            paramSuggestions.add(new ParameterSuggestion(
                    "InpRiskPercentPerTrade (建议新增/校验)", "固定手数", "0.5", "0.25 .. 1.0 (步长 0.25)",
                    "P0", "按净值与止损距离动态定仓，控制单笔最大回撤",
                    String.format(Locale.ROOT, "结合最大连亏 %d 笔与当前回撤 %.1f%%，建议改用固定风险百分比仓位模型。", maxConsecLosses, maxDdPct)
            ));
        }

        // 4. Alpharsix Filter Suggestion from alpharsixAttribution
        List<String> allowedAlpharsixs = new ArrayList<>();
        StringBuilder alpharsixRationale = new StringBuilder();
        if (alpharsixAttr.isObject() && alpharsixAttr.path("matchedTrades").asInt(0) > 0) {
            JsonNode byAlpharsix = alpharsixAttr.path("byAlpharsix");
            List<String> losers = new ArrayList<>();
            for (String r : List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM", "LOW_VOL_RANGE", "HIGH_VOL_CHOP")) {
                JsonNode cell = byAlpharsix.path(r);
                int cnt = cell.path("trades").asInt(0);
                double pnl = cell.path("netProfit").asDouble(0.0);
                if (cnt > 0 && pnl > 0) {
                    allowedAlpharsixs.add(r);
                } else if (cnt > 0 && pnl < 0) {
                    losers.add(String.format(Locale.ROOT, "%s(亏%.1f)", r, Math.abs(pnl)));
                }
            }
            if (!losers.isEmpty()) {
                alpharsixRationale.append("行情状态归因显示亏损主要来自 ").append(String.join("、", losers)).append("，建议在 /mt5-trading 开启 AUTO_ALPHARSIX 过滤并在 MICRO HALT 时强制只平不开。");
            }
        }
        if (allowedAlpharsixs.isEmpty()) {
            allowedAlpharsixs = List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM");
        }
        if (alpharsixRationale.isEmpty()) {
            alpharsixRationale.append("建议接入 AlpharsixSwitchClient.mqh 并在 /mt5-trading 开启 HALT 自动熔断与单策略日亏红线，屏蔽高波洗盘噪音。");
        }
        double suggestedDailyLoss = Math.max(50.0, Math.round((deposit * 0.025) / 10.0) * 10.0);
        String recTf = List.of("M15", "M30", "H1", "H4", "D1").contains(timeframe) ? timeframe : "H1";
        AlpharsixFilterSuggestion rfs = new AlpharsixFilterSuggestion(recTf, allowedAlpharsixs, true, suggestedDailyLoss, alpharsixRationale.toString());

        // 5. Risk control & code logic suggestions
        List<String> riskSuggestions = new ArrayList<>();
        riskSuggestions.add(String.format(Locale.ROOT, "设置单策略日内亏损熔断上限约 $%.0f（约初始资金 2.5%%），避免极端单日连亏（历史最大连亏 %d 笔）击穿净值。", suggestedDailyLoss, maxConsecLosses));
        if (!worstSession.isBlank() && worstSessionPnl < 0) {
            riskSuggestions.add(String.format(Locale.ROOT, "对 %s 时段增加交易时间窗过滤或减半手数，观察回撤是否显著下降。", worstSession));
        } else {
            riskSuggestions.add("在 UTC 21:45~22:30 纽约日切展期窗口暂停开新仓，防止点差瞬时扩大触发误止损。");
        }
        riskSuggestions.add("保持 MICRO HALT 硬熔断护盾开启，重大宏观数据（CPI/NFP/FOMC）前后黑窗期禁止新开仓。");

        List<String> codeSuggestions = new ArrayList<>();
        if (avgWinHoldMin > 0 && avgLossHoldMin > avgWinHoldMin * 1.5) {
            codeSuggestions.add("在 MQL5 出场逻辑中增加“时间止损”与“ATR 分段移盈（盈利达 1.0×ATR 推保本）”，消除赢单早平、亏单久扛。");
        } else {
            codeSuggestions.add("将固定点数止损/止盈改造为基于当前周期 ATR(14) 的自适应倍数，提升跨波动周期泛化能力。");
        }
        codeSuggestions.add("在 OnTick() 开仓入口引入 #include <AlpharsixSwitchClient.mqh> 的 AlpharsixCanOpenNewTrade(InpMagic) 双重门控，确保实盘与行情识别引擎联动。");
        if (longPf > 0 && shortPf > 0 && Math.abs(longPf - shortPf) > 0.5) {
            codeSuggestions.add("引入大周期趋势过滤器（如 H4 EMA55 斜率或平台 H4 行情方向），屏蔽逆大势方向的高失败率信号。");
        }

        String summary = String.format(Locale.ROOT,
                "%s (%s %s) 综合评级 %s（过拟合风险 %s，实盘就绪度 %s）：净利润 %.2f，PF=%.2f，最大净值回撤 %.1f%%，交易 %d 笔。%s",
                eaName, symbol, timeframe, grade, overfitRisk, liveReadiness, netProfit, pf, maxDdPct, totalTrades,
                customFocus.isBlank() ? "建议优先落地 P0 止损/仓位与行情状态过滤后再做前向盲测验证。" : "已结合你关注的「" + customFocus + "」方向输出定向优化建议。");

        String nextPlan = String.format(Locale.ROOT,
                "1) 采纳 P0/P1 参数建议生成新 .set；2) 在 %s %s 上开启 1/3 前向验证（ForwardMode）与基于真实报价建模复跑；3) 验收目标：样本外 Forward PF >= 1.25、最大净值回撤 <= 15%%、且前 5 大亏损占比 < 35%%。",
                symbol, timeframe);

        return new StructuredBacktestReviewOutput(
                grade, overfitRisk, liveReadiness, summary, strengths, weaknesses,
                paramSuggestions, rfs, riskSuggestions, codeSuggestions, nextPlan
        );
    }

    static StructuredBacktestCompareOutput buildDeterministicCompare(String compareDigestJson) {
        JsonNode root;
        try {
            root = MAPPER.readTree(compareDigestJson == null || compareDigestJson.isBlank() ? "{}" : compareDigestJson);
        } catch (Exception ex) {
            root = MAPPER.createObjectNode();
        }
        JsonNode items = root.path("archives");
        String winnerId = "";
        String winnerName = "";
        double bestScore = -1e9;
        List<String> improvements = new ArrayList<>();
        List<String> regressions = new ArrayList<>();

        if (items.isArray() && items.size() >= 2) {
            for (JsonNode it : items) {
                JsonNode m = it.path("metrics");
                double pf = m.path("profitFactor").asDouble(0.0);
                double dd = m.path("maxEquityDrawdownPct").asDouble(20.0);
                double sharpe = m.path("sharpeRatio").asDouble(0.0);
                double rf = m.path("recoveryFactor").asDouble(0.0);
                int trades = m.path("totalTrades").asInt(0);
                double sc = pf * 30.0 + sharpe * 15.0 + rf * 8.0 - dd * 1.8 + (trades >= 50 ? 10.0 : -15.0);
                if (sc > bestScore) {
                    bestScore = sc;
                    winnerId = it.path("archiveId").asText("");
                    winnerName = it.path("name").asText(winnerId);
                }
            }
            JsonNode base = items.get(0);
            JsonNode target = items.get(items.size() - 1);
            double pfDiff = target.path("metrics").path("profitFactor").asDouble(0) - base.path("metrics").path("profitFactor").asDouble(0);
            double ddDiff = target.path("metrics").path("maxEquityDrawdownPct").asDouble(0) - base.path("metrics").path("maxEquityDrawdownPct").asDouble(0);
            double netDiff = target.path("metrics").path("netProfit").asDouble(0) - base.path("metrics").path("netProfit").asDouble(0);
            if (pfDiff >= 0) improvements.add(String.format(Locale.ROOT, "盈利因子 PF 提升 %+.2f", pfDiff));
            else regressions.add(String.format(Locale.ROOT, "盈利因子 PF 下降 %.2f", pfDiff));
            if (ddDiff <= 0) improvements.add(String.format(Locale.ROOT, "最大净值回撤收窄 %.2f 个百分点", Math.abs(ddDiff)));
            else regressions.add(String.format(Locale.ROOT, "最大净值回撤扩大 +%.2f 个百分点", ddDiff));
            if (netDiff >= 0) improvements.add(String.format(Locale.ROOT, "净利润增加 %+.2f", netDiff));
            else regressions.add(String.format(Locale.ROOT, "净利润减少 %.2f", netDiff));
        }

        if (improvements.isEmpty()) improvements.add("新版本在风险调整后表现保持稳定。");
        if (regressions.isEmpty()) regressions.add("未检测到明显指标退化，仍需关注样本外前向一致性。");

        return new StructuredBacktestCompareOutput(
                winnerId,
                String.format(Locale.ROOT, "综合盈利因子、回撤控制、恢复因子与样本量，推荐优先采用「%s」(%s) 作为下一阶段基准版本。", winnerName, winnerId),
                "建议核查获胜版本在 Forward 样本外区间的 PF 衰减是否控制在 30% 以内，避免单段历史参数过拟合。",
                improvements,
                regressions,
                "锁定获胜版本参数，补跑跨品种（如 EURUSD / USDJPY）或更长周期前向验证，通过后再同步护盾配置至 /mt5-trading。"
        );
    }

    private static Double tryParseDouble(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static double roundNice(double v) {
        if (Math.abs(v) >= 100) return Math.round(v);
        if (Math.abs(v) >= 10) return Math.round(v * 10.0) / 10.0;
        return Math.round(v * 100.0) / 100.0;
    }

    private static String formatNum(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-6) {
            return String.valueOf((long) Math.rint(v));
        }
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String nonBlank(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s.trim();
    }

    private static List<String> safeList(List<String> list) {
        if (list == null) return List.of();
        return list.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
    }
}
