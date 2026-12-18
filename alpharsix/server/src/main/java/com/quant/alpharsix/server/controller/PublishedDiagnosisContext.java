package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.quant.alpharsix.ai.service.MarketFeatureTools.PublishedFeatures;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TickProvenance;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Read-only, run-pinned, point-in-time diagnosis; never reads request-supplied market values. */
final class PublishedDiagnosisContext {
    private static final String UNAVAILABLE = "Unavailable as of request";
    private static final long DAY_MS = 86_400_000;
    private static final Set<String> BIASES = Set.of("BULLISH", "BEARISH", "NEUTRAL", "UNKNOWN");
    private static final Set<String> CURRENCIES = Set.of("USD", "EUR", "JPY", "GBP", "CHF", "AUD", "CAD",
            "NZD", "CNY", "CNH", "HKD", "SEK", "NOK", "GLOBAL");
    private static final Set<String> IMPORTANCES = Set.of("EXTREME", "HIGH", "MEDIUM", "LOW");
    private static final Set<String> CATEGORIES = Set.of("NFP", "CPI", "PCE", "FOMC", "JOBS", "GEOPOLITICAL", "PMI_GDP", "CENTRAL_BANK",
            "INFLATION", "EMPLOYMENT", "GROWTH", "CONSUMPTION", "SENTIMENT", "PMI", "TRADE", "HOUSING", "OTHER");
    private final AlpharsixPortalContext portal;
    private final ObjectMapper json;

    PublishedDiagnosisContext(AlpharsixPortalContext portal, ObjectMapper json) {
        this.portal = portal;
        this.json = json;
    }

    record Result(MultiTimeframeSnapshot snapshot, List<Bar> bars, PublishedFeatures features) {}
    private record Candles(List<Bar> bars, JsonNode latestRow, JsonNode levels) {}

    Result load(String symbol, Timeframe tf, long asOfMs) {
        if (!tf.isPublicAlpharsix()) throw new IllegalArgumentException("Diagnosis requires a public timeframe");
        Path output = portal.getOutputDir();
        Path dashboard;
        try {
            dashboard = DashboardGeneration.active(output);
        } catch (IOException unavailable) {
            throw new IllegalArgumentException("Published diagnosis data unavailable", unavailable);
        }
        Path symbolDir = SafePathUtils.resolveInside(dashboard, SafePathUtils.sanitizeSegment(symbol));
        JsonNode matrix = read(dashboard.resolve("matrix_snapshots.json"));
        String runId = matrix.path("runId").asText("");
        if (!matchesRun(read(dashboard.resolve("manifest.json")), runId)) {
            throw new IllegalArgumentException("Published diagnosis data unavailable or being refreshed");
        }
        JsonNode row = snapshotAt(matrix, symbol, asOfMs);
        if (row.isMissingNode()) throw new IllegalArgumentException("No published matrix snapshot at or before requested time");
        MultiTimeframeSnapshot snapshot = snapshot(symbol, row, matrix);
        Candles candles = candlesAt(symbolDir, symbol, tf, runId, asOfMs);
        if (!matchesRun(read(dashboard.resolve("manifest.json")), runId)) {
            throw new IllegalArgumentException("Published diagnosis data refreshed during request; retry");
        }
        if (candles.bars().isEmpty()) throw new IllegalArgumentException("No matching published closed candles at or before requested time");
        JsonNode radar = read(dashboard.resolve("indicators_radar.json"));
        JsonNode radarLevels = matchesRun(radar, runId) ? radar.path("keyLevelsBySymbol").path(symbol) : MissingNode.getInstance();
        String levels = levels(candles.levels(), asOfMs);
        if (levels.equals(UNAVAILABLE)) levels = levels(radarLevels, asOfMs);

        var features = new PublishedFeatures(
                "Dataset=PUBLISHED_DASHBOARD | Tick provenance=" + snapshot.tickProvenance().name(),
                indicators(candles.latestRow(), candles.bars()), levels,
                macro(read(output.resolve("macro_context.json")), symbol, asOfMs),
                calendar(symbol, asOfMs));
        return new Result(snapshot, candles.bars(), features);
    }

    private static JsonNode snapshotAt(JsonNode matrix, String symbol, long asOfMs) {
        JsonNode best = MissingNode.getInstance();
        for (JsonNode frame : matrix.path("frames")) {
            // Frame timestamps are floored to 5-minute buckets. Each symbol carries its own timestamp.
            JsonNode item = frame.path("symbols").path(symbol);
            if (atOrBefore(item, "utcMs", asOfMs) && millis(item, "utcMs") >= millis(best, "utcMs")) best = item;
        }
        JsonNode latest = matrix.path("latestBySymbol").path(symbol);
        return atOrBefore(latest, "utcMs", asOfMs) && millis(latest, "utcMs") >= millis(best, "utcMs") ? latest : best;
    }

    private static MultiTimeframeSnapshot snapshot(String symbol, JsonNode row, JsonNode matrix) {
        long ts = millis(row, "utcMs");
        var states = new EnumMap<Timeframe, TimeframeAlpharsixState>(Timeframe.class);
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            JsonNode st = row.path("states").path(tf.name());
            if (!st.isObject() || millis(st, "sinceMs") > ts) {
                throw new IllegalArgumentException("Invalid or incomplete published market state for " + tf);
            }
            MarketAlpharsix state;
            MarketDirection direction;
            try {
                state = MarketAlpharsix.valueOf(st.path("alpharsix").asText(""));
                direction = MarketDirection.valueOf(st.path("dir").asText(""));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid published market state for " + tf);
            }
            states.put(tf, new TimeframeAlpharsixState(tf, state, direction, state.defaultBias(),
                    required(st, "conf"), st.path("warmup").asBoolean(), st.path("barConfirmed").asBoolean(),
                    millis(st, "sinceMs"), required(st, "atrRatio"), required(st, "volPct"),
                    required(st, "er"), required(st, "pos"), number(st, "adx"), number(st, "chop"),
                    required(st, "extra"), "PUBLISHED_STATE"));
        }
        boolean halt = row.path("executionHaltActive").asBoolean();
        TickProvenance provenance;
        try {
            provenance = TickProvenance.valueOf(row.path("tickProvenance").asText(matrix.path("tickProvenance").asText("UNKNOWN")));
        } catch (IllegalArgumentException e) {
            provenance = TickProvenance.UNKNOWN;
        }
        return new MultiTimeframeSnapshot(symbol, ts, required(row, "mid"), required(row, "spreadPips"),
                halt, halt ? "PUBLISHED_HALT" : null, states, (int) required(row, "microAlignmentScore"),
                (int) required(row, "intradayAlignmentScore"), (int) required(row, "macroAlignmentScore"),
                (int) required(row, "overallAlignmentScore"), "PUBLISHED_STATE", provenance);
    }

    private Candles candlesAt(Path symbolDir, String symbol, Timeframe tf, String runId, long asOfMs) {
        List<Path> files;
        if (tf == Timeframe.MICRO && Files.isDirectory(symbolDir)) {
            String day = DateTimeFormatter.ISO_LOCAL_DATE.format(Instant.ofEpochMilli(asOfMs).atOffset(ZoneOffset.UTC));
            try (var listing = Files.list(symbolDir)) {
                files = listing.filter(p -> p.getFileName().toString().matches("MICRO_bars_[0-9]{4}-[0-9]{2}-[0-9]{2}[.]json"))
                        .filter(p -> p.getFileName().toString().substring(11, 21).compareTo(day) <= 0)
                        .sorted(Comparator.reverseOrder()).toList();
            } catch (IOException e) {
                files = List.of();
            }
        } else {
            files = List.of(symbolDir.resolve(tf.name() + "_bars_all.json"));
        }
        var bars = new TreeMap<Long, Bar>();
        long latestClose = 0;
        JsonNode latestRow = MissingNode.getInstance();
        JsonNode levels = MissingNode.getInstance();
        for (Path p : files) {
            JsonNode chart = read(p);
            if (!matchesRun(chart, runId) || !symbol.equals(chart.path("symbol").asText())
                    || !tf.name().equals(chart.path("timeframe").asText())) continue;
            if (atOrBefore(chart.path("keyLevels"), "utcMs", asOfMs)
                    && millis(chart.path("keyLevels"), "utcMs") > millis(levels, "utcMs")) {
                levels = chart.path("keyLevels");
            }
            for (JsonNode row : chart.path("bars")) {
                long open = millis(row, "t");
                long close = millis(row, "ct");
                if (open <= 0 || close <= open || close > asOfMs || !row.path("closed").asBoolean(true)) continue;
                double o = number(row, "o"), h = number(row, "h"), l = number(row, "l"), c = number(row, "c");
                if (!(l > 0 && l <= Math.min(o, c) && h >= Math.max(o, c)) || !Double.isFinite(h - l)) continue;
                bars.putIfAbsent(close, new Bar("PUBLISHED_DASHBOARD", symbol, tf, open, close, o, h, l, c, 0L, true));
                if (bars.size() > 20) bars.pollFirstEntry();
                if (close > latestClose) {
                    latestClose = close;
                    latestRow = row;
                }
            }
            if (bars.size() >= 20) break;
        }
        return new Candles(List.copyOf(bars.values()), latestRow, levels);
    }

    private static String indicators(JsonNode row, List<Bar> bars) {
        double ref = bars.getLast().close();
        double scale = Math.max(1e-6, bars.stream().mapToDouble(Bar::range).average().orElse(0));
        var entries = new ArrayList<String>();
        for (String key : List.of("rsi", "kdjK", "kdjD", "kdjJ", "volRatio")) {
            double value = number(row, key);
            if (Double.isFinite(value)) entries.add(key + "=" + fmt(value));
        }
        for (String key : List.of("ema9", "ema21", "ema55", "ema200", "bollUp", "bollMid", "bollLow", "vwap")) {
            double value = number(row, key);
            if (Double.isFinite(value) && value > 0) entries.add(key + "_rangeOffset=" + fmt((value - ref) / scale));
        }
        double macd = number(row, "macdHist");
        if (Double.isFinite(macd)) entries.add("macdHist_rangeUnits=" + fmt(macd / scale));
        return entries.isEmpty() ? UNAVAILABLE : "PUBLISHED_CLOSED_BAR: " + String.join(", ", entries);
    }

    private static String levels(JsonNode data, long asOfMs) {
        if (!atOrBefore(data, "utcMs", asOfMs)) return UNAVAILABLE;
        double reference = number(data, "referencePrice"), atr = number(data, "atrEstimate");
        if (!(reference > 0 && atr > 0)) return UNAVAILABLE;
        var entries = new ArrayList<String>();
        double pivot = number(data, "bullBearPivot");
        if (Double.isFinite(pivot) && pivot > 0) entries.add("pivot=" + fmt((pivot - reference) / atr));
        int index = 0;
        for (JsonNode zone : data.path("confluenceZones")) {
            if (index >= 6) break;
            double center = number(zone, "centerPrice");
            if (Double.isFinite(center) && center > 0) entries.add("zone" + (++index) + "=" + fmt((center - reference) / atr));
        }
        return entries.isEmpty() ? UNAVAILABLE : "PUBLISHED_KEY_LEVELS (ATR offsets only): " + String.join(", ", entries);
    }

    private static String macro(JsonNode data, String symbol, long asOfMs) {
        if (!atOrBefore(data, "updatedAtUtcMs", asOfMs)) return UNAVAILABLE;
        JsonNode bias = data.path("symbolMacroBias").path(symbol);
        String label = bias.path("bias").asText("");
        double score = number(bias, "score");
        if (!BIASES.contains(label) || !Double.isFinite(score)) return UNAVAILABLE;
        return "PUBLISHED_MACRO_CACHE: " + label + " score=" + fmt(score) + " stale=" + data.path("stale").asBoolean();
    }

    private String calendar(String symbol, long asOfMs) {
        try {
            var service = portal.createCalendarService();
            if (service == null) return UNAVAILABLE;
            Path csv = service.calendarCsvPath();
            if (!Files.isRegularFile(csv)) return UNAVAILABLE;
            FileTime version = Files.getLastModifiedTime(csv);
            // Calendar CSV has no historical revisions. Do not consult a version changed after this request's as-of.
            if (version.toMillis() > asOfMs) return UNAVAILABLE;
            var items = service.listEvents(portal.loadRegistrySafe(), false);
            if (!version.equals(Files.getLastModifiedTime(csv))) return UNAVAILABLE;
            String events = items.stream().filter(e -> e.eventUtcMs() > asOfMs && e.eventUtcMs() - asOfMs <= DAY_MS
                            && e.affectedSymbols().contains(symbol))
                    .sorted(Comparator.comparingLong(EconomicCalendarService.CalendarItem::eventUtcMs))
                    .limit(12)
                    .map(e -> "in " + Math.ceilDiv(e.eventUtcMs() - asOfMs, 60_000L) + "min "
                            + allow(e.currency(), CURRENCIES) + "/" + allow(e.importance(), IMPORTANCES)
                            + "/" + allow(e.category(), CATEGORIES))
                    .collect(Collectors.joining(", "));
            return "PUBLISHED_CALENDAR: " + (events.isEmpty() ? "No affected events scheduled in window" : events);
        } catch (IOException e) {
            return UNAVAILABLE;
        }
    }

    private JsonNode read(Path file) {
        if (Files.isRegularFile(file)) {
            try {
                JsonNode page = json.readTree(file.toFile());
                if (page != null && page.isObject()) return page;
            } catch (IOException ignored) {
                // A partially published or unreadable file is unavailable, never synthesized.
            }
        }
        return MissingNode.getInstance();
    }

    private static boolean matchesRun(JsonNode data, String runId) {
        return !runId.isBlank() && runId.equals(data.path("runId").asText());
    }

    private static boolean atOrBefore(JsonNode row, String field, long asOfMs) {
        long ms = millis(row, field);
        return ms > 0 && ms <= asOfMs;
    }

    private static long millis(JsonNode row, String field) {
        JsonNode node = row.path(field);
        return node.isIntegralNumber() && node.canConvertToLong() ? node.longValue() : 0;
    }

    private static double number(JsonNode row, String field) {
        JsonNode node = row.path(field);
        return node.isNumber() && Double.isFinite(node.doubleValue()) ? node.doubleValue() : Double.NaN;
    }

    private static double required(JsonNode node, String field) {
        double value = number(node, field);
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Missing published market field: " + field);
        return value;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%+.2f", value);
    }

    private static String allow(String code, Set<String> allowed) {
        return code != null && allowed.contains(code) ? code : "OTHER";
    }
}
