package com.quant.alpharsix.backtest.report;

import com.quant.alpharsix.common.model.DataQualityStats;
import com.quant.alpharsix.common.model.EngineRunMeta;

/** Report boundary: research metrics never constitute a production approval. */
public final class ProductionEvidenceGate {
    private ProductionEvidenceGate() {}

    public record Decision(boolean eligible, String code, String reason) {}

    public static Decision assess(EngineRunMeta run, DataQualityStats quality) {
        if ("SYNTHETIC_DEMO".equalsIgnoreCase(quality.sourceId())) {
            return new Decision(false, "SYNTHETIC_DEMO", "演示使用合成行情，仅供研究。");
        }
        if ("LIVE_POLL".equalsIgnoreCase(run.mode())) {
            return new Decision(false, "LIVE_POLL", "实时轮询批次可能从 M1 生成模拟 Tick，不是独立的实盘验收样本。");
        }
        // The MT5_CSV identifier describes a file format, not where its quotes came from.
        // A future audited import and holdout workflow must provide separate evidence before any pass is emitted.
        return new Decision(false, "TICK_PROVENANCE_UNVERIFIED",
                "文件格式不证明 Tick 来源；尚无经核验的真实报价、独立盲测和实盘验收记录。");
    }
}
