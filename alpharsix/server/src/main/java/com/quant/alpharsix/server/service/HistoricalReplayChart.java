package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.exception.BizException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Narrow chart projection for a pinned archive. Never loads LIVE data or forwards arbitrary archive fields. */
public final class HistoricalReplayChart {
    private static final int PAGE_SIZE = 60;
    private static final long MAX_CHART_BYTES = 128L * 1024 * 1024;
    private static final List<String> PRICE_FIELDS = List.of("o", "h", "l", "c");
    private static final List<String> INDICATORS = List.of("ema9", "ema21", "ema55", "rsi", "macd", "macdSig");
    private HistoricalReplayChart() {}

    public static Map<String, List<String>> catalog(JsonNode manifest) {
        Map<String, List<String>> catalog = new TreeMap<>();
        for (JsonNode entry : manifest.path("symbols")) {
            String symbol = entry.path("symbol").asText();
            if (!symbol.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")) continue;
            var days = new java.util.TreeSet<String>();
            for (JsonNode node : entry.path("microSlices")) {
                String day = node.asText();
                if (day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) days.add(day);
            }
            catalog.put(symbol, List.copyOf(days));
        }
        return catalog;
    }

    public static Map<String, Object> read(Path dashboard, String runId, JsonNode manifest, ObjectMapper mapper,
                                           String symbol, String timeframe, String slice, Long before) throws IOException {
        var catalog = catalog(manifest);
        boolean micro = Timeframe.MICRO.name().equals(timeframe);
        boolean supported = Timeframe.PUBLIC_TIMEFRAMES.stream().anyMatch(tf -> tf.name().equals(timeframe));
        if (!catalog.containsKey(symbol) || !supported || (before != null && before <= 0)
                || (micro ? !catalog.get(symbol).contains(slice) : !"all".equals(slice))) {
            throw new BizException(ErrorCode.BAD_REQUEST, "无效的历史图表品种、周期或日期");
        }
        Path symbolDir = dashboard.resolve(symbol);
        Path file = symbolDir.resolve(timeframe + "_bars_" + slice + ".json");
        if (!Files.isDirectory(symbolDir, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new BizException(ErrorCode.RUN_NOT_FOUND, "该批次没有归档此图表");
        }
        if (Files.size(file) > MAX_CHART_BYTES) throw conflict();

        String actualSymbol = null, actualTf = null, actualSlice = null, actualRun = null;
        boolean hasBars = false, hasEarlier = false;
        long previous = 0;
        var page = new ArrayDeque<Map<String, Number>>();
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
             var parser = mapper.getFactory().createParser(in)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw conflict();
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                var kind = parser.nextToken();
                if (kind == null) throw conflict();
                switch (field) {
                    case "runId" -> actualRun = parser.getValueAsString("");
                    case "symbol" -> actualSymbol = parser.getValueAsString("");
                    case "timeframe" -> actualTf = parser.getValueAsString("");
                    case "slice" -> actualSlice = parser.getValueAsString("");
                    case "bars" -> {
                        if (kind != JsonToken.START_ARRAY || hasBars) throw conflict();
                        hasBars = true;
                        while (parser.nextToken() != JsonToken.END_ARRAY) {
                            if (parser.currentToken() != JsonToken.START_OBJECT) throw conflict();
                            JsonNode row = mapper.readTree(parser);
                            JsonNode t = row.path("t");
                            long time = t.asLong();
                            if (!t.isIntegralNumber() || !t.canConvertToLong() || time <= previous) throw conflict();
                            previous = time;
                            if (before != null && time >= before) continue;
                            if (page.size() == PAGE_SIZE) { page.removeFirst(); hasEarlier = true; }
                            page.addLast(project(row, time));
                        }
                    }
                    default -> { }
                }
                parser.skipChildren();
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) throw conflict();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw conflict();
        }
        if (!hasBars || !symbol.equals(actualSymbol) || !timeframe.equals(actualTf) || !slice.equals(actualSlice)
                || (actualRun != null && !runId.equals(actualRun))) throw conflict();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runId", runId);
        result.put("symbol", symbol);
        result.put("timeframe", timeframe);
        result.put("slice", slice);
        result.put("bars", List.copyOf(page));
        result.put("previousBefore", hasEarlier ? page.getFirst().get("t") : null);
        return result;
    }

    private static Map<String, Number> project(JsonNode row, long time) {
        Map<String, Number> bar = new LinkedHashMap<>();
        bar.put("t", time);
        for (String name : PRICE_FIELDS) {
            var n = row.path(name);
            if (!n.isNumber() || !Double.isFinite(n.doubleValue())) throw conflict();
            bar.put(name, n.doubleValue());
        }
        if (bar.get("l").doubleValue() > Math.min(bar.get("o").doubleValue(), bar.get("c").doubleValue())
                || bar.get("h").doubleValue() < Math.max(bar.get("o").doubleValue(), bar.get("c").doubleValue())) {
            throw conflict();
        }
        for (String name : INDICATORS) {
            var n = row.path(name);
            if (n.isNumber() && Double.isFinite(n.doubleValue())) bar.put(name, n.doubleValue());
        }
        return bar;
    }

    private static BizException conflict() {
        return new BizException(ErrorCode.CONFLICT, "历史 K 线归档不一致或超过读取上限");
    }
}
