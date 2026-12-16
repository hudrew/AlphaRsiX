package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.backtest.loader.HistoricalBarCsvReader;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.util.CryptoHashUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Loads only registrar-declared, strictly-causal historical warmup bars from {@code <TRAIN_DIR>/warmup/<SYMBOL>_{H1,H4,D1}.csv}.
 * Rejects symlinks and any bar whose closeTimeUtcMs exceeds the partition start boundary.
 */
final class ResearchWarmupLoader {
    private static final List<Timeframe> WARMUP_TIMEFRAMES = List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1);

    private static final int MAX_WARMUP_BYTES = 4 * 1024 * 1024;

    private ResearchWarmupLoader() {}

    static int seedFromTrainPartition(
            Path trainDir,
            String symbol,
            ResearchPartition partition,
            Map<String, String> versions,
            Consumer<Bar> barConsumer
    ) throws IOException {
        if (partition.warmupSha256().isEmpty()) return 0;
        Path warmupDir = trainDir.resolve("warmup");
        if (!Files.isDirectory(warmupDir) || Files.isSymbolicLink(warmupDir)) {
            throw new IOException("Missing regular TRAIN warmup directory");
        }
        BrokerTimeConverter converter = MarketRuleRegistry.clockConverter(partition.clock());
        int seeded = 0;
        for (Timeframe tf : WARMUP_TIMEFRAMES) {
            String expected = partition.warmupSha256().get(tf.name());
            if (expected == null) continue;
            Path csv = warmupDir.resolve(symbol + "_" + tf.name() + ".csv");
            byte[] verified = verify(csv, expected);
            List<Bar> bars = HistoricalBarCsvReader.readVerifiedBytes(verified, symbol, tf, converter);
            if (bars.isEmpty()) throw new IllegalArgumentException("No valid warmup bars: " + csv.getFileName());
            versions.put("warmup/" + csv.getFileName(), expected);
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

    private static byte[] verify(Path csv, String expected) throws IOException {
        if (!Files.isRegularFile(csv, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing regular TRAIN warmup CSV: " + csv.getFileName());
        }
        try (var input = Files.newInputStream(csv, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_WARMUP_BYTES + 1);
            if (bytes.length == 0 || bytes.length > MAX_WARMUP_BYTES) {
                throw new IOException("Invalid TRAIN warmup CSV size: " + csv.getFileName());
            }
            if (!expected.equals(CryptoHashUtils.sha256Hex(bytes))) {
                throw new IllegalArgumentException("TRAIN warmup does not match signed digest: " + csv.getFileName());
            }
            return bytes;
        }
    }
}
