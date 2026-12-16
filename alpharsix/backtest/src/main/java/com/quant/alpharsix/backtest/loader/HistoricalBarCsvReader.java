package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Reads optional historical closed bar CSV seeds (e.g. XAUUSD_H4.csv / XAUUSD_D1.csv)
 * for cold-start warmup strictly before the first tick.
 */
public final class HistoricalBarCsvReader {
    private HistoricalBarCsvReader() {}

    public static List<Bar> readBars(
            Path csvPath,
            String symbol,
            Timeframe timeframe,
            BrokerTimeConverter timeConverter
    ) throws IOException {
        if (csvPath == null || !Files.exists(csvPath)) return new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8)) {
            return parseBars(reader, symbol, timeframe, timeConverter);
        }
    }

    public static List<Bar> readVerifiedBytes(
            byte[] csv, String symbol, Timeframe timeframe, BrokerTimeConverter timeConverter
    ) throws IOException {
        try (var reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(csv),
                StandardCharsets.UTF_8.newDecoder()))) {
            return parseBars(reader, symbol, timeframe, timeConverter);
        }
    }

    private static List<Bar> parseBars(
            BufferedReader reader, String symbol, Timeframe timeframe, BrokerTimeConverter timeConverter
    ) throws IOException {
        List<Bar> bars = new ArrayList<>();
        String line;
        String delim = ",";
        boolean first = true;
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) continue;
            if (first) {
                first = false;
                if (line.contains("\t")) delim = "\t";
                else if (line.contains(";")) delim = ";";
                if (line.toUpperCase().contains("DATE") || line.toUpperCase().contains("OPEN")) {
                    continue;
                }
            }
            String[] c = line.split(delim, -1);
            if (c.length < 6) continue;
            try {
                LocalDateTime ldt;
                int idx;
                if (c[0].contains(" ")) {
                    String[] dt = c[0].trim().split("\\s+");
                    ldt = BrokerTimeConverter.parseBrokerDateTime(dt[0], dt[1]);
                    idx = 1;
                } else if (c.length >= 6 && c[1].contains(":")) {
                    ldt = BrokerTimeConverter.parseBrokerDateTime(c[0], c[1]);
                    idx = 2;
                } else {
                    ldt = BrokerTimeConverter.parseBrokerDateTime(c[0], "00:00:00");
                    idx = 1;
                }
                long openUtc = timeConverter.toUtcMillis(ldt);
                long closeUtc = openUtc + timeframe.durationMs();
                double open = Double.parseDouble(c[idx].trim());
                double high = Double.parseDouble(c[idx + 1].trim());
                double low = Double.parseDouble(c[idx + 2].trim());
                double close = Double.parseDouble(c[idx + 3].trim());
                long ticks = (idx + 4 < c.length && !c[idx + 4].isBlank())
                        ? (long) Double.parseDouble(c[idx + 4].trim()) : 100L;
                bars.add(new Bar("HIST_BAR_CSV", symbol, timeframe, openUtc, closeUtc, open, high, low, close, ticks, true));
            } catch (Exception ignored) {
                // skip malformed lines
            }
        }
        bars.sort(Comparator.comparingLong(Bar::openTimeUtcMs));
        return bars;
    }
}
