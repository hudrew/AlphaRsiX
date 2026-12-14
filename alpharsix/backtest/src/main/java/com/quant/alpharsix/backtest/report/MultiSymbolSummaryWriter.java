package com.quant.alpharsix.backtest.report;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.EngineRunMeta;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Writes cross-symbol summary report (multi_symbol_summary.md).
 */
public final class MultiSymbolSummaryWriter {
    private MultiSymbolSummaryWriter() {}

    public static void writeSummary(
            Path outputFile,
            EngineRunMeta runMeta,
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            String aiMode
    ) throws IOException {
        Files.createDirectories(outputFile.getParent());
        StringBuilder sb = new StringBuilder(2048);
        sb.append("# 多品种 × 全 8 周期行情识别离线评估汇总报告\n\n");
        sb.append("- **Run ID**: `").append(runMeta.runId()).append("` | **ConfigHash**: `")
                .append(runMeta.configHash().substring(0, 12)).append("` | **AI Mode**: `").append(aiMode).append("`\n\n");

        sb.append("> **实盘验收未验证**：下表仅为研究指标；不可作为实盘放行依据。\n\n");
        sb.append("| 品种 | 画像 | MICRO Δ_TC | MICRO Prec(T/C) | M15 Δ_TC | H1 Δ_TC | HALT 毒性捕获 | AI 复核数 | L1/L2 研究状态 |\n");
        sb.append("| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | :---: |\n");

        for (SymbolBacktestPipeline.SymbolRunResult res : results) {
            AcceptanceEvaluator.TimeframeEvalResult micro = res.oosResults().get(Timeframe.MICRO);
            AcceptanceEvaluator.TimeframeEvalResult m15 = res.oosResults().get(Timeframe.M15);
            AcceptanceEvaluator.TimeframeEvalResult h1 = res.oosResults().get(Timeframe.H1);

            boolean l12Pass = micro.allGatesPassed()
                    && res.oosResults().get(Timeframe.M5).allGatesPassed()
                    && res.oosResults().get(Timeframe.M15).allGatesPassed()
                    && res.oosResults().get(Timeframe.H1).allGatesPassed();

            sb.append(String.format(Locale.ROOT,
                    "| **%s** | `%s` | %+.3f | %.0f%%/%.0f%% | %+.3f | %+.3f | %s | %d | **%s** |\n",
                    res.spec().symbol(),
                    res.spec().profile().name(),
                    micro.separation().deltaTcAtr(),
                    micro.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND) * 100.0,
                    micro.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_CHOP) * 100.0,
                    m15.separation().deltaTcAtr(),
                    h1.separation().deltaTcAtr(),
                    micro.haltToxicity().totalToxicMoments() == 0 ? "N/A（无毒性样本）"
                            : String.format(Locale.ROOT, "%.0f%% (%.1f%%t, %d/%d)",
                                    micro.haltToxicity().toxicityCaptureRate() * 100.0,
                                    micro.haltToxicity().haltTimeShare() * 100.0,
                                    micro.haltToxicity().capturedToxicMoments(), micro.haltToxicity().totalToxicMoments()),
                    res.aiAssessments().size(),
                    l12Pass ? "PASS" : "REVIEW"
            ));
        }
        sb.append("\n详细分周期报告见各品种目录下 `<SYMBOL>/evaluation_report.md` 及交互式看板 `alpharsix-dashboard/index.html`。\n");
        Files.writeString(outputFile, sb.toString(), StandardCharsets.UTF_8);
    }
}
