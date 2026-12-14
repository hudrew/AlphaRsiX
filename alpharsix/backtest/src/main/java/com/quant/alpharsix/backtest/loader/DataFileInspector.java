package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Streaming Dry-Run CSV Data Quality Inspector (F6).
 * Scans Tick CSV or Historical Warmup Bar CSV via BufferedReader (never loads whole file into RAM),
 * reporting format detection, span, trading days, out-of-order rows, rawTickSize, spread quantiles,
 * Top-5 spread spikes, Top-5 market gaps (>300s), and DST/timezone sanity hints.
 */
public final class DataFileInspector {
    private static final DateTimeFormatter UTC_DAY_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    private static final int MAX_SPREAD_SAMPLES = 50_000;

    private DataFileInspector() {}

    public static Map<String, Object> inspectCsv(
            Path csvPath,
            String kind, // "tick" or "warmup"
            InstrumentSpec specOrNull,
            AlpharsixEngineConfig engineConfig
    ) throws IOException {
        if (csvPath == null || !Files.exists(csvPath)) {
            throw new IllegalArgumentException("数据文件不存在: " + csvPath);
        }

        double pipSize = specOrNull != null ? specOrNull.pipSize() : 0.0001;
        double maxSpreadPipsLimit = specOrNull != null ? specOrNull.maxAbsoluteSpreadPips() : 10.0;
        int gapThresholdSec = engineConfig != null ? engineConfig.getMarketGapResetSec() : 300;
        BrokerTimeConverter converter = new BrokerTimeConverter(
                engineConfig != null ? engineConfig.getBrokerTimeZoneMode() : com.quant.alpharsix.common.enums.BrokerTimeZoneMode.US_DST_EET,
                engineConfig != null ? engineConfig.getBrokerFixedOffsetHours() : 2,
                engineConfig != null ? engineConfig.getBrokerCustomZoneId() : "Europe/Helsinki"
        );

        long totalLines = 0;
        long validRows = 0;
        long malformedRows = 0;
        long outOfOrderRows = 0;
        long negativeSpreadRows = 0;
        long firstTs = Long.MAX_VALUE;
        long lastTs = Long.MIN_VALUE;
        long prevTs = Long.MIN_VALUE;
        double minPriceDiff = Double.MAX_VALUE;
        double prevMid = Double.NaN;
        double minSpread = Double.MAX_VALUE;
        double maxSpread = 0.0;

        Set<String> utcDays = new HashSet<>();
        double[] spreadSamples = new double[MAX_SPREAD_SAMPLES];
        int spreadSampleCount = 0;

        List<Map<String, Object>> topSpreads = new ArrayList<>();
        List<Map<String, Object>> topGaps = new ArrayList<>();
        long gapCount = 0;
        String detectedFormat = "UNKNOWN";
        String delimiterName = "COMMA";
        List<String> previewLines = new ArrayList<>();

        try (BufferedReader br = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8)) {
            String line;
            boolean headerChecked = false;
            String delimRegex = ",";
            int dateCol = -1, timeCol = -1, bidCol = -1, askCol = -1, closeCol = -1;

            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                totalLines++;
                if (previewLines.size() < 5) {
                    previewLines.add(line.length() > 160 ? line.substring(0, 160) + "..." : line);
                }

                if (!headerChecked) {
                    headerChecked = true;
                    String cleaned = line.replace("\uFEFF", "").trim();
                    if (cleaned.contains("\t")) {
                        delimRegex = "\t";
                        delimiterName = "TAB";
                    } else if (cleaned.contains(";")) {
                        delimRegex = ";";
                        delimiterName = "SEMICOLON";
                    }
                    String upper = cleaned.toUpperCase(Locale.ROOT);
                    if (upper.contains("BID") || upper.contains("OPEN") || upper.contains("DATE") || upper.contains("TIME")) {
                        String[] cols = cleaned.split(delimRegex);
                        for (int i = 0; i < cols.length; i++) {
                            String c = cols[i].replace("<", "").replace(">", "").trim().toUpperCase(Locale.ROOT);
                            if (c.equals("DATE") || c.equals("TIMESTAMP") || c.equals("UTC")) dateCol = i;
                            else if (c.equals("TIME")) timeCol = i;
                            else if (c.equals("BID")) bidCol = i;
                            else if (c.equals("ASK")) askCol = i;
                            else if (c.equals("CLOSE")) closeCol = i;
                        }
                        detectedFormat = (bidCol >= 0 || askCol >= 0) ? "MT5_TICK_CSV"
                                : (closeCol >= 0 ? "OHLC_BAR_CSV" : "GENERIC_CSV");
                        continue; // header row consumed
                    } else {
                        detectedFormat = "warmup".equalsIgnoreCase(kind) ? "OHLC_BAR_CSV_NO_HEADER" : "MT5_TICK_CSV_NO_HEADER";
                    }
                }

                String[] parts = line.trim().split(delimRegex);
                if (parts.length < 3) {
                    malformedRows++;
                    continue;
                }

                try {
                    long ts;
                    double bid;
                    double ask;
                    if ("OHLC_BAR_CSV".equals(detectedFormat) || "OHLC_BAR_CSV_NO_HEADER".equals(detectedFormat)) {
                        ts = parseTimestampFlexible(parts, dateCol, timeCol, converter);
                        int cIdx = closeCol >= 0 ? closeCol : Math.min(parts.length - 1, (timeCol >= 0 ? 5 : 4));
                        bid = Double.parseDouble(parts[cIdx].trim());
                        ask = bid;
                    } else {
                        ts = parseTimestampFlexible(parts, dateCol, timeCol, converter);
                        int bIdx = bidCol >= 0 ? bidCol : (timeCol >= 0 || parts.length >= 4 && parts[1].contains(":") ? 2 : 1);
                        int aIdx = askCol >= 0 ? askCol : bIdx + 1;
                        if (bIdx >= parts.length) {
                            malformedRows++;
                            continue;
                        }
                        bid = Double.parseDouble(parts[bIdx].trim());
                        ask = (aIdx < parts.length && !parts[aIdx].isBlank()) ? Double.parseDouble(parts[aIdx].trim()) : bid;
                    }

                    if (!Double.isFinite(bid) || !Double.isFinite(ask) || bid <= 0.0 || ask <= 0.0) {
                        malformedRows++;
                        continue;
                    }
                    validRows++;
                    if (ts < firstTs) firstTs = ts;
                    if (ts > lastTs) lastTs = ts;
                    utcDays.add(UTC_DAY_FMT.format(Instant.ofEpochMilli(ts)));

                    if (prevTs != Long.MIN_VALUE) {
                        if (ts < prevTs) {
                            outOfOrderRows++;
                        } else {
                            long gapSec = (ts - prevTs) / 1000L;
                            if (gapSec > gapThresholdSec) {
                                gapCount++;
                                recordTop(topGaps, 5, "durationSec", Map.of(
                                        "fromUtcIso", Instant.ofEpochMilli(prevTs).toString(),
                                        "toUtcIso", Instant.ofEpochMilli(ts).toString(),
                                        "durationSec", gapSec,
                                        "durationMin", Math.round((gapSec / 60.0) * 10.0) / 10.0
                                ));
                            }
                        }
                    }
                    prevTs = ts;

                    double mid = (bid + ask) * 0.5;
                    if (Double.isFinite(prevMid)) {
                        double diff = Math.abs(mid - prevMid);
                        if (diff > 1e-12 && diff < minPriceDiff) {
                            minPriceDiff = diff;
                        }
                    }
                    prevMid = mid;

                    double spreadPips = (ask - bid) / pipSize;
                    if (spreadPips < -1e-6) {
                        negativeSpreadRows++;
                    } else {
                        if (spreadPips < minSpread) minSpread = spreadPips;
                        if (spreadPips > maxSpread) maxSpread = spreadPips;
                        if (spreadSampleCount < MAX_SPREAD_SAMPLES) {
                            spreadSamples[spreadSampleCount++] = spreadPips;
                        } else if ((validRows & 7L) == 0L) {
                            spreadSamples[(int) (validRows % MAX_SPREAD_SAMPLES)] = spreadPips;
                        }
                        if (spreadPips > maxSpreadPipsLimit * 0.6) {
                            recordTop(topSpreads, 5, "spreadPips", Map.of(
                                    "utcIso", Instant.ofEpochMilli(ts).toString(),
                                    "bid", bid,
                                    "ask", ask,
                                    "spreadPips", Math.round(spreadPips * 100.0) / 100.0
                            ));
                        }
                    }
                } catch (Exception parseErr) {
                    malformedRows++;
                }
            }
        }

        double medianSpread = 0.0;
        double p95Spread = 0.0;
        if (spreadSampleCount > 0) {
            double[] slice = Arrays.copyOf(spreadSamples, spreadSampleCount);
            Arrays.sort(slice);
            medianSpread = slice[slice.length / 2];
            p95Spread = slice[(int) Math.min(slice.length - 1, Math.floor(slice.length * 0.95))];
        }

        double spanHours = (validRows > 0 && lastTs > firstTs) ? (lastTs - firstTs) / 3_600_000.0 : 0.0;
        List<String> recommendations = new ArrayList<>();
        String health = "HEALTHY";
        if (validRows == 0) {
            health = "ERROR";
            recommendations.add("未解析出任何有效行情记录，请检查分隔符与时间戳列格式");
        }
        if (outOfOrderRows > 0) {
            health = "WARN";
            recommendations.add("检测到 " + outOfOrderRows + " 条时间倒序记录（流式引擎会自动忽略倒序 Tick，建议源头排序）");
        }
        if (malformedRows > Math.max(10, validRows * 0.02)) {
            health = "WARN";
            recommendations.add("异常/损坏行比例偏高 (" + malformedRows + " 行)，建议检查导出编码与列对齐");
        }
        if (maxSpread > maxSpreadPipsLimit) {
            recommendations.add(String.format(Locale.US, "最大点差 %.2f pips 超过该品种硬熔断上限 %.2f pips（回测将正常触发 HALT 保护）",
                    maxSpread, maxSpreadPipsLimit));
        }
        if (recommendations.isEmpty()) {
            recommendations.add("数据格式、时间单调性与点差分布体检正常，可直接用于全 8 周期回测");
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("fileName", csvPath.getFileName().toString());
        report.put("kind", kind);
        report.put("sizeBytes", Files.size(csvPath));
        report.put("symbol", specOrNull != null ? specOrNull.symbol() : inferSymbolName(csvPath.getFileName().toString()));
        report.put("detectedFormat", detectedFormat);
        report.put("delimiter", delimiterName);
        report.put("brokerTimeZoneMode", engineConfig != null ? engineConfig.getBrokerTimeZoneMode().name() : "US_DST_EET");
        report.put("healthStatus", health);
        report.put("totalLines", totalLines);
        report.put("validRows", validRows);
        report.put("malformedRows", malformedRows);
        report.put("outOfOrderRows", outOfOrderRows);
        report.put("negativeSpreadRows", negativeSpreadRows);
        report.put("firstUtcIso", validRows > 0 ? Instant.ofEpochMilli(firstTs).toString() : "--");
        report.put("lastUtcIso", validRows > 0 ? Instant.ofEpochMilli(lastTs).toString() : "--");
        report.put("spanHours", Math.round(spanHours * 10.0) / 10.0);
        report.put("tradingDaysCount", utcDays.size());
        report.put("inferredRawTickSize", minPriceDiff < Double.MAX_VALUE ? minPriceDiff : pipSize * 0.1);
        report.put("spreadMinPips", minSpread < Double.MAX_VALUE ? round2(minSpread) : 0.0);
        report.put("spreadMedianPips", round2(medianSpread));
        report.put("spreadP95Pips", round2(p95Spread));
        report.put("spreadMaxPips", round2(maxSpread));
        report.put("gapCount", gapCount);
        report.put("topGaps", topGaps);
        report.put("topSpreadSpikes", topSpreads);
        report.put("previewLines", previewLines);
        report.put("recommendations", recommendations);
        return report;
    }

    private static long parseTimestampFlexible(String[] parts, int dateCol, int timeCol, BrokerTimeConverter converter) {
        int dIdx = dateCol >= 0 ? dateCol : 0;
        String first = parts[dIdx].trim();
        if (first.matches("\\d{10,13}")) {
            long raw = Long.parseLong(first);
            return first.length() == 10 ? raw * 1000L : raw;
        }
        if (first.contains("T") && (first.endsWith("Z") || first.contains("+"))) {
            return Instant.parse(first).toEpochMilli();
        }
        if (timeCol >= 0 && timeCol < parts.length) {
            return parseBrokerDateTime(first, parts[timeCol].trim(), converter);
        }
        if (parts.length >= 2 && parts[1].trim().contains(":")) {
            return parseBrokerDateTime(first, parts[1].trim(), converter);
        }
        int sp = first.indexOf(' ');
        if (sp > 0) {
            return parseBrokerDateTime(first.substring(0, sp), first.substring(sp + 1), converter);
        }
        return parseBrokerDateTime(first, "00:00:00", converter);
    }

    private static long parseBrokerDateTime(String dateStr, String timeStr, BrokerTimeConverter converter) {
        String normDate = dateStr.trim().replace('.', '-').replace('/', '-');
        LocalDate d = LocalDate.parse(normDate);
        String tRaw = timeStr == null || timeStr.isBlank() ? "00:00:00" : timeStr.trim();
        LocalTime t = LocalTime.parse(tRaw.length() == 5 ? tRaw + ":00" : tRaw);
        return converter.toUtcMillis(LocalDateTime.of(d, t));
    }

    private static void recordTop(List<Map<String, Object>> list, int cap, String metricKey, Map<String, Object> item) {
        double val = ((Number) item.get(metricKey)).doubleValue();
        if (list.size() < cap) {
            list.add(item);
            list.sort(Comparator.comparingDouble((Map<String, Object> m) -> ((Number) m.get(metricKey)).doubleValue()).reversed());
            return;
        }
        double minInTop = ((Number) list.get(list.size() - 1).get(metricKey)).doubleValue();
        if (val > minInTop) {
            list.set(list.size() - 1, item);
            list.sort(Comparator.comparingDouble((Map<String, Object> m) -> ((Number) m.get(metricKey)).doubleValue()).reversed());
        }
    }

    private static String inferSymbolName(String fileName) {
        String base = fileName.replaceAll("(?i)\\.csv$", "");
        int idx = base.indexOf('_');
        return (idx > 0 ? base.substring(0, idx) : base).toUpperCase(Locale.ROOT);
    }

    private static double round2(double v) {
        return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0;
    }
}
