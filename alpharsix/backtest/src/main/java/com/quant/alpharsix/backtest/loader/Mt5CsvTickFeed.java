package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.enums.SourceCategory;
import com.quant.alpharsix.common.model.DataQualityStats;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.common.spi.MarketDataFeed;
import com.quant.alpharsix.common.util.CryptoHashUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.function.Consumer;

/**
 * Streaming MT5 Tick CSV feed implementing MarketDataFeed SPI.
 * - Uses BufferedReader line-by-line (zero full-file heap loading)
 * - Handles tab / comma / semicolon delimited MT5 exports (<DATE> <TIME> <BID> <ASK> ...)
 * - Forward-fills blank BID/ASK from last valid quote
 * - Drops invalid prices (<=0, ask < bid) and backward timestamps
 * - Keeps rawTickSize strictly in DataQualityStats (never scales thresholds)
 */
public final class Mt5CsvTickFeed implements MarketDataFeed {
    private final String sourceId;
    private final Path csvPath;
    private final InstrumentSpec spec;
    private final BrokerTimeConverter timeConverter;
    private final int gapThresholdSec;
    private final boolean captureContentSha256;

    private DataQualityStats lastStats;
    private String contentSha256;

    public Mt5CsvTickFeed(
            Path csvPath,
            InstrumentSpec spec,
            BrokerTimeConverter timeConverter,
            int gapThresholdSec
    ) {
        this(csvPath, spec, timeConverter, gapThresholdSec, false);
    }

    public Mt5CsvTickFeed(Path csvPath, InstrumentSpec spec, BrokerTimeConverter timeConverter,
                          int gapThresholdSec, boolean captureContentSha256) {
        this("MT5_CSV", csvPath, spec, timeConverter, gapThresholdSec, captureContentSha256);
    }

    public Mt5CsvTickFeed(
            String sourceId,
            Path csvPath,
            InstrumentSpec spec,
            BrokerTimeConverter timeConverter,
            int gapThresholdSec
    ) {
        this(sourceId, csvPath, spec, timeConverter, gapThresholdSec, false);
    }

    private Mt5CsvTickFeed(String sourceId, Path csvPath, InstrumentSpec spec,
                           BrokerTimeConverter timeConverter, int gapThresholdSec, boolean captureContentSha256) {
        this.sourceId = sourceId;
        this.csvPath = csvPath;
        this.spec = spec;
        this.timeConverter = timeConverter;
        this.gapThresholdSec = gapThresholdSec;
        this.captureContentSha256 = captureContentSha256;
    }

    @Override
    public String sourceId() {
        return sourceId;
    }

    @Override
    public SourceCategory category() {
        return SourceCategory.OFFLINE_CSV;
    }

    @Override
    public void streamTicks(Consumer<NormalizedTick> consumer) {
        long totalRows = 0;
        long validTicks = 0;
        long forwardFilled = 0;
        long droppedInvalid = 0;
        long droppedOutOfOrder = 0;
        long sameMs = 0;
        long gaps = 0;

        double lastBid = Double.NaN;
        double lastAsk = Double.NaN;
        long lastTs = Long.MIN_VALUE;
        long firstTs = Long.MIN_VALUE;
        int maxDecimals = 0;

        double minSpreadPips = Double.POSITIVE_INFINITY;
        double maxSpreadPips = 0.0;
        double sumSpreadPips = 0.0;

        contentSha256 = null;
        MessageDigest digest = captureContentSha256 ? CryptoHashUtils.newSha256() : null;
        try (BufferedReader reader = openReader(digest)) {
            String line;
            boolean headerChecked = false;
            String delimiter = "\t";

            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                if (!headerChecked) {
                    headerChecked = true;
                    if (line.contains("\t")) delimiter = "\t";
                    else if (line.contains(",")) delimiter = ",";
                    else if (line.contains(";")) delimiter = ";";
                    if (line.toUpperCase().contains("DATE") || line.toUpperCase().contains("BID")) {
                        continue; // skip header
                    }
                }
                totalRows++;
                String[] cols = line.split(delimiter, -1);
                if (cols.length < 4) {
                    droppedInvalid++;
                    continue;
                }

                long utcMs;
                try {
                    LocalDateTime ldt;
                    if (cols[0].contains(" ")) {
                        // Combined datetime in col 0: "2026.01.05 14:30:01.123,bid,ask"
                        String[] dt = cols[0].trim().split("\\s+");
                        ldt = BrokerTimeConverter.parseBrokerDateTime(dt[0], dt[1]);
                        utcMs = timeConverter.toUtcMillis(ldt);
                        // shift column indices
                        String bidStr = cols[1].trim();
                        String askStr = cols[2].trim();
                        maxDecimals = Math.max(maxDecimals, Math.max(countDecimals(bidStr), countDecimals(askStr)));
                        double[] ba = resolveBidAsk(bidStr, askStr, lastBid, lastAsk);
                        if (ba == null) { droppedInvalid++; continue; }
                        if (bidStr.isEmpty() || askStr.isEmpty()) forwardFilled++;
                        double bid = ba[0];
                        double ask = ba[1];
                        if (bid <= 0.0 || ask <= 0.0 || ask < bid) { droppedInvalid++; continue; }
                        if (lastTs != Long.MIN_VALUE && utcMs < lastTs) { droppedOutOfOrder++; continue; }
                        if (lastTs != Long.MIN_VALUE) {
                            if (utcMs == lastTs) sameMs++;
                            if ((utcMs - lastTs) / 1000L > gapThresholdSec) gaps++;
                        } else {
                            firstTs = utcMs;
                        }
                        lastBid = bid;
                        lastAsk = ask;
                        lastTs = utcMs;
                        double rawTickSize = Math.pow(10.0, -Math.max(maxDecimals, 1));
                        NormalizedTick tick = NormalizedTick.of(sourceId, spec, utcMs, bid, ask, rawTickSize);
                        minSpreadPips = Math.min(minSpreadPips, tick.spreadPips());
                        maxSpreadPips = Math.max(maxSpreadPips, tick.spreadPips());
                        sumSpreadPips += tick.spreadPips();
                        validTicks++;
                        consumer.accept(tick);
                        continue;
                    } else {
                        ldt = BrokerTimeConverter.parseBrokerDateTime(cols[0], cols[1]);
                        utcMs = timeConverter.toUtcMillis(ldt);
                    }
                } catch (Exception e) {
                    droppedInvalid++;
                    continue;
                }

                String bidStr = cols[2].trim();
                String askStr = cols[3].trim();
                maxDecimals = Math.max(maxDecimals, Math.max(countDecimals(bidStr), countDecimals(askStr)));
                boolean usedFill = bidStr.isEmpty() || askStr.isEmpty();
                double[] ba = resolveBidAsk(bidStr, askStr, lastBid, lastAsk);
                if (ba == null) {
                    droppedInvalid++;
                    continue;
                }
                if (usedFill) {
                    forwardFilled++;
                }
                double bid = ba[0];
                double ask = ba[1];
                if (bid <= 0.0 || ask <= 0.0 || ask < bid) {
                    droppedInvalid++;
                    continue;
                }
                if (lastTs != Long.MIN_VALUE && utcMs < lastTs) {
                    droppedOutOfOrder++;
                    continue;
                }
                if (lastTs != Long.MIN_VALUE) {
                    if (utcMs == lastTs) sameMs++;
                    if ((utcMs - lastTs) / 1000L > gapThresholdSec) gaps++;
                } else {
                    firstTs = utcMs;
                }

                lastBid = bid;
                lastAsk = ask;
                lastTs = utcMs;
                double rawTickSize = Math.pow(10.0, -Math.max(maxDecimals, 1));
                NormalizedTick tick = NormalizedTick.of(sourceId, spec, utcMs, bid, ask, rawTickSize);
                minSpreadPips = Math.min(minSpreadPips, tick.spreadPips());
                maxSpreadPips = Math.max(maxSpreadPips, tick.spreadPips());
                sumSpreadPips += tick.spreadPips();
                validTicks++;
                consumer.accept(tick);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed streaming MT5 tick CSV: " + csvPath, e);
        }

        if (digest != null) {
            contentSha256 = HexFormat.of().formatHex(digest.digest());
        }
        double inferredTickSize = maxDecimals > 0 ? Math.pow(10.0, -maxDecimals) : spec.pipSize() * 0.1;
        this.lastStats = new DataQualityStats(
                sourceId,
                spec.symbol(),
                totalRows,
                validTicks,
                forwardFilled,
                droppedInvalid,
                droppedOutOfOrder,
                sameMs,
                gaps,
                inferredTickSize,
                firstTs == Long.MIN_VALUE ? 0L : firstTs,
                lastTs == Long.MIN_VALUE ? 0L : lastTs,
                validTicks == 0 ? 0.0 : minSpreadPips,
                maxSpreadPips,
                validTicks == 0 ? 0.0 : sumSpreadPips / validTicks
        );
    }

    private BufferedReader openReader(MessageDigest digest) throws IOException {
        if (digest == null) {
            return Files.newBufferedReader(csvPath, StandardCharsets.UTF_8);
        }
        return new BufferedReader(new InputStreamReader(
                new DigestInputStream(Files.newInputStream(csvPath), digest), StandardCharsets.UTF_8.newDecoder()));
    }

    public String contentSha256() {
        return contentSha256;
    }

    public DataQualityStats dataQualityStats() {
        return lastStats;
    }

    private static double[] resolveBidAsk(String bidStr, String askStr, double lastBid, double lastAsk) {
        try {
            double bid = bidStr.isEmpty() ? lastBid : Double.parseDouble(bidStr);
            double ask = askStr.isEmpty() ? lastAsk : Double.parseDouble(askStr);
            if (Double.isNaN(bid) || Double.isNaN(ask)) {
                return null;
            }
            return new double[]{bid, ask};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int countDecimals(String numStr) {
        int dot = numStr.indexOf('.');
        if (dot < 0 || dot == numStr.length() - 1) return 0;
        return numStr.length() - dot - 1;
    }
}
