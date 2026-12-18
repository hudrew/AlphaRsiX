package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.backtest.admin.ForecastAccuracyTracker;
import com.quant.alpharsix.backtest.admin.SessionBriefingService;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService.CalendarItem;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.backtest.metrics.DirectionalForecastSynthesizer;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.util.UtcFormatters;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ForecastRuntimeService {
    private static final long MINUTE_MS = 60_000;
    private static final long MAX_SNAPSHOT_AGE_MS = 2 * MINUTE_MS;
    private static final long CALENDAR_CAPTURE_WINDOW_MS = 30 * MINUTE_MS;
    private static final int MAX_EVENTS_PER_SYMBOL = 4;
    private static final int MAX_CACHED_DAYS = 8;
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final String REAL = "REAL_MT5_TICKS";
    private final Path outputDir;
    private final ForecastAccuracyTracker tracker;

    ForecastRuntimeService(Path outputDir) {
        this.outputDir = outputDir;
        tracker = new ForecastAccuracyTracker(outputDir.resolve("forecast_accuracy"));
    }

    ForecastAccuracyTracker.Summary summary() throws IOException {
        return tracker.summary();
    }

    void recordBriefing(Map<String, Object> result, InstrumentRegistry registry, long issuedMs) throws IOException {
        if (Boolean.TRUE.equals(result.get("fromCache"))
                || !(result.get("forecastSynthesis") instanceof DirectionalForecastSynthesizer.Forecast forecast)
                || !(result.get("briefingId") instanceof String id)) {
            return;
        }
        String session = String.valueOf(result.get("sessionCode"));
        long end = briefingEnd(issuedMs, session);
        Path dashboard = liveDashboard();
        JsonNode manifest = read(dashboard.resolve("manifest.json"));
        var draft = issuance(forecast, registry.find(forecast.symbol()), issuedMs, end,
                "SESSION_BRIEFING", session, "SESSION", "briefing:" + scopeHash(id), manifest, read(dashboard.resolve("matrix_snapshots.json")));
        if (draft != null) tracker.recordBatch(List.of(draft));
    }

    void onLiveRefresh(String runId, List<String> symbols, InstrumentRegistry registry,
                       MacroFactorService macro, List<CalendarItem> calendar, long nowMs) throws IOException {
        Path dashboard = liveDashboard();
        JsonNode manifest = read(dashboard.resolve("manifest.json"));
        if (!validRun(manifest, runId)) return;
        JsonNode matrix = read(dashboard.resolve("matrix_snapshots.json"));
        Map<Path, JsonNode> days = new LinkedHashMap<>(16, .75f, true);
        tracker.settle(nowMs, forecast -> observedBars(dashboard, runId, matrix, days, forecast, nowMs));
        if (!current(dashboard, runId)) return;
        recordCalendar(dashboard, symbols, registry, macro, calendar, nowMs, manifest, matrix);
    }

    private void recordCalendar(Path dashboard, List<String> symbols, InstrumentRegistry registry, MacroFactorService macro,
                                List<CalendarItem> calendar, long nowMs, JsonNode manifest, JsonNode matrix)
            throws IOException {
        List<CalendarItem> upcoming = calendar.stream()
                .filter(e -> "HIGH".equalsIgnoreCase(e.importance()) && !"TEMPLATE".equalsIgnoreCase(e.source()))
                .filter(e -> e.eventUtcMs() > nowMs && e.eventUtcMs() - nowMs <= CALENDAR_CAPTURE_WINDOW_MS)
                .sorted(Comparator.comparingLong(CalendarItem::eventUtcMs)).toList();
        if (upcoming.isEmpty()) return;
        var macroContext = macro.peekCachedContext();
        var batch = new ArrayList<ForecastAccuracyTracker.Issuance>();
        String session = SessionBriefingService.inferCurrentSessionCode(Instant.ofEpochMilli(nowMs));
        for (String symbol : symbols) {
            var events = upcoming.stream().filter(e -> e.affectedSymbols().contains(symbol))
                    .limit(MAX_EVENTS_PER_SYMBOL).toList();
            if (events.isEmpty()) continue;
            var forecast = DirectionalForecastSynthesizer.fromDashboardContext(
                    dashboard, symbol, nowMs, macro, macroContext, calendar);
            for (CalendarItem event : events) {
                for (int horizon : new int[]{15, 60, 240}) {
                    String scope = "calendar:" + scopeHash(event.eventId()) + ":" + event.eventUtcMs() + ":" + horizon;
                    var draft = issuance(forecast, registry.find(symbol), nowMs, event.eventUtcMs() + horizon * MINUTE_MS,
                            "CALENDAR_OUTLOOK", session, event.category(), scope, manifest, matrix);
                    if (draft != null) batch.add(draft);
                }
            }
        }
        if (!batch.isEmpty() && current(dashboard, manifest.path("runId").asText())) tracker.recordBatch(batch);
    }

    private static ForecastAccuracyTracker.Issuance issuance(DirectionalForecastSynthesizer.Forecast source,
                        InstrumentSpec spec, long nowMs, long endMs, String sourceType, String session,
                        String eventType, String scope, JsonNode manifest, JsonNode matrix) {
        if (source == null || spec == null || source.sourceMidprice() == null
                || !spec.symbol().equals(source.symbol()) || !"READY".equals(source.status())
                || !REAL.equals(source.tickProvenance()) || !validRun(manifest, source.runId())
                || source.asOfUtcMs() > nowMs || nowMs - source.asOfUtcMs() > MAX_SNAPSHOT_AGE_MS
                || endMs - nowMs < MINUTE_MS || endMs - nowMs > 24 * 60 * MINUTE_MS) {
            return null;
        }
        // Capture the observed spread from the same symbol, timestamp and publication as the forecast.
        if (!validRun(matrix, source.runId())) return null;
        JsonNode snapshot = matrix.path("latestBySymbol").path(spec.symbol());
        if (!REAL.equals(snapshot.path("tickProvenance").asText())
                || snapshot.path("utcMs").asLong(-1) != source.asOfUtcMs()
                || !snapshot.path("spreadPips").isNumber()) {
            return null;
        }
        return new ForecastAccuracyTracker.Issuance(new ForecastAccuracyTracker.Forecast(spec.symbol(), nowMs, endMs - nowMs,
                source.sourceMidprice(), snapshot.path("spreadPips").doubleValue(), spec.defaultSlippageNormalPips(),
                spec.pipSize(), source.bias(), source.probBull(), source.probBear(), source.probChop(),
                source.keyResistance(), source.keySupport(), sourceType, session, eventType, "QUANT_V1"), scope);
    }

    private List<ForecastAccuracyTracker.ObservedBar> observedBars(Path dashboard, String run, JsonNode matrix,
            Map<Path, JsonNode> days, ForecastAccuracyTracker.Forecast forecast, long nowMs) {
        try {
            long start = forecast.createdAtUtcMs();
            long end = Math.min(nowMs, Math.addExact(start, forecast.evalHorizonMs()));
            if (end <= start || !current(dashboard, run)) return List.of();
            if (!validRun(matrix, run) || !REAL.equals(matrix.path("latestBySymbol")
                    .path(forecast.symbol()).path("tickProvenance").asText())) return List.of();
            Path symbol = SafePathUtils.resolveInside(dashboard, forecast.symbol());
            List<ForecastAccuracyTracker.ObservedBar> out = new ArrayList<>();
            long completeOpen = start + Math.floorMod(-start, MINUTE_MS);
            long completeClose = end - Math.floorMod(end, MINUTE_MS);
            if (completeOpen >= completeClose) return List.of();
            for (Instant day = Instant.ofEpochMilli(completeOpen).truncatedTo(ChronoUnit.DAYS);
                    day.toEpochMilli() < completeClose; day = day.plus(1, ChronoUnit.DAYS)) {
                Path file = symbol.resolve("MICRO_bars_" + UtcFormatters.UTC_DAY.format(day) + ".json");
                JsonNode payload = days.get(file);
                if (payload == null) {
                    payload = read(file);
                    if (days.size() >= MAX_CACHED_DAYS) days.keySet().remove(days.keySet().iterator().next());
                    days.put(file, payload);
                }
                if (!appendBars(out, payload, run, forecast.symbol(), start, end)) return List.of();
            }
            return current(dashboard, run) ? List.copyOf(out) : List.of();
        } catch (IOException | RuntimeException unavailable) {
            return List.of();
        }
    }

    private static boolean appendBars(List<ForecastAccuracyTracker.ObservedBar> out, JsonNode payload,
                                      String run, String symbol, long start, long end) {
        if (!run.equals(payload.path("runId").asText()) || !symbol.equals(payload.path("symbol").asText())
                || !payload.path("bars").isArray()) return false;
        for (JsonNode row : payload.path("bars")) {
            long close = row.path("ct").asLong(-1);
            if (close <= start || close > end) continue;
            if (!row.path("h").isNumber() || !row.path("l").isNumber() || !row.path("c").isNumber()) return false;
            out.add(new ForecastAccuracyTracker.ObservedBar(close, row.path("h").doubleValue(),
                    row.path("l").doubleValue(), row.path("c").doubleValue(), true));
        }
        return true;
    }

    private Path liveDashboard() throws IOException {
        return DashboardGeneration.active(outputDir, outputDir.resolve("runs/live_latest/dashboard_data"));
    }

    private boolean current(Path pinned, String run) throws IOException {
        return pinned.equals(liveDashboard()) && validRun(read(pinned.resolve("manifest.json")), run);
    }

    private static boolean validRun(JsonNode doc, String run) {
        return run != null && !run.isBlank() && run.equals(doc.path("runId").asText())
                && REAL.equals(doc.path("tickProvenance").asText());
    }

    private static JsonNode read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 8 * 1024 * 1024L) {
            return JsonYamlUtils.jsonMapper().createObjectNode();
        }
        JsonNode root = JsonYamlUtils.jsonMapper().readTree(file.toFile());
        return root != null ? root : JsonYamlUtils.jsonMapper().createObjectNode();
    }

    private static String scopeHash(String id) {
        return java.util.HexFormat.of().formatHex(CryptoHashUtils.sha256Bytes(
                id.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    // These are the existing Beijing-time briefing buckets, not exchange holiday/settlement schedules.
    static long briefingEnd(long issuedMs, String session) {
        var now = Instant.ofEpochMilli(issuedMs).atZone(BEIJING);
        if (!SessionBriefingService.inferCurrentSessionCode(now.toInstant()).equals(session)) return issuedMs;
        int endHour = switch (session) {
            case "ASIA" -> 14;
            case "LONDON" -> 19;
            default -> 6;
        };
        var close = now.with(LocalTime.of(endHour, 0));
        if (!close.isAfter(now)) close = close.plusDays(1);
        return close.toInstant().toEpochMilli();
    }
}
