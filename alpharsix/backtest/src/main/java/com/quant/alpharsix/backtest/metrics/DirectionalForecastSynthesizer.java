package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService.CalendarItem;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.backtest.loader.MacroFactorService.SymbolMacroBias;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongFunction;

/** Read-only research heuristic. Scenario weights are not calibrated probabilities. */
public final class DirectionalForecastSynthesizer {
    private static final List<String> TIMEFRAMES = List.of("D1", "H4", "H1", "M30", "M15", "M10", "M5", "MICRO");
    private static final Map<String, Double> DEFAULT_WEIGHTS = Map.of(
            "D1", 20.0, "H4", 22.0, "H1", 20.0, "M30", 12.0, "M15", 10.0, "M10", 6.0, "M5", 5.0, "MICRO", 5.0);
    private static final long MAX_SNAPSHOT_AGE = 15 * 60_000L;
    private static final long EVENT_WINDOW = 2 * 60 * 60_000L;

    public record Driver(String factor, double contribution, String detail) {}

    public record Forecast(String symbol, long asOfUtcMs, String runId, String tickProvenance,
                           Double sourceMidprice, Double keySupport, Double keyResistance,
                           String bias, double score, double probBull, double probBear, double probChop,
                           double confidence, String regimeSummary, Double keyLevelRoomAtr,
                           double macroContribution, String calendarRiskLevel, List<Driver> drivers,
                           String status, String scenarioWeightKind) {}

    private record Signal(double score, double coverage, double squeeze, List<Driver> drivers) {}
    private record Levels(Double support, Double resistance, Double atr) {
        Double room(double mid, double direction) {
            if (atr == null || direction == 0) return null;
            Double price = direction > 0 ? resistance : support;
            return price == null ? null : Math.abs(price - mid) / atr;
        }
    }

    private DirectionalForecastSynthesizer() {}

    public static Forecast fromDashboard(Path directory, String rawSymbol, long cutoffUtcMs,
                                         SymbolMacroBias macro, List<CalendarItem> events) {
        return load(directory, rawSymbol, cutoffUtcMs, ignored -> macro, events);
    }

    /** Macro is optional and used only if its entire snapshot was available at the input market timestamp. */
    public static Forecast fromDashboardContext(Path directory, String rawSymbol, long cutoffUtcMs,
                                                MacroFactorService macroService, Map<String, Object> macroContext,
                                                List<CalendarItem> events) {
        return load(directory, rawSymbol, cutoffUtcMs,
                asOf -> causalMacro(rawSymbol, asOf, macroService, macroContext), events);
    }

    /** All dashboard opportunity rows use one coherent publication and one macro/calendar context. */
    public static Map<String, Forecast> fromDashboardContexts(Path directory, List<String> symbols, long cutoff,
                                                              MacroFactorService macro, Map<String, Object> macroContext,
                                                              List<CalendarItem> events) {
        var publication = publication(directory);
        var output = new LinkedHashMap<String, Forecast>();
        for (String symbol : symbols) {
            output.put(symbol, load(publication, symbol, cutoff,
                    asOf -> causalMacro(symbol, asOf, macro, macroContext), events));
        }
        return Map.copyOf(output);
    }

    private static SymbolMacroBias causalMacro(String symbol, long asOf, MacroFactorService macro,
                                               Map<String, Object> macroContext) {
        if (macro == null || macroContext == null
                || !(macroContext.get("updatedAtUtcMs") instanceof Number timestamp)
                || timestamp.longValue() <= 0 || timestamp.longValue() > asOf) return null;
        return macro.evaluateSymbolMacroBias(symbol, macroContext);
    }

    private record Publication(String runId, JsonNode matrix, JsonNode radar, Map<String, Double> weights) {}

    private static Forecast load(Path dir, String symbol, long cutoff, LongFunction<SymbolMacroBias> macro,
                                 List<CalendarItem> events) {
        return load(publication(dir), symbol, cutoff, macro, events);
    }

    private static Publication publication(Path dir) {
        if (dir == null) return null;
        try {
            var manifest = read(dir, "manifest.json");
            var matrix = read(dir, "matrix_snapshots.json");
            var radar = read(dir, "indicators_radar.json");
            var runId = manifest.path("runId").asText("");
            if (runId.isBlank() || !runId.equals(matrix.path("runId").asText(""))
                    || !runId.equals(radar.path("runId").asText(""))
                    || !manifest.equals(read(dir, "manifest.json"))) return null;
            return new Publication(runId, matrix, radar, weights(dir));
        } catch (java.io.IOException ex) {
            return null;
        }
    }

    private static Forecast load(Publication data, String rawSymbol, long cutoff, LongFunction<SymbolMacroBias> macro,
                                 List<CalendarItem> events) {
        var symbol = rawSymbol == null ? "" : rawSymbol.trim().toUpperCase(Locale.ROOT);
        if (data == null || !symbol.matches("[A-Z0-9][A-Z0-9._-]{1,23}")) return unavailable(symbol);
        var snapshot = data.matrix().path("latestBySymbol").path(symbol);
        long asOf = snapshot.path("utcMs").asLong(0);
        Double mid = positive(snapshot.path("mid"));
        if (asOf <= 0 || asOf > cutoff || cutoff - asOf > MAX_SNAPSHOT_AGE || mid == null) return unavailable(symbol);
        return synthesize(symbol, asOf, data.runId(), snapshot.path("tickProvenance").asText("UNKNOWN"), mid,
                snapshot, data.radar().path("symbols").path(symbol), data.radar().path("keyLevelsBySymbol").path(symbol),
                macro.apply(asOf), events, data.weights());
    }

    private static Forecast synthesize(String symbol, long asOf, String runId, String provenance, double mid,
                                       JsonNode snapshot, JsonNode radar, JsonNode keys, SymbolMacroBias macro,
                                       List<CalendarItem> events, Map<String, Double> weights) {
        var signal = technical(snapshot.path("states"), radar, asOf, weights);
        var drivers = new ArrayList<>(signal.drivers());
        var levels = levels(keys, mid, asOf);
        boolean halt = snapshot.path("executionHaltActive").asBoolean(false)
                || "HALT".equals(snapshot.path("states").path("MICRO").path("alpharsix").asText(""));
        double macroContribution = 0;
        if (signal.coverage() > 0 && macro != null && macro.usedFactors() != null && !macro.usedFactors().isEmpty()
                && Double.isFinite(macro.score())) {
            macroContribution = bounded(macro.score() * 8, -12, 12);
            drivers.add(new Driver("MACRO", macroContribution, String.join(", ", macro.usedFactors())));
        }
        var room = levels.room(mid, signal.score());
        double roomAdjustment = room == null ? 0 : Math.copySign(1, signal.score()) * bounded((room - 1.0) * 8, -8, 4);
        if (room != null) drivers.add(new Driver("ROOM_ATR", roomAdjustment, Double.toString(room)));
        double score = halt ? 0 : bounded(signal.score() + macroContribution + roomAdjustment, -100, 100);
        String risk = calendarRisk(symbol, asOf, events);
        double confidence = halt ? 0 : bounded(signal.coverage() * (0.35 + Math.abs(score) / 200), 0, 1);
        if ("HIGH".equals(risk)) {
            confidence = Math.min(confidence, 0.45);
            drivers.add(new Driver("HIGH_EVENT_CAP", 0, "confidence <= 0.45"));
        }
        if (halt) drivers.add(new Driver("HALT", 0, snapshot.path("haltReason").asText("HALT")));
        String status = halt ? "HALT" : signal.coverage() == 0 ? "INSUFFICIENT_DATA" : "READY";
        double chop = halt || signal.coverage() == 0 ? 1 : bounded(
                0.70 - 0.50 * Math.abs(score) / 100 + 0.20 * signal.squeeze() + 0.10 * (1 - signal.coverage()), 0.20, 0.95);
        double bull = (1 - chop) * (1 + score / 100) / 2;
        double bear = Math.max(0, 1 - chop - bull);
        var bias = !"READY".equals(status) ? "NEUTRAL" : score >= 20 ? "BULLISH" : score <= -20 ? "BEARISH" : "NEUTRAL";
        var regime = snapshot.path("states").path("H1").path("alpharsix").asText("UNKNOWN");
        return new Forecast(symbol, asOf, runId, provenance, mid, levels.support(), levels.resistance(), bias,
                score, bull, bear, chop, confidence, halt ? "HALT" : regime, room, macroContribution,
                risk, List.copyOf(drivers), status, "HEURISTIC_UNCALIBRATED");
    }

    private static Signal technical(JsonNode states, JsonNode radar, long asOf, Map<String, Double> weights) {
        var drivers = new ArrayList<Driver>();
        double total = weights.values().stream().mapToDouble(Double::doubleValue).sum();
        double score = 0, covered = 0, squeezed = 0;
        for (String tf : TIMEFRAMES) {
            var state = states.path(tf);
            var indicator = radar.path(tf);
            boolean readyState = state.path("warmup").asBoolean(false) && state.path("sinceMs").asLong(0) <= asOf;
            boolean readyInd = indicator.path("warmedUp").asBoolean(false) && observed(indicator, asOf);
            double weight = weights.get(tf) / total;
            if (!readyState && !readyInd) continue;
            double direction = readyState ? direction(state.path("dir").asText("")) : 0;
            double ema = readyInd ? direction(indicator.path("emaAlignment").asText("")) : 0;
            double macd = readyInd ? Math.signum(finite(indicator.path("macdHist"), 0)) : 0;
            double rsi = readyInd ? finite(indicator.path("rsi14"), 50) : 50;
            double pressure = rsi > 55 && rsi < 75 ? 1 : rsi < 45 && rsi > 25 ? -1 : 0;
            boolean squeeze = readyInd && indicator.path("bollSqueeze").asBoolean(false);
            double flow = causalFlow(indicator, asOf);
            double contribution = weight * (35 * direction + 30 * ema + 17 * macd + 10 * pressure + 8 * flow)
                    * (squeeze ? 0.65 : 1);
            covered += weight * ((readyState ? 0.4 : 0) + (readyInd ? 0.6 : 0));
            if (squeeze) squeezed += weight;
            score += contribution;
            drivers.add(new Driver(tf, contribution, "structure=" + direction + ", EMA=" + ema
                    + ", MACD=" + macd + ", RSI=" + pressure + ", squeeze=" + squeeze + ", flow=" + flow));
        }
        return new Signal(score, bounded(covered, 0, 1), squeezed, drivers);
    }

    private static double causalFlow(JsonNode indicator, long asOf) {
        long timestamp = indicator.path("flowUtcMs").asLong(0);
        double ratio = finite(indicator.path("flowBuyRatio"), -1);
        if (timestamp <= 0 || timestamp > asOf || ratio < 0 || ratio > 1) return 0;
        return switch (indicator.path("flowSourceMode").asText("")) {
            case "L2_EXCHANGE", "EXCHANGE_VOL" -> 2 * ratio - 1;
            case "TICK_PROXY" -> ratio - 0.5;
            case "BAR_PROXY" -> (ratio - 0.5) / 2;
            default -> 0;
        };
    }

    private static Levels levels(JsonNode key, double mid, long asOf) {
        if (!observed(key, asOf)) return new Levels(null, null, null);
        Double support = null, resistance = null;
        for (var zone : key.path("confluenceZones")) {
            var center = positive(zone.path("centerPrice"));
            if (center == null) continue;
            if (center < mid && (support == null || center > support)) support = center;
            if (center > mid && (resistance == null || center < resistance)) resistance = center;
        }
        return new Levels(support, resistance, positive(key.path("atrEstimate")));
    }

    private static String calendarRisk(String symbol, long asOf, List<CalendarItem> events) {
        if (events == null) return "UNKNOWN";
        return events.stream().anyMatch(event -> "HIGH".equalsIgnoreCase(event.importance())
                && event.affectedSymbols().contains(symbol) && (event.eventUtcMs() >= asOf
                && event.eventUtcMs() - asOf <= EVENT_WINDOW
                || event.blackoutStartUtcMs() > 0 && asOf >= event.blackoutStartUtcMs()
                        && asOf <= event.blackoutEndUtcMs())) ? "HIGH" : "NORMAL";
    }

    private static boolean observed(JsonNode node, long asOf) {
        long timestamp = node.path("utcMs").asLong(0);
        return timestamp > 0 && timestamp <= asOf;
    }

    private static double direction(String value) {
        return switch (value) {
            case "BULLISH", "BULL_ALIGNED" -> 1;
            case "BEARISH", "BEAR_ALIGNED" -> -1;
            default -> 0;
        };
    }

    private static Double positive(JsonNode node) {
        double n = finite(node, 0);
        return n > 0 ? n : null;
    }

    private static double finite(JsonNode node, double fallback) {
        return node.isNumber() && Double.isFinite(node.asDouble()) ? node.asDouble() : fallback;
    }

    private static double bounded(double value, double min, double max) {
        return Math.min(max, Math.max(min, value));
    }

    private static JsonNode read(Path dir, String name) throws java.io.IOException {
        var document = JsonYamlMappers.json().readTree(dir.resolve(name).toFile());
        if (document == null || !document.isObject()) throw new java.io.IOException("Invalid forecast publication");
        return document;
    }

    private static Forecast unavailable(String symbol) {
        return new Forecast(symbol, 0, "", "UNKNOWN", null, null, null, "NEUTRAL", 0, 0, 0, 1, 0,
                "UNKNOWN", null, 0, "UNKNOWN", List.of(), "NO_COHERENT_FRESH_SNAPSHOT", "HEURISTIC_UNCALIBRATED");
    }

    private static Map<String, Double> weights(Path dir) {
        // Dashboard directory is normally <root>/output/dashboard_data.
        Path parent = dir.toAbsolutePath().getParent();
        if (parent == null || parent.getParent() == null) return DEFAULT_WEIGHTS;
        Path file = parent.getParent().resolve("config/forecast-weights.yaml");
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 8192) return DEFAULT_WEIGHTS;
            var config = JsonYamlMappers.yaml().readTree(file.toFile()).path("timeframes");
            var parsed = new LinkedHashMap<String, Double>();
            for (String tf : TIMEFRAMES) {
                double value = finite(config.path(tf), 0);
                if (value <= 0 || value > 100) return DEFAULT_WEIGHTS;
                parsed.put(tf, value);
            }
            return parsed;
        } catch (java.io.IOException ex) {
            return DEFAULT_WEIGHTS;
        }
    }
}
