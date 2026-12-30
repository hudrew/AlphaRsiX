package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.service.Mt5BacktestAiService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * AI review cache/execution, parameter suggestion builder, and multi-archive A/B comparison
 * coordinator extracted from {@link Mt5BacktestService} (Architecture Refactoring Plan P1-B).
 */
final class Mt5BacktestReviewCoordinator {

    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.prettyJson();

    private final Mt5BacktestArchiveStore archiveStore;
    private final Object stateLock;
    private final Supplier<AiAdvisorConfig> aiConfigSupplier;
    private final BiConsumer<String, Map<String, Object>> broadcaster;

    Mt5BacktestReviewCoordinator(
            Mt5BacktestArchiveStore archiveStore,
            Object stateLock,
            Supplier<AiAdvisorConfig> aiConfigSupplier,
            BiConsumer<String, Map<String, Object>> broadcaster) {
        this.archiveStore = archiveStore;
        this.stateLock = stateLock;
        this.aiConfigSupplier = aiConfigSupplier;
        this.broadcaster = broadcaster;
    }

    Mt5BacktestAiService.ReviewExecutionResult runAiReview(
            String archiveId,
            String customFocus,
            String requestedModelId,
            boolean forceRefresh,
            AiAdvisorConfig aiConfig
    ) throws IOException {
        Mt5BacktestService.ArchiveSummary summary = archiveStore.requireArchive(archiveId);
        Path dir = archiveStore.archiveDir(archiveId);
        Map<String, Object> meta = Mt5BacktestArchiveStore.readJsonMap(dir.resolve("meta.json"));
        @SuppressWarnings("unchecked")
        Map<String, Object> diagnostics = (Map<String, Object>) meta.getOrDefault("diagnostics", Map.of());
        @SuppressWarnings("unchecked")
        Map<String, Object> alpharsixAttr = (Map<String, Object>) meta.getOrDefault("alpharsixAttribution", Map.of());
        List<Mt5BacktestReportParser.SetParamItem> params = JSON.convertValue(
                meta.getOrDefault("parameters", List.of()), new TypeReference<>() {}
        );
        String eaSnippet = Files.exists(dir.resolve("ea_snippet.mq5"))
                ? Files.readString(dir.resolve("ea_snippet.mq5"), StandardCharsets.UTF_8) : "";

        Map<String, Object> parentDiff = null;
        if (summary.parentArchiveId != null && !summary.parentArchiveId.isBlank()) {
            Mt5BacktestService.ArchiveSummary parent = archiveStore.getNullable(summary.parentArchiveId);
            if (parent != null) {
                parentDiff = new LinkedHashMap<>();
                parentDiff.put("parentArchiveId", parent.archiveId);
                parentDiff.put("parentName", parent.name);
                parentDiff.put("netProfitDelta", Mt5BacktestService.round2(summary.metrics.netProfit() - parent.metrics.netProfit()));
                parentDiff.put("pfDelta", Mt5BacktestService.round2(summary.metrics.profitFactor() - parent.metrics.profitFactor()));
                parentDiff.put("maxDdPctDelta", Mt5BacktestService.round2(summary.metrics.maxEquityDrawdownPct() - parent.metrics.maxEquityDrawdownPct()));
            }
        }

        String digestJson = Mt5BacktestDiagnosticExtractor.buildAiDigestJson(
                summary.archiveId, summary.name, summary.eaName, summary.symbol, summary.timeframe,
                summary.periodRange, summary.hasForward, summary.forwardNetProfit, summary.forwardProfitFactor,
                summary.metrics, diagnostics, alpharsixAttr, params, eaSnippet, parentDiff
        );

        AiAdvisorConfig cfg = aiConfig != null ? aiConfig : aiConfigSupplier.get();
        List<Mt5BacktestAiService.ReviewExecutionResult> history = new ArrayList<>(
                Mt5BacktestArchiveStore.readJsonList(dir.resolve("ai_reviews.json"), new TypeReference<>() {})
        );

        String focusNorm = customFocus == null ? "" : customFocus.trim();
        String expectedHash = Mt5BacktestAiService.sha256(
                Mt5BacktestAiService.PROMPT_VERSION + "|"
                        + resolveModelIdForCache(cfg, requestedModelId) + "|"
                        + focusNorm + "|" + digestJson
        );
        if (!forceRefresh) {
            for (Mt5BacktestAiService.ReviewExecutionResult prev : history) {
                if (expectedHash.equals(prev.inputHash())) {
                    return new Mt5BacktestAiService.ReviewExecutionResult(
                            prev.reviewId(), prev.inputHash(), prev.provider(), prev.model(),
                            prev.modeUsed(), prev.latencyMs(), prev.createdAtUtcMs(),
                            true, prev.customFocus(), prev.review()
                    );
                }
            }
        }

        Mt5BacktestAiService.ReviewExecutionResult fresh = Mt5BacktestAiService.analyzeArchive(
                digestJson, focusNorm, requestedModelId, cfg
        );

        history.add(0, fresh);
        if (history.size() > 15) {
            history = new ArrayList<>(history.subList(0, 15));
        }
        Mt5BacktestArchiveStore.writeJsonAtomic(dir.resolve("ai_reviews.json"), history);

        synchronized (stateLock) {
            summary.aiReviewCount = history.size();
            summary.latestAiGrade = fresh.review().overallGrade();
            summary.latestAiOverfittingRisk = fresh.review().overfittingRisk();
            summary.latestAiLiveReadiness = fresh.review().liveReadiness();
            summary.latestAiSummary = fresh.review().executiveSummaryCn();
            archiveStore.syncSummaryIntoMetaFile(summary);
            archiveStore.persistArchiveIndexLocked();
        }

        broadcaster.accept("MT5_BT_AI_DONE", Map.of(
                "archiveId", archiveId,
                "grade", summary.latestAiGrade,
                "liveReadiness", summary.latestAiLiveReadiness
        ));
        return fresh;
    }

    Map<String, Object> applyAiParamSuggestions(String archiveId, List<String> selectedParamNames) throws IOException {
        Mt5BacktestService.ArchiveSummary summary = archiveStore.requireArchive(archiveId);
        Path dir = archiveStore.archiveDir(archiveId);
        Map<String, Object> meta = Mt5BacktestArchiveStore.readJsonMap(dir.resolve("meta.json"));
        List<Mt5BacktestReportParser.SetParamItem> origParams = JSON.convertValue(
                meta.getOrDefault("parameters", List.of()), new TypeReference<>() {}
        );
        List<Mt5BacktestAiService.ReviewExecutionResult> reviews = Mt5BacktestArchiveStore.readJsonList(
                dir.resolve("ai_reviews.json"), new TypeReference<>() {}
        );
        if (reviews.isEmpty() || reviews.get(0).review() == null) {
            throw new IllegalArgumentException("该存档尚未生成 AI 诊断建议");
        }
        Set<String> filter = selectedParamNames == null || selectedParamNames.isEmpty()
                ? null : new LinkedHashSet<>(selectedParamNames);

        Map<String, Mt5BacktestReportParser.SetParamItem> merged = new LinkedHashMap<>();
        for (Mt5BacktestReportParser.SetParamItem p : origParams) {
            merged.put(p.name(), p);
        }
        List<Map<String, Object>> appliedChanges = new ArrayList<>();
        for (Mt5BacktestAiService.ParameterSuggestion s : reviews.get(0).review().parameterSuggestions()) {
            if (s == null || s.paramName() == null || s.paramName().isBlank()) continue;
            if (filter != null && !filter.contains(s.paramName())) continue;
            String cleanName = s.paramName().replaceAll("\\s*\\(.*?\\)\\s*$", "").trim();
            if (cleanName.isEmpty()) continue;
            Mt5BacktestReportParser.SetParamItem prev = merged.get(cleanName);
            Mt5BacktestReportParser.SetParamItem updated = new Mt5BacktestReportParser.SetParamItem(
                    cleanName,
                    s.suggestedValue(),
                    prev != null ? prev.start() : "",
                    prev != null ? prev.step() : "",
                    prev != null ? prev.stop() : "",
                    prev != null && prev.optimize()
            );
            merged.put(cleanName, updated);
            appliedChanges.add(Map.of(
                    "paramName", cleanName,
                    "oldValue", prev != null ? prev.value() : "(新增)",
                    "newValue", s.suggestedValue()
            ));
        }

        List<Mt5BacktestReportParser.SetParamItem> finalList = new ArrayList<>(merged.values());
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("archiveId", archiveId);
        res.put("eaName", summary.eaName);
        res.put("symbol", summary.symbol);
        res.put("timeframe", summary.timeframe);
        res.put("appliedChanges", appliedChanges);
        res.put("parameters", finalList);
        res.put("setContent", Mt5BacktestReportParser.serializeSetContent(finalList));
        return res;
    }

    Map<String, Object> compareArchives(List<String> archiveIds) throws IOException {
        if (archiveIds == null || archiveIds.size() < 2) {
            throw new IllegalArgumentException("请至少选择 2 份存档进行对比");
        }
        List<String> ids = archiveIds.stream().filter(Objects::nonNull).distinct().limit(4).toList();
        List<Map<String, Object>> archiveCards = new ArrayList<>();
        List<Map<String, Object>> normalizedCurves = new ArrayList<>();
        Map<String, Map<String, String>> paramMatrix = new LinkedHashMap<>();

        for (String id : ids) {
            Mt5BacktestService.ArchiveSummary s = archiveStore.requireArchive(id);
            Path dir = archiveStore.archiveDir(id);
            Map<String, Object> meta = Mt5BacktestArchiveStore.readJsonMap(dir.resolve("meta.json"));
            List<Mt5BacktestReportParser.SetParamItem> params = JSON.convertValue(
                    meta.getOrDefault("parameters", List.of()), new TypeReference<>() {}
            );
            List<Mt5BacktestReportParser.EquityPoint> curve = Mt5BacktestArchiveStore.readJsonList(
                    dir.resolve("equity_curve.json"), new TypeReference<>() {}
            );

            Map<String, Object> card = new LinkedHashMap<>();
            card.put("archiveId", s.archiveId);
            card.put("name", s.name);
            card.put("eaName", s.eaName);
            card.put("symbol", s.symbol);
            card.put("timeframe", s.timeframe);
            card.put("versionTag", s.versionTag);
            card.put("metrics", s.metrics);
            card.put("monteCarloDd95Pct", s.monteCarloDd95Pct);
            card.put("latestAiGrade", s.latestAiGrade);
            archiveCards.add(card);

            double baseDep = s.metrics.initialDeposit() > 0 ? s.metrics.initialDeposit() : 10000.0;
            List<Map<String, Object>> pts = new ArrayList<>();
            for (int i = 0; i < curve.size(); i++) {
                Mt5BacktestReportParser.EquityPoint p = curve.get(i);
                double pctIdx = curve.size() > 1 ? Mt5BacktestService.round2(i * 100.0 / (curve.size() - 1)) : 100.0;
                pts.add(Map.of(
                        "progressPct", pctIdx,
                        "normEquity", Mt5BacktestService.round2((p.equity() / baseDep) * 100.0),
                        "drawdownPct", p.drawdownPct()
                ));
            }
            normalizedCurves.add(Map.of("archiveId", s.archiveId, "name", s.name, "points", pts));

            for (Mt5BacktestReportParser.SetParamItem p : params) {
                paramMatrix.computeIfAbsent(p.name(), k -> new LinkedHashMap<>()).put(s.archiveId, p.value());
            }
        }

        List<Map<String, Object>> paramDiffs = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> e : paramMatrix.entrySet()) {
            Set<String> distinctVals = new LinkedHashSet<>();
            for (String id : ids) {
                distinctVals.add(e.getValue().getOrDefault(id, "--"));
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("paramName", e.getKey());
            row.put("changed", distinctVals.size() > 1);
            row.put("values", e.getValue());
            paramDiffs.add(row);
        }
        paramDiffs.sort((a, b) -> Boolean.compare((Boolean) b.get("changed"), (Boolean) a.get("changed")));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("archives", archiveCards);
        out.put("curves", normalizedCurves);
        out.put("paramDiffs", paramDiffs);
        return out;
    }

    Mt5BacktestAiService.CompareExecutionResult runAiCompare(
            List<String> archiveIds,
            String requestedModelId,
            AiAdvisorConfig aiConfig
    ) throws IOException {
        Map<String, Object> comp = compareArchives(archiveIds);
        String digest = JSON.writeValueAsString(Map.of(
                "archives", comp.get("archives"),
                "paramDiffs", ((List<?>) comp.get("paramDiffs")).stream().limit(40).toList()
        ));
        return Mt5BacktestAiService.compareArchives(digest, requestedModelId, aiConfig != null ? aiConfig : aiConfigSupplier.get());
    }

    String formatAiReviewMarkdown(Mt5BacktestService.ArchiveSummary s, Mt5BacktestAiService.ReviewExecutionResult res) {
        Mt5BacktestAiService.StructuredBacktestReviewOutput r = res.review();
        StringBuilder md = new StringBuilder();
        md.append("# MT5 回测 AI 诊断报告 — ").append(s.name).append("\n\n");
        md.append("- **存档 ID**: `").append(s.archiveId).append("`\n");
        md.append("- **EA / 品种 / 周期**: ").append(s.eaName).append(" / ").append(s.symbol).append(" / ").append(s.timeframe).append("\n");
        md.append("- **评级 / 过拟合风险 / 实盘就绪**: **").append(r.overallGrade()).append("** / ")
                .append(r.overfittingRisk()).append(" / ").append(r.liveReadiness()).append("\n");
        md.append("- **诊断模型**: ").append(res.provider()).append(" · ").append(res.model()).append(" (").append(res.modeUsed()).append(")\n\n");
        md.append("## 一、核心结论\n").append(r.executiveSummaryCn()).append("\n\n");
        md.append("## 二、优势与短板\n### 优势\n");
        for (String x : r.strengths()) md.append("- ").append(x).append("\n");
        md.append("\n### 核心短板\n");
        for (String x : r.weaknesses()) md.append("- ").append(x).append("\n");
        md.append("\n## 三、参数修改建议\n");
        md.append("| 优先级 | 参数名 | 当前值 | 建议值 | 优化区间 | 预期效果 | 理由 |\n|---|---|---|---|---|---|---|\n");
        for (Mt5BacktestAiService.ParameterSuggestion p : r.parameterSuggestions()) {
            md.append("| ").append(p.priority()).append(" | `").append(p.paramName()).append("` | ")
                    .append(p.currentValue()).append(" | **").append(p.suggestedValue()).append("** | ")
                    .append(p.suggestedOptRange()).append(" | ").append(p.expectedImpact()).append(" | ")
                    .append(p.rationaleCn()).append(" |\n");
        }
        if (r.alpharsixFilterSuggestion() != null) {
            var rf = r.alpharsixFilterSuggestion();
            md.append("\n## 四、行情护盾联动建议 (/mt5-trading)\n");
            md.append("- 观察周期: `").append(rf.recommendedTimeframe()).append("`\n");
            md.append("- 允许行情状态: `").append(String.join(", ", rf.recommendedAllowedAlpharsixs())).append("`\n");
            md.append("- MICRO HALT 自动暂停开新仓: `").append(rf.enableHaltAutoPause()).append("`\n");
            md.append("- 建议单策略日亏红线: `$").append(rf.recommendedDailyLossUsd()).append("`\n");
            md.append("- 说明: ").append(rf.rationaleCn()).append("\n");
        }
        md.append("\n## 五、风控与代码改造建议\n");
        for (String x : r.riskControlSuggestions()) md.append("- [风控] ").append(x).append("\n");
        for (String x : r.codeLogicSuggestions()) md.append("- [代码] ").append(x).append("\n");
        md.append("\n## 六、下一步验证计划\n").append(r.nextExperimentPlanCn()).append("\n");
        return md.toString();
    }

    private static String resolveModelIdForCache(AiAdvisorConfig cfg, String requestedModelId) {
        if (requestedModelId != null && !requestedModelId.isBlank()) {
            return requestedModelId.trim().toLowerCase(Locale.ROOT);
        }
        return cfg.resolveModelForTask(com.quant.alpharsix.ai.config.AiTaskType.MT5_BACKTEST_REVIEW)
                .map(AiAdvisorConfig.ModelProfile::getId)
                .orElse("deterministic-rule");
    }
}
