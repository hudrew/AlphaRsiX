package com.quant.alpharsix.backtest.report;

import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlpharsixEvent;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Exports sparse multi-timeframe alpharsix timeline CSV and optional feature_snapshots.csv.
 */
public final class TimelineCsvExporter {
    private TimelineCsvExporter() {}

    public static void writeTimeline(
            Path outputFile,
            List<AlpharsixEvent> events,
            BrokerTimeConverter timeConverter
    ) throws IOException {
        Files.createDirectories(outputFile.getParent());
        try (BufferedWriter w = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
            w.write("symbol,timeframe,utc_ts,server_ts,alpharsix,direction,strategy_bias,halt_active,reason");
            w.newLine();
            for (AlpharsixEvent ev : events) {
                String utcIso = Instant.ofEpochMilli(ev.utcTimestampMs()).toString();
                String serverTs = timeConverter.formatServerTimestamp(ev.utcTimestampMs());
                w.write(String.format(Locale.ROOT, "%s,%s,%s,%s,%s,%s,%s,%s,%s",
                        ev.symbol(),
                        ev.timeframe().name(),
                        utcIso,
                        serverTs,
                        ev.newAlpharsix().name(),
                        ev.direction().name(),
                        ev.strategyBias().name(),
                        ev.executionHaltActive(),
                        ev.reasonCode()));
                w.newLine();
            }
        }
    }

    public static void writeFeatureSnapshots(
            Path outputFile,
            SymbolBacktestPipeline.SymbolRunResult result
    ) throws IOException {
        Files.createDirectories(outputFile.getParent());
        try (BufferedWriter w = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
            w.write("symbol,timeframe,open_utc_ms,close_utc_ms,close,alpharsix,direction,confidence,atr_ratio,vol_pct,er,pos,adx,chop,extra,halt_active,reason");
            w.newLine();
            for (Timeframe tf : Timeframe.AGGREGATED_BAR_TIMEFRAMES) {
                List<SymbolBacktestPipeline.BarWithFeatures> list = result.barsByTf().get(tf);
                if (list == null) continue;
                for (SymbolBacktestPipeline.BarWithFeatures bf : list) {
                    w.write(String.format(Locale.ROOT,
                            "%s,%s,%d,%d,%.6f,%s,%s,%.4f,%.4f,%.4f,%.4f,%.4f,%s,%s,%.4f,%s,%s",
                            result.spec().symbol(), tf.name(),
                            bf.bar().openTimeUtcMs(), bf.bar().closeTimeUtcMs(), bf.bar().close(),
                            bf.alpharsix().name(), bf.direction().name(), bf.confidence(),
                            bf.atrRatio(), bf.volPercentile(), bf.efficiencyRatio(), bf.rangePosition(),
                            Double.isNaN(bf.adx()) ? "" : String.format(Locale.ROOT, "%.2f", bf.adx()),
                            Double.isNaN(bf.choppinessIndex()) ? "" : String.format(Locale.ROOT, "%.2f", bf.choppinessIndex()),
                            bf.extraScore(), bf.executionHaltActive(), bf.reasonCode()));
                    w.newLine();
                }
            }
        }
    }
}
