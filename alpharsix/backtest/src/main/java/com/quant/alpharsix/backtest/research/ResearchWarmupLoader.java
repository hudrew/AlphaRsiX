package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.HistoricalBarCsvReader;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Loads optional strictly-causal historical warmup bars from {@code <TRAIN_DIR>/warmup/<SYMBOL>_{H1,H4,D1}.csv}.
 * Rejects symlinks and any bar whose closeTimeUtcMs exceeds the partition start boundary.
 */
final class ResearchWarmupLoader {
    private static final List<Timeframe> WARMUP_TIMEFRAMES = List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1);

    private ResearchWarmupLoader() {}

    static int seedFromTrainPartition(
            Path trainDir,
            String symbol,
            ResearchPartition partition,
            Map<String, String> versions,
            Consumer<Bar> barConsumer
    ) throws IOException {
        if (trainDir == null) {
            return 0;
        }
        Path warmupDir = trainDir.resolve("warmup");
        if (!Files.isDirectory(warmupDir) || Files.isSymbolicLink(warmupDir)) {
            return 0;
        }
        BrokerTimeConverter converter = MarketRuleRegistry.clockConverter(partition.clock());
        int seeded = 0;
        for (Timeframe tf : WARMUP_TIMEFRAMES) {
            Path csv = warmupDir.resolve(symbol + "_" + tf.name() + ".csv");
            if (!Files.exists(csv)) {
                continue;
            }
            if (Files.isSymbolicLink(csv) || !Files.isRegularFile(csv)) {
                throw new IllegalArgumentException("Invalid or symlink warmup bar file: " + csv.getFileName());
            }
            versions.put("warmup/" + csv.getFileName(), AlphaReplay.hash(csv));
            List<Bar> bars = HistoricalBarCsvReader.readBars(csv, symbol, tf, converter);
            for (Bar bar : bars) {
                if (bar.closeTimeUtcMs() > partition.startMs()) {
                    throw new IllegalArgumentException(
                            "Causal warmup violation for " + symbol + " " + tf.name()
                                    + ": bar close " + bar.closeTimeUtcMs()
                                    + " > partition start " + partition.startMs());
                }
                barConsumer.accept(bar);
                seeded++;
            }
        }
        return seeded;
    }
}
