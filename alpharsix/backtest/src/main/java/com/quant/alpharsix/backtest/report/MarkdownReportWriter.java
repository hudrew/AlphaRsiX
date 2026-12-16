package com.quant.alpharsix.backtest.report;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.DataQualityStats;
import com.quant.alpharsix.common.model.EngineRunMeta;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;

/**
 * Writes detailed per-symbol multi-timeframe Markdown evaluation report (<SYMBOL>/evaluation_report.md).
 */
public final class MarkdownReportWriter {
    private MarkdownReportWriter() {}

    public static void writeSymbolReport(
            Path outputFile,
            EngineRunMeta runMeta,
            SymbolBacktestPipeline.SymbolRunResult result,
            String aiMode
    ) throws IOException {
        Files.createDirectories(outputFile.getParent());
        StringBuilder sb = new StringBuilder(4096);
        String sym = result.spec().symbol();
        DataQualityStats dq = result.dataQuality();

        sb.append("# ").append(sym).append(" 全周期行情识别与准确率评估报告\n\n");
        sb.append("- **Run ID**: `").append(runMeta.runId()).append("` | **Engine**: `v").append(runMeta.engineVersion())
                .append("` | **ConfigHash**: `").append(runMeta.configHash().substring(0, 12)).append("` | **AI Mode**: `").append(aiMode).append("`\n");
        sb.append("- **品种画像**: `").append(result.spec().assetClass()).append("` / `").append(result.spec().profile())
                .append("` | `pipSize=").append(result.spec().pipSize()).append("` | `maxSpread=").append(result.spec().maxAbsoluteSpreadPips()).append(" pips`\n\n");

        sb.append("- **实盘验收：未验证** — ").append(ProductionEvidenceGate.assess(runMeta, dq).reason()).append("\n\n");
        sb.append("## 1. 数据质量体检 (`DataQualityStats`)\n\n");
        sb.append("| 指标 | 数值 |\n| :--- | ---: |\n");
        sb.append(String.format(Locale.ROOT, "| 数据源 | `%s` |\n", dq.sourceId()));
        sb.append(String.format(Locale.ROOT, "| 读取总行数 / 有效 Tick | %,d / %,d |\n", dq.totalRowsRead(), dq.validTicksEmitted()));
        sb.append(String.format(Locale.ROOT, "| 单边沿用补齐 / 丢弃异常价 / 丢弃倒退时间戳 | %,d / %,d / %,d |\n",
                dq.forwardFilledSides(), dq.droppedInvalidPriceRows(), dq.droppedOutOfOrderRows()));
        sb.append(String.format(Locale.ROOT, "| 休市缺口 (>300s) / 推断 rawTickSize | %,d / %.6f |\n",
                dq.marketGapsDetected(), dq.inferredRawTickSize()));
        sb.append(String.format(Locale.ROOT, "| 点差 Min / Mean / Max (pips) | %.2f / %.2f / %.2f |\n",
                dq.minSpreadPips(), dq.meanSpreadPips(), dq.maxSpreadPips()));
        if (dq.firstTickUtcMs() > 0) {
            sb.append(String.format(Locale.ROOT, "| UTC 时间跨度 | `%s` ~ `%s` |\n",
                    Instant.ofEpochMilli(dq.firstTickUtcMs()), Instant.ofEpochMilli(dq.lastTickUtcMs())));
        }
        sb.append("\n");

        if (result.evaluationCutUtcMs() != null) {
            sb.append("- 统一 UTC 切分点：").append(Instant.ofEpochMilli(result.evaluationCutUtcMs()))
                    .append("；各周期在切点前后各留出一个评估窗口。\n\n");
        }
        sb.append("## 2. Out-of-Sample (样本外) 全 8 周期三维度评估总表\n\n");
        sb.append("| 周期 | 样本数 | TREND 形态 | TREND 方向 | CHOP Prec | Δ_TC (ATR) | p-value (n → n_eff) | 滞后(Mean) | 翻转率 | 常态净期望($) | 恶劣净期望($) | AI 融合净期望($) | 红线判定 |\n");
        sb.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: |\n");

        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            AcceptanceEvaluator.TimeframeEvalResult r = result.oosResults().get(tf);
            if (r == null) continue;
            String badge = r.diagnosticOnly() ? "DIAG" : (r.allGatesPassed() ? "PASS" : "FAIL");
            var sample = r.separation().returnInference();
            String direction = r.directionalTrendPredictions() == 0 ? "未验证" : String.format(Locale.ROOT,
                    "%.1f%% (%d/%d)", 100.0 * r.directionalTrendPrecision(),
                    r.directionalTrendHits(), r.directionalTrendPredictions());
            String significance = (sample.sufficient() ? String.format(Locale.ROOT, "%.4f",
                    r.separation().deltaTcPValue()) : "未验证")
                    + " (" + (sample.rawA() + sample.rawB()) + " → "
                    + (sample.effectiveA() + sample.effectiveB()) + ")";
            sb.append(String.format(Locale.ROOT,
                    "| **%s** | %d | %.1f%% | %s | %.1f%% | %+.3f | %s | %.2f | %.2f | %+.2f | %+.2f | %+.2f | **%s** |\n",
                    tf.name(),
                    r.sampleCount(),
                    r.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND) * 100.0,
                    direction,
                    r.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_CHOP) * 100.0,
                    r.separation().deltaTcAtr(),
                    significance,
                    r.trendEpisodes().meanLag(),
                    r.flipRate(),
                    r.quantSignalProbe().fixedNormal().netExpectancyUsd(),
                    r.quantSignalProbe().fixedStress().netExpectancyUsd(),
                    r.aiSignalProbe().fixedNormal().netExpectancyUsd(),
                    badge
            ));
        }

        sb.append("\n## 3. Quant-Only vs Quant+AI A/B 对比摘要\n\n");
        long vetoCount = result.aiAssessments().stream().filter(a -> a.vetoRecommended()).count();
        long cacheHits = result.aiAssessments().stream().filter(a -> a.fromCache()).count();
        sb.append(String.format(Locale.ROOT, "- AI 触发复核总次数: **%d**（灰区否决建议: **%d**，确定性缓存命中: **%d**）\n\n",
                result.aiAssessments().size(), vetoCount, cacheHits));

        sb.append("## 4. 分周期验收红线明细 (OOS)\n\n");
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            AcceptanceEvaluator.TimeframeEvalResult r = result.oosResults().get(tf);
            if (r == null) continue;
            sb.append("### ").append(tf.name()).append(r.diagnosticOnly() ? " (L3 宏观诊断)" : "").append("\n");
            for (AcceptanceEvaluator.GateCheck g : r.gates()) {
                sb.append(String.format("- [%s] **%s** — 实测 `%s` (标准: `%s`)\n",
                        g.passed() ? "PASS" : "FAIL", g.name(), g.actual(), g.threshold()));
            }
            sb.append("\n");
        }

        Files.writeString(outputFile, sb.toString(), StandardCharsets.UTF_8);
    }
}
