package com.quant.alpharsix.server.service;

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
import java.util.List;
import java.util.Map;

final class ForecastRuntimeService {
    private static final long MINUTE_MS = 60_000;
    private static final long MAX_SNAPSHOT_AGE_MS = 2 * MINUTE_MS;
    private static final long CALENDAR_CAPTURE_WINDOW_MS = 30 * MINUTE_MS;
    private static final int MAX_EVENTS_PER_SYMBOL = 4;
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final String REAL = "REAL_MT5_TICKS";
    private final Path liveDashboard;
    private final ForecastAccuracyTracker tracker;

    ForecastRuntimeService(Path outputDir) {
        liveDashboard = outputDir.resolve("runs/live_latest/dashboard_data");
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
        record(forecast, registry.find(forecast.symbol()), issuedMs, end,
                "SESSION_BRIEFING", session, "SESSION", "briefing:" + scopeHash(id), liveManifest());
    }

    void onLiveRefresh(String runId, List<String> symbols, InstrumentRegistry registry,
                       MacroFactorService macro, List<CalendarItem> calendar, long nowMs) throws IOException {
        JsonNode manifest = liveManifest();
        if (!validRun(manifest, runId)) return;
        tracker.settle(nowMs, forecast -> observedBars(manifest, forecast, nowMs));
        List<CalendarItem> upcoming = calendar.stream()
                .filter(e -> "HIGH".equalsIgnoreCase(e.importance()) && !"TEMPLATE".equalsIgnoreCase(e.source()))
                .filter(e -> e.eventUtcMs() > nowMs && e.eventUtcMs() - nowMs <= CALENDAR_CAPTURE_WINDOW_MS)
                .sorted(Comparator.comparingLong(CalendarItem::eventUtcMs)).toList();
        if (upcoming.isEmpty()) return;
        var macroContext = macro.peekCachedContext();
        for (String symbol : symbols) {
            var events = upcoming.stream().filter(e -> e.affectedSymbols().contains(symbol))
                    .limit(MAX_EVENTS_PER_SYMBOL).toList();
            if (events.isEmpty()) continue;
            var forecast = DirectionalForecastSynthesizer.fromDashboardContext(
                    liveDashboard, symbol, nowMs, macro, macroContext, calendar);
            for (CalendarItem event : events) {
                for (int horizon : new int[]{15, 60, 240}) {
                    String scope = "calendar:" + scopeHash(event.eventId()) + ":" + event.eventUtcMs() + ":" + horizon;
                    record(forecast, registry.find(symbol), nowMs, event.eventUtcMs() + horizon * MINUTE_MS,
                            "CALENDAR_OUTLOOK", SessionBriefingService.inferCurrentSessionCode(Instant.ofEpochMilli(nowMs)),
                            event.category(), scope, manifest);
                }
            }
        }
    }

    private void record(DirectionalForecastSynthesizer.Forecast source, InstrumentSpec spec, long nowMs,
                        long endMs, String sourceType, String session, String eventType, String scope,
                        JsonNode manifest) throws IOException {
        if (source == null || spec == null || source.sourceMidprice() == null
                || !spec.symbol().equals(source.symbol()) || !"READY".equals(source.status())
                || !REAL.equals(source.tickProvenance()) || !validRun(manifest, source.runId())
                || source.asOfUtcMs() > nowMs || nowMs - source.asOfUtcMs() > MAX_SNAPSHOT_AGE_MS
                || endMs - nowMs < MINUTE_MS || endMs - nowMs > 24 * 60 * MINUTE_MS) {
            return;
        }
        // Capture the observed spread from the same symbol, timestamp and publication as the forecast.
        JsonNode matrix = read(liveDashboard.resolve("matrix_snapshots.json"));
        if (!validRun(matrix, source.runId())) return;
        JsonNode snapshot = matrix.path("latestBySymbol").path(spec.symbol());
        if (!REAL.equals(snapshot.path("tickProvenance").asText())
                || snapshot.path("utcMs").asLong(-1) != source.asOfUtcMs()
                || !snapshot.path("spreadPips").isNumber()) {
            return;
        }
        tracker.record(new ForecastAccuracyTracker.Forecast(spec.symbol(), nowMs, endMs - nowMs,
                source.sourceMidprice(), snapshot.path("spreadPips").doubleValue(), spec.defaultSlippageNormalPips(),
                spec.pipSize(), source.bias(), source.probBull(), source.probBear(), source.probChop(),
                source.keyResistance(), source.keySupport(), sourceType, session, eventType, "QUANT_V1"), scope);
    }

    private List<ForecastAccuracyTracker.ObservedBar> observedBars(JsonNode manifest,
            ForecastAccuracyTracker.Forecast forecast, long nowMs) {
        try {
            if (!REAL.equals(manifest.path("tickProvenance").asText())) return List.of();
            long start = forecast.createdAtUtcMs();
            long end = Math.min(nowMs, Math.addExact(start, forecast.evalHorizonMs()));
            String run = manifest.path("runId").asText();
            if (end <= start || !validRun(liveManifest(), run)) return List.of();
            JsonNode matrix = read(liveDashboard.resolve("matrix_snapshots.json"));
            if (!validRun(matrix, run) || !REAL.equals(matrix.path("latestBySymbol")
                    .path(forecast.symbol()).path("tickProvenance").asText())) return List.of();
            Path symbol = SafePathUtils.resolveInside(liveDashboard, forecast.symbol());
            List<ForecastAccuracyTracker.ObservedBar> out = new ArrayList<>();
            long completeOpen = start + Math.floorMod(-start, MINUTE_MS);
            long completeClose = end - Math.floorMod(end, MINUTE_MS);
            if (completeOpen >= completeClose) return List.of();
            for (Instant day = Instant.ofEpochMilli(completeOpen).truncatedTo(ChronoUnit.DAYS);
                    day.toEpochMilli() < completeClose; day = day.plus(1, ChronoUnit.DAYS)) {
                Path file = symbol.resolve("MICRO_bars_" + UtcFormatters.UTC_DAY.format(day) + ".json");
                if (!appendBars(out, read(file), run, forecast.symbol(), start, end)) return List.of();
            }
            return validRun(liveManifest(), run) ? List.copyOf(out) : List.of();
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

    private JsonNode liveManifest() throws IOException {
        return read(liveDashboard.resolve("manifest.json"));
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
