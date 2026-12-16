package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.datasource.OutboundHttpClientFactory;
import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.backtest.metrics.DirectionalForecastSynthesizer;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Macroeconomic & Gold-Moving Event Calendar Service.
 * - Persists canonically to <tickDir>/news_calendar.csv (100% compatible with NewsCalendarCsvReader)
 * - Supports full CRUD, free public calendar feed sync (ForexFactory weekly JSON), and standard US macro schedule seeding
 * - Computes strictly causal Indicator x Calendar pre-event outlook (linking live indicators_radar.json & matrix_snapshots.json)
 */
public final class EconomicCalendarService {
    private static final ObjectMapper MAPPER = com.quant.alpharsix.ai.util.JsonYamlMappers.json();
    private static final ZoneId NY_ZONE = ZoneId.of("America/New_York");
    private static final DateTimeFormatter UTC_DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    private static final Pattern NUMBER_PATTERN = Pattern.compile("[-+]?\\d+(?:[.,]\\d+)?");

    private static final String CSV_HEADER =
            "event_id,utc_time,currency,country,importance,event_name,actual,forecast,previous,category,gold_impact_mode,source,notes";

    public record CalendarItem(
            String eventId,
            long eventUtcMs,
            String eventUtcIso,
            String currency,
            String country,
            String importance,
            String eventName,
            String actual,
            String forecast,
            String previous,
            String category,
            String goldImpactMode,
            String goldSensitivity,
            String surpriseDirection,
            long blackoutStartUtcMs,
            long blackoutEndUtcMs,
            List<String> affectedSymbols,
            String source,
            String notes
    ) {}

    public record CalendarUpsertRequest(
            String eventId,
            long eventUtcMs,
            String eventUtcIso,
            String currency,
            String country,
            String importance,
            String eventName,
            String actual,
            String forecast,
            String previous,
            String category,
            String goldImpactMode,
            String source,
            String notes
    ) {}

    private final Path calendarCsvPath;
    private final int blackoutBeforeSec;
    private final int blackoutAfterSec;
    private final OutboundHttpClientFactory httpFactory;
    // The MT5 bridge emits a calendar refresh every 30 minutes.
    private static final long MT5_CALENDAR_MAX_AGE_MS = 45 * 60_000L;
    private final CalendarRules rules;
    private final CalendarImpactBaseline impactBaseline;
    private final Mt5LocalQuoteStore mt5LocalQuoteStore;

    public EconomicCalendarService(Path tickDir, int blackoutBeforeSec, int blackoutAfterSec) {
        this(tickDir, blackoutBeforeSec, blackoutAfterSec, new OutboundHttpClientFactory(), null);
    }

    public EconomicCalendarService(
            Path tickDir,
            int blackoutBeforeSec,
            int blackoutAfterSec,
            OutboundHttpClientFactory httpFactory
    ) {
        this(tickDir, blackoutBeforeSec, blackoutAfterSec, httpFactory, null);
    }

    public EconomicCalendarService(
            Path tickDir,
            int blackoutBeforeSec,
            int blackoutAfterSec,
            OutboundHttpClientFactory httpFactory,
            Mt5LocalQuoteStore mt5LocalQuoteStore
    ) {
        this(tickDir, blackoutBeforeSec, blackoutAfterSec, httpFactory, mt5LocalQuoteStore, CalendarRules.loadDefault());
    }

    public EconomicCalendarService(Path tickDir, int blackoutBeforeSec, int blackoutAfterSec,
                                   OutboundHttpClientFactory httpFactory, Mt5LocalQuoteStore mt5LocalQuoteStore,
                                   CalendarRules rules) {
        this.rules = rules;
        this.impactBaseline = CalendarImpactBaseline.loadDefault();
        this.calendarCsvPath = tickDir.resolve("news_calendar.csv");
        this.blackoutBeforeSec = Math.max(60, blackoutBeforeSec);
        this.blackoutAfterSec = Math.max(60, blackoutAfterSec);
        this.httpFactory = httpFactory != null ? httpFactory : new OutboundHttpClientFactory();
        this.mt5LocalQuoteStore = mt5LocalQuoteStore;
    }

    public Path calendarCsvPath() {
        return calendarCsvPath;
    }

    public synchronized List<CalendarItem> listEvents(InstrumentRegistry registry, boolean bootstrapIfMissing) throws IOException {
        if (!Files.exists(calendarCsvPath) && bootstrapIfMissing) {
            seedStandardMacroSchedule(registry, Instant.now());
        }
        return loadRawRecords(registry);
    }

    /** A missing direct source is unknown, not an affirmative quiet calendar. */
    public synchronized List<CalendarItem> listForecastEvents(InstrumentRegistry registry) throws IOException {
        return Files.isRegularFile(calendarCsvPath) ? listEvents(registry, false) : null;
    }

    public synchronized CalendarItem upsertEvent(CalendarUpsertRequest req, InstrumentRegistry registry) throws IOException {
        if (req == null || req.eventName() == null || req.eventName().isBlank()) {
            throw new IllegalArgumentException("事件名称不能为空");
        }
        long utcMs = resolveUtcMs(req.eventUtcMs(), req.eventUtcIso());
        String id = (req.eventId() == null || req.eventId().isBlank())
                ? ("EVT_" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT))
                : sanitizeId(req.eventId());
        String currency = normUpper(req.currency(), "USD");
        String country = (req.country() == null || req.country().isBlank()) ? defaultCountryForCurrency(currency) : req.country().trim();
        String importance = normImportance(req.importance());
        String name = req.eventName().trim();
        String actual = safeStr(req.actual());
        String forecast = safeStr(req.forecast());
        String previous = safeStr(req.previous());
        String category = (req.category() == null || req.category().isBlank())
                ? inferCategory(name) : req.category().trim().toUpperCase(Locale.ROOT);
        String goldImpactMode = (req.goldImpactMode() == null || req.goldImpactMode().isBlank())
                ? inferGoldImpactMode(category, name) : req.goldImpactMode().trim().toUpperCase(Locale.ROOT);
        String source = (req.source() == null || req.source().isBlank()) ? "MANUAL" : req.source().trim().toUpperCase(Locale.ROOT);
        String notes = safeStr(req.notes());

        CalendarItem item = buildItem(id, utcMs, currency, country, importance, name, actual, forecast, previous, category, goldImpactMode, source, notes, registry);
        List<CalendarItem> all = new ArrayList<>(loadRawRecords(registry));
        boolean replaced = false;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).eventId().equals(id)) {
                all.set(i, item);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            all.add(item);
        }
        all.sort(Comparator.comparingLong(CalendarItem::eventUtcMs));
        saveAllAtomic(all);
        return item;
    }

    public synchronized boolean deleteEvent(String eventId, InstrumentRegistry registry) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId cannot be blank");
        }
        List<CalendarItem> all = new ArrayList<>(loadRawRecords(registry));
        boolean removed = all.removeIf(e -> e.eventId().equals(eventId.trim()));
        if (removed) {
            saveAllAtomic(all);
        }
        return removed;
    }

    /**
     * Generates recurring gold-moving US/global macro schedule (NFP, CPI, FOMC, Core PCE, Initial Jobless Claims, PMI, ADP, Retail Sales)
     * for the current & next month without overwriting MANUAL or SYNC_FF records.
     */
    public synchronized Map<String, Object> seedStandardMacroSchedule(InstrumentRegistry registry, Instant now) throws IOException {
        List<CalendarItem> existing = new ArrayList<>(loadRawRecords(registry));
        Set<String> existingDayCat = new HashSet<>();
        Set<String> existingIds = new HashSet<>();
        for (CalendarItem e : existing) {
            existingIds.add(e.eventId());
            if (!"TEMPLATE".equals(e.source())) existingDayCat.add(templateDedupeKey(e));
        }

        List<CalendarItem> candidates = generateStandardMacroTemplates(now, registry);
        Set<String> currentIds = candidates.stream().map(CalendarItem::eventId).collect(java.util.stream.Collectors.toSet());
        // Remove obsolete legacy guesses, so a stale third-Wednesday FOMC cannot survive upgrades.
        existing.removeIf(e -> "TEMPLATE".equals(e.source()) &&
                (!currentIds.contains(e.eventId()) || existingDayCat.contains(templateDedupeKey(e))));
        int added = 0;
        for (CalendarItem cand : candidates) {
            String key = templateDedupeKey(cand);
            if (!existingIds.contains(cand.eventId()) && !existingDayCat.contains(key)) {
                existing.add(cand);
                existingIds.add(cand.eventId());
                added++;
            }
        }
        existing.sort(Comparator.comparingLong(CalendarItem::eventUtcMs));
        saveAllAtomic(existing);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("seeded", true);
        resp.put("addedCount", added);
        resp.put("totalCount", existing.size());
        resp.put("csvPath", calendarCsvPath.toString());
        return resp;
    }

    private static String templateDedupeKey(CalendarItem item) {
        return UTC_DAY_FMT.format(Instant.ofEpochMilli(item.eventUtcMs())) + "|" + item.currency() + "|" + item.category();
    }

    /**
     * Syncs upcoming 2 weeks of economic events from ForexFactory free public JSON feed (zero API key).
     * Preserves all user MANUAL entries and optionally seeds standard macro templates if feed is unreachable.
     */
    public synchronized Map<String, Object> syncFromPublicFeed(InstrumentRegistry registry, boolean fallbackToSeed) throws IOException {
        return syncFromConfiguredSources(registry, ExternalSourcesConfig.builtInDefaults(), fallbackToSeed, null);
    }

    public synchronized Map<String, Object> syncFromConfiguredSources(
            InstrumentRegistry registry,
            ExternalSourcesConfig extCfg,
            Boolean overrideFallbackToSeed,
            BiConsumer<String, String> onAutoSwitch
    ) throws IOException {
        long t0 = System.currentTimeMillis();
        ExternalSourcesConfig cfg = extCfg != null ? extCfg : ExternalSourcesConfig.builtInDefaults();
        ExternalSourcesConfig.CalendarSourcesConfig calCfg = cfg.getCalendar();
        boolean fallbackToSeed = overrideFallbackToSeed != null
                ? overrideFallbackToSeed
                : calCfg.isFallbackToSeedOnFailure();

        ExternalSourcesConfig.CalendarSourceEntry primary = calCfg.findSource(calCfg.getActiveSourceId());
        if (primary == null || !primary.isEnabled()) {
            primary = calCfg.getSources().stream().filter(ExternalSourcesConfig.CalendarSourceEntry::isEnabled).findFirst().orElse(null);
        }

        List<ExternalSourcesConfig.CalendarSourceEntry> attemptOrder = new ArrayList<>();
        if (primary != null) {
            attemptOrder.add(primary);
        }
        if (calCfg.isAutoSwitchEnabled()) {
            for (ExternalSourcesConfig.CalendarSourceEntry s : calCfg.getSources()) {
                if (s.isEnabled() && (primary == null || !s.getId().equalsIgnoreCase(primary.getId()))) {
                    attemptOrder.add(s);
                }
            }
        }

        List<CalendarItem> fetched = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        ExternalSourcesConfig.CalendarSourceEntry usedSource = primary;
        boolean failoverOccurred = false;

        for (ExternalSourcesConfig.CalendarSourceEntry candidate : attemptOrder) {
            String apiKey = cfg.resolveSecret("calendar:" + candidate.getId(), candidate.getApiKeyEnv());
            List<String> srcErrors = new ArrayList<>();
            List<CalendarItem> srcFetched = fetchFromCalendarSource(candidate, apiKey, registry, srcErrors);
            if (!srcFetched.isEmpty()) {
                fetched = srcFetched;
                usedSource = candidate;
                if (primary != null && !candidate.getId().equalsIgnoreCase(primary.getId())) {
                    failoverOccurred = true;
                    if (onAutoSwitch != null && !"MT5_LOCAL".equals(primary.getType())) {
                        try {
                            onAutoSwitch.accept(candidate.getId(),
                                    "财经日历主源 " + primary.getName() + " 拉取失败，自动切换至 " + candidate.getName());
                        } catch (Exception ignored) {}
                    }
                }
                break;
            }
            errors.addAll(srcErrors);
        }

        if (fetched.isEmpty()) {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("synced", false);
            resp.put("sourceId", usedSource != null ? usedSource.getId() : "");
            resp.put("provider", usedSource != null ? usedSource.getName() : "ForexFactoryPublicJSON");
            resp.put("fetchedCount", 0);
            resp.put("errors", errors);
            resp.put("failoverOccurred", false);
            resp.put("elapsedMs", System.currentTimeMillis() - t0);
            if (fallbackToSeed) {
                Map<String, Object> seedRes = seedStandardMacroSchedule(registry, Instant.now());
                resp.put("fallbackSeeded", true);
                resp.put("addedCount", seedRes.get("addedCount"));
                resp.put("totalCount", seedRes.get("totalCount"));
            }
            return resp;
        }

        // Replace provisional fallback rows on successful real synchronization.
        List<CalendarItem> existing = new ArrayList<>(loadRawRecords(registry));
        existing.removeIf(e -> "TEMPLATE".equals(e.source()));
        Map<String, Integer> idIndex = new HashMap<>();
        for (int i = 0; i < existing.size(); i++) {
            idIndex.put(existing.get(i).eventId(), i);
        }

        int added = 0;
        int updated = 0;
        for (CalendarItem item : fetched) {
            Integer idx = idIndex.get(item.eventId());
            if (idx != null) {
                CalendarItem old = existing.get(idx);
                if (!"MANUAL".equalsIgnoreCase(old.source())) {
                    boolean sameSource = item.source().equals(old.source());
                    String mergedActual = !item.actual().isBlank() ? item.actual() : sameSource ? old.actual() : "";
                    String mergedForecast = !item.forecast().isBlank() ? item.forecast() : sameSource ? old.forecast() : "";
                    String mergedPrev = !item.previous().isBlank() ? item.previous() : sameSource ? old.previous() : "";
                    existing.set(idx, buildItem(
                            item.eventId(), item.eventUtcMs(), item.currency(), item.country(),
                            item.importance(), item.eventName(), mergedActual, mergedForecast, mergedPrev,
                            item.category(), item.goldImpactMode(), item.source(),
                            item.notes(), registry));
                    updated++;
                }
            } else {
                existing.add(item);
                idIndex.put(item.eventId(), existing.size() - 1);
                added++;
            }
        }

        existing.sort(Comparator.comparingLong(CalendarItem::eventUtcMs));
        saveAllAtomic(existing);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("synced", true);
        resp.put("sourceId", usedSource != null ? usedSource.getId() : "");
        resp.put("provider", usedSource != null ? usedSource.getName() : "ForexFactoryPublicJSON");
        resp.put("failoverOccurred", failoverOccurred);
        resp.put("fetchedCount", fetched.size());
        resp.put("addedCount", added);
        resp.put("updatedCount", updated);
        resp.put("totalCount", existing.size());
        resp.put("errors", errors);
        resp.put("elapsedMs", System.currentTimeMillis() - t0);
        return resp;
    }

    /**
     * Strictly causal Pre-Event & Post-Event Indicator x Calendar Outlook synthesizer.
     * Combines current multi-timeframe technical indicators (EMA, MACD, RSI, KDJ, BOLL squeeze, VPVR POC/VAH/VAL, Alpharsix)
     * with upcoming/selected macro event metadata to anticipate gold/FX direction and risk scenarios.
     */
    public Map<String, Object> buildIndicatorLinkageOutlook(
            String rawSymbol,
            String requestedEventId,
            Path dashboardDataDir,
            InstrumentRegistry registry,
            long nowUtcMs
    ) throws IOException {
        return buildIndicatorLinkageOutlook(rawSymbol, requestedEventId, dashboardDataDir, registry, nowUtcMs, null);
    }

    public Map<String, Object> buildIndicatorLinkageOutlook(
            String rawSymbol, String requestedEventId, Path dashboardDataDir, InstrumentRegistry registry,
            long nowUtcMs, MacroFactorService macroService
    ) throws IOException {
        String symbol = (rawSymbol == null || rawSymbol.isBlank()) ? "" : rawSymbol.trim().toUpperCase(Locale.ROOT);
        InstrumentSpec spec = symbol.isEmpty() ? null : registry.find(symbol);
        if (spec == null) {
            spec = registry.find("XAUUSD");
            if (spec == null) {
                spec = registry.all().stream().findFirst()
                        .orElseThrow(() -> new IllegalStateException("InstrumentRegistry is empty"));
            }
            symbol = spec.symbol();
        }

        List<CalendarItem> allEvents = listEvents(registry, false);
        final String targetSym = symbol;
        List<CalendarItem> symEvents = allEvents.stream()
                .filter(e -> e.affectedSymbols().contains(targetSym))
                .toList();

        // Pick target event: requestedEventId > nearest upcoming HIGH event > nearest upcoming any event > latest past HIGH event
        CalendarItem targetEvent = null;
        if (requestedEventId != null && !requestedEventId.isBlank()) {
            targetEvent = allEvents.stream().filter(e -> e.eventId().equals(requestedEventId.trim())).findFirst().orElse(null);
        }
        if (targetEvent == null) {
            targetEvent = symEvents.stream()
                    .filter(e -> e.eventUtcMs() >= nowUtcMs - 3600_000L && "HIGH".equalsIgnoreCase(e.importance()))
                    .findFirst()
                    .orElse(null);
        }
        if (targetEvent == null) {
            targetEvent = symEvents.stream()
                    .filter(e -> e.eventUtcMs() >= nowUtcMs - 3600_000L)
                    .findFirst()
                    .orElse(symEvents.isEmpty() ? null : symEvents.get(symEvents.size() - 1));
        }

        // Load active indicators_radar.json and matrix_snapshots.json (strictly current state, zero future data)
        Map<String, Map<String, Object>> symRadar = loadSymbolRadar(dashboardDataDir, symbol);
        Map<String, Object> latestMatrixSnap = loadSymbolLatestMatrix(dashboardDataDir, symbol);

        // Score multi-timeframe technical posture
        Map<String, Integer> tfWeights = Map.of(
                "D1", 20, "H4", 22, "H1", 20, "M30", 12, "M15", 10, "M10", 6, "M5", 5, "MICRO", 5
        );
        double weightedScore = 0.0;
        double weightSum = 0.0;
        List<String> squeezeTfs = new ArrayList<>();
        List<String> overboughtTfs = new ArrayList<>();
        List<String> oversoldTfs = new ArrayList<>();
        List<Map<String, Object>> tfBreakdown = new ArrayList<>();

        for (String tf : List.of("D1", "H4", "H1", "M30", "M15", "M10", "M5", "MICRO")) {
            Map<String, Object> cell = symRadar.get(tf);
            if (cell == null) continue;
            int w = tfWeights.getOrDefault(tf, 5);
            String emaAlign = String.valueOf(cell.getOrDefault("emaAlignment", "MIXED"));
            double macdHist = toDouble(cell.get("macdHist"), 0.0);
            double rsi = toDouble(cell.get("rsi14"), 50.0);
            boolean sqz = Boolean.TRUE.equals(cell.get("bollSqueeze"));
            String alpharsix = String.valueOf(cell.getOrDefault("alpharsix", "NORMAL_MOMENTUM"));
            String dir = String.valueOf(cell.getOrDefault("dir", "NEUTRAL"));

            double tfScore = 0.0;
            if ("BULL_ALIGNED".equals(emaAlign)) tfScore += 45.0;
            else if ("BEAR_ALIGNED".equals(emaAlign)) tfScore -= 45.0;
            if (macdHist > 0) tfScore += 20.0;
            else if (macdHist < 0) tfScore -= 20.0;
            if ("BULLISH".equals(dir)) tfScore += 25.0;
            else if ("BEARISH".equals(dir)) tfScore -= 25.0;
            if (rsi > 55 && rsi < 75) tfScore += 10.0;
            else if (rsi < 45 && rsi > 25) tfScore -= 10.0;

            weightedScore += tfScore * w;
            weightSum += w;

            if (sqz) squeezeTfs.add("MICRO".equals(tf) ? "M1" : tf);
            if (rsi >= 70.0) overboughtTfs.add("MICRO".equals(tf) ? "M1" : tf);
            if (rsi <= 30.0) oversoldTfs.add("MICRO".equals(tf) ? "M1" : tf);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("timeframe", tf);
            row.put("close", toDouble(cell.get("close"), 0.0));
            row.put("emaAlignment", emaAlign);
            row.put("macdHist", macdHist);
            row.put("rsi14", rsi);
            row.put("kdjJ", toDouble(cell.get("kdjJ"), 50.0));
            row.put("bollSqueeze", sqz);
            row.put("bollWidthPct", toDouble(cell.get("bollWidthPct"), 0.0));
            row.put("pocPrice", toDouble(cell.get("pocPrice"), 0.0));
            row.put("vahPrice", toDouble(cell.get("vahPrice"), 0.0));
            row.put("valPrice", toDouble(cell.get("valPrice"), 0.0));
            row.put("vwap", toDouble(cell.get("vwap"), 0.0));
            row.put("alpharsix", alpharsix);
            row.put("dir", dir);
            tfBreakdown.add(row);
        }

        int techScore = weightSum > 0 ? (int) Math.round(weightedScore / weightSum) : 0;
        String techBias = techScore >= 25 ? "BULLISH" : (techScore <= -25 ? "BEARISH" : "NEUTRAL");
        var synthesis = DirectionalForecastSynthesizer.fromDashboardContext(
                dashboardDataDir, symbol, nowUtcMs, macroService,
                macroService == null ? Map.of() : macroService.peekCachedContext(),
                Files.exists(calendarCsvPath) ? allEvents : null);
        // Legacy unversioned fixtures keep their display fields; a versioned publication uses shared synthesis.
        if (synthesis.asOfUtcMs() > 0 || Files.isRegularFile(dashboardDataDir.resolve("manifest.json"))) {
            techScore = (int) Math.round(synthesis.score());
            techBias = synthesis.bias();
        }
        String techBiasLabel;
        if (techScore >= 40) techBiasLabel = overboughtTfs.size() >= 2 ? "多头强势（高位超买防利好兑现回撤）" : "多头多周期顺势共振";
        else if (techScore >= 18) techBiasLabel = "温和偏多结构";
        else if (techScore <= -40) techBiasLabel = oversoldTfs.size() >= 2 ? "空头强势（低位超卖防利空出尽反抽）" : "空头多周期顺势共振";
        else if (techScore <= -18) techBiasLabel = "温和偏空结构";
        else techBiasLabel = squeezeTfs.isEmpty() ? "多空分歧震荡区间" : "低波收口蓄势（变盘临界）";

        // Key reference price levels from H1 (primary intraday structure) falling back to M15 / MICRO
        Map<String, Object> refCell = symRadar.getOrDefault("H1", symRadar.getOrDefault("M15", symRadar.get("MICRO")));
        Map<String, Object> microCell = symRadar.getOrDefault("MICRO", refCell);
        double livePrice = microCell != null ? toDouble(microCell.get("close"), 0.0) : 0.0;
        double poc = refCell != null ? toDouble(refCell.get("pocPrice"), 0.0) : 0.0;
        double vah = refCell != null ? toDouble(refCell.get("vahPrice"), 0.0) : 0.0;
        double val = refCell != null ? toDouble(refCell.get("valPrice"), 0.0) : 0.0;
        double vwap = refCell != null ? toDouble(refCell.get("vwap"), 0.0) : 0.0;
        double bollUp = refCell != null ? toDouble(refCell.get("bollUpper"), 0.0) : 0.0;
        double bollLow = refCell != null ? toDouble(refCell.get("bollLower"), 0.0) : 0.0;

        int overallAlign = latestMatrixSnap != null ? (int) toDouble(latestMatrixSnap.get("overallAlignmentScore"), 0) : 0;
        int macroAlign = latestMatrixSnap != null ? (int) toDouble(latestMatrixSnap.get("macroAlignmentScore"), 0) : 0;
        int intradayAlign = latestMatrixSnap != null ? (int) toDouble(latestMatrixSnap.get("intradayAlignmentScore"), 0) : 0;
        boolean haltActive = latestMatrixSnap != null && Boolean.TRUE.equals(latestMatrixSnap.get("executionHaltActive"));

        Map<String, Object> keyLevels = new LinkedHashMap<>();
        keyLevels.put("livePrice", livePrice);
        keyLevels.put("vahResistance", vah);
        keyLevels.put("pocPivot", poc);
        keyLevels.put("valSupport", val);
        keyLevels.put("vwap", vwap);
        keyLevels.put("bollUpper", bollUp);
        keyLevels.put("bollLower", bollLow);
        keyLevels.put("priceVsPocPct", (poc > 0 && livePrice > 0) ? Math.round(((livePrice - poc) / poc) * 10000.0) / 100.0 : 0.0);

        boolean template = targetEvent != null && "TEMPLATE".equals(targetEvent.source());
        List<Map<String, Object>> scenarios = template ? List.of() : buildScenarios(
                spec, targetEvent, techScore, techBias, squeezeTfs, overboughtTfs, oversoldTfs,
                livePrice, poc, vah, val);

        Map<String, Object> postEventVerdict = buildPostEventVerdict(spec, targetEvent, techBias, nowUtcMs);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("symbol", symbol);
        result.put("forecastSynthesis", synthesis);
        result.put("generatedAtUtcMs", nowUtcMs);
        result.put("hasLiveIndicatorData", !tfBreakdown.isEmpty());
        result.put("targetEvent", targetEvent);
        result.put("eventPhase", template ? "TEMPLATE" : targetEvent != null ? computeEventPhase(targetEvent, nowUtcMs) : "NONE");
        result.put("countdownSec", !template && targetEvent != null ? (targetEvent.eventUtcMs() - nowUtcMs) / 1000L : null);
        LocalDate tokyoToday = Instant.ofEpochMilli(nowUtcMs).atZone(ZoneId.of("Asia/Tokyo")).toLocalDate();
        result.put("meetingsWithoutReleaseTime", spec.affectedNewsCurrencies().contains("JPY")
                ? rules.untimedMeetings().stream()
                    .filter(m -> !m.date().isBefore(tokyoToday) && !m.date().isAfter(tokyoToday.plusDays(62)))
                    .map(m -> Map.of("bank", m.bank(), "localDate", m.date().toString(), "zone", "Asia/Tokyo"))
                    .toList()
                : List.of());
        result.put("technicalBiasScore", techScore);
        result.put("technicalBias", techBias);
        result.put("technicalBiasLabel", techBiasLabel);
        result.put("overallAlignmentScore", overallAlign);
        result.put("macroAlignmentScore", macroAlign);
        result.put("intradayAlignmentScore", intradayAlign);
        result.put("executionHaltActive", haltActive || "HALT".equals(synthesis.status()));
        result.put("squeezeTimeframes", squeezeTfs);
        result.put("overboughtTimeframes", overboughtTfs);
        result.put("oversoldTimeframes", oversoldTfs);
        result.put("keyLevels", keyLevels);
        result.put("timeframeBreakdown", tfBreakdown);
        result.put("scenarios", scenarios);
        result.put("postEventVerdict", postEventVerdict);
        result.put("historicalImpact", impactBaseline.lookup(targetEvent, spec, nowUtcMs));
        return result;
    }

    private List<Map<String, Object>> buildScenarios(
            InstrumentSpec spec,
            CalendarItem ev,
            int techScore,
            String techBias,
            List<String> squeezeTfs,
            List<String> overboughtTfs,
            List<String> oversoldTfs,
            double livePrice,
            double poc,
            double vah,
            double val
    ) {
        String symbol = spec.symbol();
        String assetLabel = spec.assetClass() == AssetClass.METAL ? "贵金属 (" + symbol + ")" : symbol;
        double pipSize = spec.pipSize();
        int decimals = pipSize >= 0.05 ? 2 : (pipSize >= 0.005 ? 3 : 5);
        String evName = ev != null ? ev.eventName() : "即将公布的核心宏观数据";
        String bullTrigger = scenarioTrigger(spec, ev, MarketDirection.BULLISH);
        String bearTrigger = scenarioTrigger(spec, ev, MarketDirection.BEARISH);

        // Scenario 1: Bullish catalyst
        String bullTag;
        String bullAction;
        if ("BULLISH".equals(techBias) && overboughtTfs.size() >= 2) {
            bullTag = "高位利好防冲高回落";
            bullAction = String.format(Locale.ROOT,
                    "当前 %s 偏多但 %s 已超买；若「%s」触发利多，警惕脉冲突破 VAH(%s) 后获利回吐，避免第一时间追高，等待黑窗结束回踩确认。",
                    assetLabel, String.join("/", overboughtTfs), evName, fmtPrice(vah, decimals));
        } else if ("BULLISH".equals(techBias) || !squeezeTfs.isEmpty()) {
            bullTag = "顺势共振加速看涨";
            bullAction = String.format(Locale.ROOT,
                    "技术面评分 %+d%s；若数据利多，极易引发向上单边爆发，重点观察站稳 POC(%s) 并突破 VAH(%s) 后的延续趋势。",
                    techScore, squeezeTfs.isEmpty() ? "" : " 且 " + String.join("/", squeezeTfs) + " 布林带收口蓄势",
                    fmtPrice(poc, decimals), fmtPrice(vah, decimals));
        } else if ("BEARISH".equals(techBias) && oversoldTfs.size() >= 2) {
            bullTag = "超卖空头回补急拉";
            bullAction = String.format(Locale.ROOT,
                    "当前 %s 处于超卖区 (%s)；一旦数据利多极易触发空头回补 V 型反抽，首目标回归 H1 POC(%s)，次目标 VAH(%s)。",
                    assetLabel, String.join("/", oversoldTfs), fmtPrice(poc, decimals), fmtPrice(vah, decimals));
        } else {
            bullTag = "逆势反弹测试阻力";
            bullAction = String.format(Locale.ROOT,
                    "当前中大周期仍偏弱 (%+d)，数据利多更可能先表现为向 POC(%s) 的修复反弹，需观察 H1 是否重新翻为多头排列。",
                    techScore, fmtPrice(poc, decimals));
        }

        // Scenario 2: Bearish catalyst
        String bearTag;
        String bearAction;
        if ("BEARISH".equals(techBias) && oversoldTfs.size() >= 2) {
            bearTag = "低位利空防卖事实反抽";
            bearAction = String.format(Locale.ROOT,
                    "当前 %s 已在 %s 深度超卖；若数据利空先下探 VAL(%s)，需高度警惕下影线扫损后“利空出尽”反抽，切忌低位盲目追空。",
                    assetLabel, String.join("/", oversoldTfs), fmtPrice(val, decimals));
        } else if ("BEARISH".equals(techBias) || !squeezeTfs.isEmpty()) {
            bearTag = "顺势破位加速下探";
            bearAction = String.format(Locale.ROOT,
                    "技术面评分 %+d%s；若数据利空，空头动能将与基本面共振，跌破 VAL(%s) 后下方空间打开，注意跟踪 H1/H4 趋势延续。",
                    techScore, squeezeTfs.isEmpty() ? "" : " 且 " + String.join("/", squeezeTfs) + " 收口蓄势",
                    fmtPrice(val, decimals));
        } else if ("BULLISH".equals(techBias) && overboughtTfs.size() >= 2) {
            bearTag = "高位买预期卖事实杀跌";
            bearAction = String.format(Locale.ROOT,
                    "事件前 %s 已拉升超买 (%s)，若数据利空将触发多头踩踏回调，首看回撤 POC(%s)，失守则下看 VAL(%s)。",
                    assetLabel, String.join("/", overboughtTfs), fmtPrice(poc, decimals), fmtPrice(val, decimals));
        } else {
            bearTag = "高位承压回踩支撑";
            bearAction = String.format(Locale.ROOT,
                    "数据利空将压制短线多头，重点检验 VAL(%s) 与现价(%s) 下方筹码承接力，跌破则结构转空。",
                    fmtPrice(val, decimals), fmtPrice(livePrice, decimals));
        }

        // Scenario 3: In-line / Whipsaw Blackout Guard
        int beforeMin = ev != null ? (int) ((ev.eventUtcMs() - ev.blackoutStartUtcMs()) / 60_000L) : blackoutBeforeSec / 60;
        int afterMin = ev != null ? (int) ((ev.blackoutEndUtcMs() - ev.eventUtcMs()) / 60_000L) : blackoutAfterSec / 60;
        String chopAction = String.format(Locale.ROOT,
                "事件前后 [-%d 分钟, +%d 分钟] 引擎将自动触发 HALT 硬风控保护并静默技术指标误报警；若实值接近预期，大概率演化为上下扫损的 HIGH_VOL_CHOP 洗盘，建议等待 M5/M15 收盘确认方向后再跟随。",
                beforeMin, afterMin);

        List<Map<String, Object>> list = new ArrayList<>();
        list.add(Map.of(
                "key", "BULLISH_CATALYST",
                "title", "情景 A · 利多" + symbol,
                "trigger", bullTrigger,
                "verdictTag", bullTag,
                "tone", "bull",
                "analysis", bullAction
        ));
        list.add(Map.of(
                "key", "BEARISH_CATALYST",
                "title", "情景 B · 利空" + symbol,
                "trigger", bearTrigger,
                "verdictTag", bearTag,
                "tone", "bear",
                "analysis", bearAction
        ));
        list.add(Map.of(
                "key", "INLINE_CHOP",
                "title", "情景 C · 符合预期 / 双向扫损风控",
                "trigger", "实值接近预期或分项互相矛盾（如非农强但失业率升）",
                "verdictTag", "黑窗 HALT 保护 · 防双扫",
                "tone", "warn",
                "analysis", chopAction
        ));
        return list;
    }

    private static String scenarioTrigger(InstrumentSpec spec, CalendarItem event, MarketDirection direction) {
        int relation = goldDirectionMultiplier(spec, event);
        if (relation == 0) {
            return direction == MarketDirection.BULLISH ? "价格向上突破当前结构" : "价格向下跌破当前结构";
        }
        boolean sameAsGold = direction.sign() == relation;
        String signal = switch (event.goldImpactMode()) {
            case "NEUTRAL_VOLATILITY" -> sameAsGold ? "措辞偏鸽派" : "措辞偏鹰派";
            case "DIRECT_GOLD" -> sameAsGold ? "实值高于预期" : "实值低于预期";
            default -> sameAsGold ? "实值低于预期" : "实值高于预期";
        };
        return event.currency() + " 事件" + signal + " → "
                + (direction == MarketDirection.BULLISH ? "利多 " : "利空 ") + spec.symbol();
    }

    // The legacy gold catalyst convention treats a stronger event currency as bearish gold.
    private static int goldDirectionMultiplier(InstrumentSpec spec, CalendarItem event) {
        if (event == null) return 0;
        String currency = event.currency();
        if (currency.equalsIgnoreCase(spec.baseCurrency())) return -1;
        if (currency.equalsIgnoreCase(spec.quoteCurrency())) return 1;
        return spec.assetClass() == AssetClass.METAL && ("ALL".equals(currency) || "GEO".equals(currency)) ? 1 : 0;
    }

    private Map<String, Object> buildPostEventVerdict(InstrumentSpec spec, CalendarItem ev, String techBias, long nowUtcMs) {
        if (ev != null && "TEMPLATE".equalsIgnoreCase(ev.source())) {
            return Map.of("published", false, "summary", "当前为兜底日程，建议同步真实日历。");
        }
        if (ev == null || nowUtcMs < ev.eventUtcMs() || ev.actual() == null || ev.actual().isBlank() || "PENDING".equals(ev.surpriseDirection())) {
            return Map.of("published", false, "summary", "该事件尚未公布实值，当前处于事件前指标联动预判阶段。");
        }
        String symbol = spec.symbol();
        String surprise = ev.surpriseDirection();
        int goldDirection = switch (surprise) {
            case "BULLISH_GOLD" -> 1;
            case "BEARISH_GOLD" -> -1;
            default -> 0;
        };
        var symbolBias = MarketDirection.fromSign(goldDirection * goldDirectionMultiplier(spec, ev));
        boolean aligned = symbolBias != MarketDirection.NEUTRAL && symbolBias.name().equals(techBias);
        String dirCn = (symbolBias == MarketDirection.BULLISH ? "利多 " : "利空 ") + symbol;
        String summary;
        if (symbolBias == MarketDirection.NEUTRAL) {
            summary = String.format(Locale.ROOT, "实值(%s) vs 预期(%s)，该事件对 %s 无明确方向，当前技术结构为 %s。",
                    ev.actual(), ev.forecast(), symbol, techBias);
        } else if (aligned) {
            summary = String.format(Locale.ROOT, "【基本面 × 技术面共振】实值(%s) vs 预期(%s) 判定为「%s」，与当前 %s 技术面(%s) 同向共振，趋势延续概率高。",
                    ev.actual(), ev.forecast(), dirCn, symbol, techBias);
        } else {
            summary = String.format(Locale.ROOT, "【基本面 × 技术面背离】实值(%s) vs 预期(%s) 判定为「%s」，但当前 %s 技术面为 %s，警惕剧烈洗盘或趋势拐点切换。",
                    ev.actual(), ev.forecast(), dirCn, symbol, techBias);
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("published", true);
        map.put("surpriseDirection", surprise);
        map.put("symbolSurpriseBias", symbolBias.name());
        map.put("alignedWithTechnical", aligned);
        Double z = rules.surpriseZScore(ev.currency(), ev.category(), ev.eventName(), ev.actual(), ev.forecast());
        if (z != null) {
            map.put("surpriseZScore", z);
            map.put("surpriseMateriality", Math.abs(z) >= 1 ? "MATERIAL" : "WITHIN_NOISE");
            if (Math.abs(z) < 1) {
                map.put("symbolSurpriseBias", "NEUTRAL");
                map.put("alignedWithTechnical", false);
                summary = "实值偏离不足一个典型标准差，不作为方向确认。";
            }
        }
        map.put("summary", summary);
        return map;
    }

    private List<CalendarItem> generateStandardMacroTemplates(Instant now, InstrumentRegistry registry) {
        List<CalendarItem> list = new ArrayList<>();
        LocalDate today = now.atZone(NY_ZONE).toLocalDate();
        YearMonth current = YearMonth.from(today);
        for (YearMonth ym : List.of(current, current.plusMonths(1))) {
            LocalDate firstFri = ym.atDay(1).with(TemporalAdjusters.firstInMonth(DayOfWeek.FRIDAY));
            LocalDate secondWed = ym.atDay(1).with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.WEDNESDAY));
            LocalDate lastFri = ym.atEndOfMonth().with(TemporalAdjusters.previousOrSame(DayOfWeek.FRIDAY));
            addTemplate(list, registry, "NFP", "USD", "US Non-Farm Payrolls", firstFri, 8, 30, NY_ZONE);
            addTemplate(list, registry, "UNEMP", "USD", "US Unemployment Rate", firstFri, 8, 30, NY_ZONE);
            addTemplate(list, registry, "ADP", "USD", "US ADP Employment", firstFri.minusDays(2), 8, 15, NY_ZONE);
            addTemplate(list, registry, "ISM", "USD", "US ISM Manufacturing PMI", ym.atDay(1), 10, 0, NY_ZONE);
            addTemplate(list, registry, "CPI", "USD", "US Consumer Price Index", secondWed, 8, 30, NY_ZONE);
            addTemplate(list, registry, "RETAIL", "USD", "US Retail Sales", ym.atDay(15), 8, 30, NY_ZONE);
            addTemplate(list, registry, "PCE", "USD", "US Core PCE", lastFri, 8, 30, NY_ZONE);
            addTemplate(list, registry, "EURPMI", "EUR", "Eurozone Manufacturing PMI", ym.atDay(1), 10, 0, ZoneId.of("Europe/Brussels"));
            addTemplate(list, registry, "GBPCPI", "GBP", "UK Consumer Price Index", secondWed, 7, 0, ZoneId.of("Europe/London"));
            addTemplate(list, registry, "JPYCPI", "JPY", "Japan Consumer Price Index", lastFri, 8, 30, ZoneId.of("Asia/Tokyo"));
            addTemplate(list, registry, "AUDJOBS", "AUD", "Australia Unemployment Rate", ym.atDay(15), 11, 30, ZoneId.of("Australia/Sydney"));
            addTemplate(list, registry, "CADJOBS", "CAD", "Canada Unemployment Rate", firstFri, 8, 30, ZoneId.of("America/Toronto"));
        }
        LocalDate startThu = today.minusDays(2).with(TemporalAdjusters.nextOrSame(DayOfWeek.THURSDAY));
        for (LocalDate d = startThu; !d.isAfter(today.plusDays(32)); d = d.plusWeeks(1)) {
            addTemplate(list, registry, "CLAIMS", "USD", "US Initial Jobless Claims", d, 8, 30, NY_ZONE);
        }
        Instant start = current.atDay(1).atStartOfDay(NY_ZONE).toInstant();
        Instant end = current.plusMonths(2).atDay(1).atStartOfDay(NY_ZONE).toInstant();
        for (CalendarRules.Meeting meeting : rules.meetings()) {
            if (meeting.at().isBefore(start) || !meeting.at().isBefore(end)) continue;
            String currency = switch (meeting.bank()) {
                case "FOMC" -> "USD";
                case "ECB" -> "EUR";
                case "BOE" -> "GBP";
                default -> "JPY";
            };
            list.add(buildItem("MACRO_" + meeting.bank() + "_" + meeting.at().toEpochMilli(),
                    meeting.at().toEpochMilli(), currency, defaultCountryForCurrency(currency), "HIGH",
                    meeting.bank() + " Rate Decision", "", "", "",
                    "FOMC".equals(meeting.bank()) ? "FOMC" : "CENTRAL_BANK", "NEUTRAL_VOLATILITY",
                    "TEMPLATE", "官方年度议息日程（无实值或预期）；请同步真实日历。", registry));
        }
        list.sort(Comparator.comparingLong(CalendarItem::eventUtcMs));
        return list;
    }

    private void addTemplate(List<CalendarItem> into, InstrumentRegistry registry, String key, String currency,
                             String name, LocalDate date, int hour, int minute, ZoneId zone) {
        LocalDate adjusted = date;
        while (isClosedTemplateDay(adjusted, currency)) adjusted = adjusted.plusDays(1);
        String category = inferCategory(name);
        into.add(buildItem("MACRO_" + key + "_" + date, adjusted.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli(),
                currency, defaultCountryForCurrency(currency), "HIGH", name, "", "", "", category,
                inferGoldImpactMode(category, name), "TEMPLATE", "估算兜底日程，建议同步真实日历；不代表正式发布时间。", registry));
    }

    private static boolean isClosedTemplateDay(LocalDate date, String currency) {
        if (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) return true;
        for (int year = date.getYear() - 1; year <= date.getYear() + 1; year++) {
            for (LocalDate holiday : List.of(LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 25))) {
                if (date.equals(holiday)) return true;
                if ("USD".equals(currency)) {
                    LocalDate observed = switch (holiday.getDayOfWeek()) {
                        case SATURDAY -> holiday.minusDays(1);
                        case SUNDAY -> holiday.plusDays(1);
                        default -> holiday;
                    };
                    if (date.equals(observed)) return true;
                } else if ("EUR".equals(currency) || "GBP".equals(currency) || "CAD".equals(currency) || "AUD".equals(currency)) {
                    LocalDate observed = holiday.with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
                    if ((holiday.getDayOfWeek() == DayOfWeek.SUNDAY || holiday.getDayOfWeek() == DayOfWeek.SATURDAY)
                            && date.equals(observed)) return true;
                }
            }
        }
        return false;
    }

    private CalendarItem parseForexFactoryNode(JsonNode node, InstrumentRegistry registry) {
        String title = node.path("title").asText("").trim();
        String dateStr = node.path("date").asText("").trim();
        if (title.isBlank() || dateStr.isBlank()) return null;

        long utcMs;
        try {
            utcMs = OffsetDateTime.parse(dateStr).toInstant().toEpochMilli();
        } catch (Exception e) {
            try {
                utcMs = Instant.parse(dateStr).toEpochMilli();
            } catch (Exception ignored) {
                return null;
            }
        }
        String currency = normUpper(node.path("country").asText("USD"), "USD");
        String impactRaw = node.path("impact").asText("Low");
        String importance;
        if ("High".equalsIgnoreCase(impactRaw)) importance = "HIGH";
        else if ("Medium".equalsIgnoreCase(impactRaw)) importance = "MEDIUM";
        else if ("Holiday".equalsIgnoreCase(impactRaw)) return null;
        else importance = "LOW";

        String forecast = safeStr(node.path("forecast").asText(""));
        String previous = safeStr(node.path("previous").asText(""));
        String actual = safeStr(node.path("actual").asText(""));

        String category = inferCategory(title);
        String goldMode = inferGoldImpactMode(category, title);
        String idSeed = currency + "_" + (utcMs / 60_000L) + "_" + title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        String id = "FF_" + Integer.toHexString(idSeed.hashCode()).toUpperCase(Locale.ROOT);

        return buildItem(
                id, utcMs, currency, defaultCountryForCurrency(currency), importance, title,
                actual, forecast, previous, category, goldMode, "SYNC_FF",
                "同步自公网财经日历 (ForexFactory)", registry);
    }

    // Machine feed transport must be configured explicitly; the public HTML page is not a feed contract.
    private CalendarItem parseEastmoneyNode(JsonNode node, InstrumentRegistry registry) {
        String title = node.path("EVENT_NAME").asText("").trim();
        String timestamp = node.path("PUBLISH_TIME").asText("").trim();
        String currency = node.path("CURRENCY").asText("").trim().toUpperCase(Locale.ROOT);
        String importance = node.path("IMPORTANCE").asText("").trim().toUpperCase(Locale.ROOT);
        if (title.isBlank() || !currency.matches("[A-Z]{3}") || !Set.of("HIGH", "MEDIUM", "LOW").contains(importance)) {
            return null;
        }
        long utcMs;
        try {
            utcMs = OffsetDateTime.parse(timestamp).toInstant().toEpochMilli();
        } catch (java.time.DateTimeException ex) {
            return null; // no silent assumption of Beijing or UTC time
        }
        String category = inferCategory(title);
        String id = "EM_" + UUID.nameUUIDFromBytes((currency + "|" + utcMs + "|" + title)
                .getBytes(StandardCharsets.UTF_8));
        return buildItem(id, utcMs, currency, defaultCountryForCurrency(currency), importance, title,
                node.path("ACTUAL_VALUE").asText(""), node.path("FORECAST_VALUE").asText(""),
                node.path("PREVIOUS_VALUE").asText(""), category, inferGoldImpactMode(category, title),
                "SYNC_EASTMONEY", "", registry);
    }

    private List<CalendarItem> loadRawRecords(InstrumentRegistry registry) throws IOException {
        List<CalendarItem> list = new ArrayList<>();
        if (!Files.exists(calendarCsvPath)) return list;
        try (BufferedReader reader = Files.newBufferedReader(calendarCsvPath, StandardCharsets.UTF_8)) {
            String line;
            boolean first = true;
            int seq = 0;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                if (first) {
                    first = false;
                    if (line.toLowerCase(Locale.ROOT).contains("event_id") || line.toLowerCase(Locale.ROOT).contains("currency")) {
                        continue;
                    }
                }
                String[] c = NewsCalendarCsvReader.parseCsvLine(line);
                if (c.length < 6) continue;
                try {
                    seq++;
                    String id = c[0].isBlank() ? ("EVT_" + seq) : c[0].trim();
                    long utcMs = NewsCalendarCsvReader.parseUtcTimestamp(c[1].trim());
                    String currency = normUpper(c[2], "USD");
                    String country = c[3].trim().isBlank() ? defaultCountryForCurrency(currency) : c[3].trim();
                    String importance = normImportance(c[4]);
                    String name = c[5].trim();
                    String actual = c.length > 6 ? c[6].trim() : "";
                    String forecast = c.length > 7 ? c[7].trim() : "";
                    String previous = c.length > 8 ? c[8].trim() : "";
                    String category = (c.length > 9 && !c[9].isBlank()) ? c[9].trim().toUpperCase(Locale.ROOT) : inferCategory(name);
                    String goldMode = (c.length > 10 && !c[10].isBlank()) ? c[10].trim().toUpperCase(Locale.ROOT) : inferGoldImpactMode(category, name);
                    String source = (c.length > 11 && !c[11].isBlank()) ? c[11].trim().toUpperCase(Locale.ROOT) : "CSV";
                    String notes = c.length > 12 ? c[12].trim() : "";

                    list.add(buildItem(id, utcMs, currency, country, importance, name, actual, forecast, previous, category, goldMode, source, notes, registry));
                } catch (Exception ignored) {
                }
            }
        }
        list.sort(Comparator.comparingLong(CalendarItem::eventUtcMs));
        return list;
    }

    private void saveAllAtomic(List<CalendarItem> items) throws IOException {
        Files.createDirectories(calendarCsvPath.getParent());
        Path tmp = calendarCsvPath.getParent().resolve(".news_calendar.csv.tmp_" + System.nanoTime());
        try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            w.write(CSV_HEADER);
            w.newLine();
            for (CalendarItem e : items) {
                w.write(String.join(",",
                        csvCell(e.eventId()),
                        csvCell(Instant.ofEpochMilli(e.eventUtcMs()).toString()),
                        csvCell(e.currency()),
                        csvCell(e.country()),
                        csvCell(e.importance()),
                        csvCell(e.eventName()),
                        csvCell(e.actual()),
                        csvCell(e.forecast()),
                        csvCell(e.previous()),
                        csvCell(e.category()),
                        csvCell(e.goldImpactMode()),
                        csvCell(e.source()),
                        csvCell(e.notes())
                ));
                w.newLine();
            }
        }
        try {
            Files.move(tmp, calendarCsvPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, calendarCsvPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private CalendarItem buildItem(
            String id,
            long utcMs,
            String currency,
            String country,
            String importance,
            String name,
            String actual,
            String forecast,
            String previous,
            String category,
            String goldImpactMode,
            String source,
            String notes,
            InstrumentRegistry registry
    ) {
        if ("TEMPLATE".equalsIgnoreCase(source)) {
            actual = "";
            forecast = "";
            previous = "";
        }
        CalendarRules.Window blackout = rules.blackoutFor(category, importance, blackoutBeforeSec, blackoutAfterSec);
        String sensitivity = inferGoldSensitivity(currency, importance, category);
        String surprise = computeSurpriseDirection(actual, forecast, goldImpactMode);
        List<String> affected = computeAffectedSymbols(currency, registry);
        return new CalendarItem(
                id,
                utcMs,
                Instant.ofEpochMilli(utcMs).toString(),
                currency,
                country,
                importance,
                name,
                actual,
                forecast,
                previous,
                category,
                goldImpactMode,
                sensitivity,
                surprise,
                utcMs - blackout.beforeSec() * 1000L,
                utcMs + blackout.afterSec() * 1000L,
                affected,
                source,
                notes
        );
    }

    public static String inferCategory(String eventName) {
        String u = eventName == null ? "" : eventName.toUpperCase(Locale.ROOT);
        if (u.contains("NON-FARM") || u.contains("NONFARM") || u.contains("NFP") || u.contains("非农") && !u.contains("小非农") && !u.contains("ADP")) {
            return "NFP";
        }
        if (u.contains("CPI") || u.contains("CONSUMER PRICE") || u.contains("消费者物价")) {
            return "CPI";
        }
        if (u.contains("PCE") || u.contains("PERSONAL CONSUMPTION")) {
            return "PCE";
        }
        if (u.contains("FOMC") || u.contains("FEDERAL FUNDS") || u.contains("FED CHAIR") || u.contains("POWELL")
                || u.contains("美联储") || u.contains("鲍威尔")) {
            return "FOMC";
        }
        if (u.contains("JOBLESS") || u.contains("UNEMPLOYMENT") || u.contains("ADP") || u.contains("JOLTS")
                || u.contains("初请") || u.contains("失业") || u.contains("小非农") || u.contains("PAYROLL")) {
            return "JOBS";
        }
        if (u.contains("GEOPOLIT") || u.contains("WAR") || u.contains("TARIFF") || u.contains("SANCTION")
                || u.contains("CONFLICT") || u.contains("CRISIS") || u.contains("地缘") || u.contains("关税")
                || u.contains("避险") || u.contains("冲突") || u.contains("购金")) {
            return "GEOPOLITICAL";
        }
        if (u.contains("PMI") || u.contains("GDP") || u.contains("RETAIL") || u.contains("ISM")
                || u.contains("零售") || u.contains("生产总值")) {
            return "PMI_GDP";
        }
        if (u.contains("RATE") || u.contains("ECB") || u.contains("BOE") || u.contains("BOJ")
                || u.contains("CENTRAL BANK") || u.contains("央行") || u.contains("利率")) {
            return "CENTRAL_BANK";
        }
        return "OTHER";
    }

    public static String inferGoldImpactMode(String category, String eventName) {
        String u = eventName == null ? "" : eventName.toUpperCase(Locale.ROOT);
        if ("GEOPOLITICAL".equals(category) || u.contains("UNEMPLOYMENT") || u.contains("JOBLESS")
                || u.contains("失业") || u.contains("初请") || u.contains("购金")) {
            return "DIRECT_GOLD";
        }
        if (u.contains("SPEECH") || u.contains("MINUTES") || u.contains("PRESS CONFERENCE")
                || u.contains("讲话") || u.contains("纪要") || u.contains("发布会")) {
            return "NEUTRAL_VOLATILITY";
        }
        return "INVERSE_USD";
    }

    public static String inferGoldSensitivity(String currency, String importance, String category) {
        boolean goldDirectCurrency = "USD".equalsIgnoreCase(currency) || "ALL".equalsIgnoreCase(currency) || "GEO".equalsIgnoreCase(currency);
        boolean highImp = "HIGH".equalsIgnoreCase(importance);
        if (goldDirectCurrency && highImp && (Set.of("NFP", "CPI", "FOMC", "PCE", "GEOPOLITICAL").contains(category))) {
            return "EXTREME";
        }
        if (goldDirectCurrency && highImp) {
            return "HIGH";
        }
        if (goldDirectCurrency && "MEDIUM".equalsIgnoreCase(importance)) {
            return "MEDIUM";
        }
        if (highImp) {
            return "MEDIUM";
        }
        return "LOW";
    }

    public static String computeSurpriseDirection(String actual, String forecast, String goldImpactMode) {
        Double act = parseNumericValue(actual);
        Double fct = parseNumericValue(forecast);
        if (act == null || fct == null) {
            return "PENDING";
        }
        double diff = act - fct;
        if (Math.abs(diff) <= 1e-9) {
            return "NEUTRAL";
        }
        if ("DIRECT_GOLD".equalsIgnoreCase(goldImpactMode)) {
            return diff > 0 ? "BULLISH_GOLD" : "BEARISH_GOLD";
        }
        if ("NEUTRAL_VOLATILITY".equalsIgnoreCase(goldImpactMode)) {
            return "NEUTRAL";
        }
        return diff > 0 ? "BEARISH_GOLD" : "BULLISH_GOLD";
    }

    public static Double parseNumericValue(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim().replace(",", "").toUpperCase(Locale.ROOT);
        Matcher m = NUMBER_PATTERN.matcher(clean);
        if (!m.find()) return null;
        try {
            double val = Double.parseDouble(m.group());
            String tail = clean.substring(m.end()).trim();
            if (tail.startsWith("K")) val *= 1_000.0;
            else if (tail.startsWith("M")) val *= 1_000_000.0;
            else if (tail.startsWith("B")) val *= 1_000_000_000.0;
            else if (tail.startsWith("T")) val *= 1_000_000_000_000.0;
            return val;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static List<String> computeAffectedSymbols(String currency, InstrumentRegistry registry) {
        List<String> syms = new ArrayList<>();
        if (registry == null) return syms;
        boolean global = "ALL".equalsIgnoreCase(currency) || "GEO".equalsIgnoreCase(currency);
        for (InstrumentSpec spec : registry.all()) {
            if (global || spec.affectedNewsCurrencies().contains(currency)) {
                syms.add(spec.symbol());
            }
        }
        return syms;
    }

    private static String computeEventPhase(CalendarItem ev, long nowUtcMs) {
        if (nowUtcMs >= ev.blackoutStartUtcMs() && nowUtcMs <= ev.blackoutEndUtcMs()) return "BLACKOUT_ACTIVE";
        long diffSec = (ev.eventUtcMs() - nowUtcMs) / 1000L;
        if (diffSec > 86_400L) return "UPCOMING_FAR";
        if (diffSec > 3_600L) return "PRE_EVENT_24H";
        if (diffSec > 0L) return "PRE_EVENT_1H";
        if (diffSec >= -14_400L) return "POST_EVENT_RECENT";
        return "ARCHIVED";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> loadSymbolRadar(Path dashboardDataDir, String symbol) {
        if (dashboardDataDir == null) return Map.of();
        Path radarFile = dashboardDataDir.resolve("indicators_radar.json");
        if (!Files.exists(radarFile)) return Map.of();
        try {
            Map<String, Object> root = MAPPER.readValue(radarFile.toFile(), new TypeReference<>() {});
            Object syms = root.get("symbols");
            if (syms instanceof Map<?, ?> sm && sm.get(symbol) instanceof Map<?, ?> tfMap) {
                return (Map<String, Map<String, Object>>) tfMap;
            }
        } catch (Exception ignored) {
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadSymbolLatestMatrix(Path dashboardDataDir, String symbol) {
        if (dashboardDataDir == null) return null;
        Path matFile = dashboardDataDir.resolve("matrix_snapshots.json");
        if (!Files.exists(matFile)) return null;
        try {
            Map<String, Object> root = MAPPER.readValue(matFile.toFile(), new TypeReference<>() {});
            Object latest = root.get("latestBySymbol");
            if (latest instanceof Map<?, ?> lm && lm.get(symbol) instanceof Map<?, ?> snap) {
                return (Map<String, Object>) snap;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static long resolveUtcMs(long utcMs, String utcIso) {
        if (utcMs > 0L) return utcMs;
        if (utcIso != null && !utcIso.isBlank()) {
            try {
                return OffsetDateTime.parse(utcIso.trim()).toInstant().toEpochMilli();
            } catch (Exception e) {
                return NewsCalendarCsvReader.parseUtcTimestamp(utcIso.trim());
            }
        }
        throw new IllegalArgumentException("必须提供有效的事件时间 (eventUtcMs 或 eventUtcIso)");
    }

    private static long toUtcMs(LocalDate nyDate, LocalTime nyTime) {
        return ZonedDateTime.of(nyDate, nyTime, NY_ZONE).toInstant().toEpochMilli();
    }

    private static double toDouble(Object v, double fallback) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : fallback;
        }
        return fallback;
    }

    private static String fmtPrice(double v, int decimals) {
        if (v <= 0 || !Double.isFinite(v)) return "--";
        return String.format(Locale.ROOT, "%." + decimals + "f", v);
    }

    private static String csvCell(String s) {
        if (s == null) return "";
        String cleaned = s.replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.contains(",") || cleaned.contains("\"")) {
            return "\"" + cleaned.replace("\"", "\"\"") + "\"";
        }
        return cleaned;
    }

    private static String sanitizeId(String id) {
        String s = id.trim().replaceAll("[^A-Za-z0-9_\\-]", "_");
        return s.isBlank() ? ("EVT_" + UUID.randomUUID().toString().substring(0, 8)) : s;
    }

    private static String normUpper(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s.trim().toUpperCase(Locale.ROOT);
    }

    private static String normImportance(String s) {
        if (s == null || s.isBlank()) return "HIGH";
        String u = s.trim().toUpperCase(Locale.ROOT);
        if ("3".equals(u) || "HIGH".equals(u)) return "HIGH";
        if ("2".equals(u) || "MEDIUM".equals(u)) return "MEDIUM";
        return "LOW";
    }

    private static String defaultCountryForCurrency(String cur) {
        return switch (cur) {
            case "USD" -> "US";
            case "EUR" -> "EU";
            case "GBP" -> "UK";
            case "JPY" -> "JP";
            case "AUD" -> "AU";
            case "CAD" -> "CA";
            case "CHF" -> "CH";
            case "NZD" -> "NZ";
            case "CNY" -> "CN";
            case "ALL", "GEO" -> "GLOBAL";
            default -> cur;
        };
    }

    public Map<String, Object> probeSource(
            ExternalSourcesConfig.CalendarSourceEntry source,
            String apiKey,
            InstrumentRegistry registry
    ) {
        long t0 = System.currentTimeMillis();
        List<String> errors = new ArrayList<>();
        List<CalendarItem> items = fetchFromCalendarSource(source, apiKey, registry, errors);
        long latency = System.currentTimeMillis() - t0;
        boolean ok = !items.isEmpty() || errors.isEmpty();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceId", source.getId());
        out.put("name", source.getName());
        out.put("ok", ok);
        out.put("latencyMs", latency);
        out.put("eventsCount", items.size());
        out.put("message", ok
                ? ("正常 (解析到 " + items.size() + " 条财经事件)")
                : String.join("; ", errors));
        return out;
    }

    private List<CalendarItem> fetchFromCalendarSource(
            ExternalSourcesConfig.CalendarSourceEntry source,
            String apiKey,
            InstrumentRegistry registry,
            List<String> errors
    ) {
        List<CalendarItem> fetched = new ArrayList<>();
        if ("MT5_LOCAL".equalsIgnoreCase(source.getType())) {
            if (mt5LocalQuoteStore == null) {
                errors.add("MT5 本地缓存未初始化");
                return fetched;
            }
            long age = System.currentTimeMillis() - mt5LocalQuoteStore.getLastCalendarIngestUtcMs();
            if (age < 0 || age > MT5_CALENDAR_MAX_AGE_MS) {
                errors.add("MT5 财经日历尚未同步或缓存已过期。");
                return fetched;
            }
            List<Mt5LocalQuoteStore.Mt5CalendarEvent> mt5Events = mt5LocalQuoteStore.getCalendarEvents();
            if (mt5Events.isEmpty()) {
                errors.add("本机 MT5 尚未推送原生日历事件（请在 AlpharsixBridgeEA 开启 InpPushMt5Calendar）");
                return fetched;
            }
            for (Mt5LocalQuoteStore.Mt5CalendarEvent ev : mt5Events) {
                String ccy = normUpper(ev.currency(), "USD");
                String country = ev.country().isBlank() ? defaultCountryForCurrency(ccy) : ev.country();
                String imp = normImportance(ev.importance());
                String cat = inferCategory(ev.title());
                String mode = inferGoldImpactMode(cat, ev.title());
                fetched.add(buildItem(
                        ev.eventId(), ev.eventUtcMs(), ccy, country, imp, ev.title(),
                        ev.actual(), ev.forecast(), ev.previous(), cat, mode, "SYNC_MT5", "", registry
                ));
            }
            return fetched;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        if (apiKey != null && !apiKey.isBlank()) {
            headers.put("Authorization", "Bearer " + apiKey);
        }
        String proxyPolicy = source.getProxyPolicy();
        for (String url : source.getUrls()) {
            try {
                HttpResponse<String> resp = httpFactory.sendGet(url, source.getTimeoutSec(), headers, proxyPolicy);
                if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null && !resp.body().isBlank()) {
                    JsonNode root = MAPPER.readTree(resp.body());
                    JsonNode arr = root.isArray() ? root
                            : (root.has("events") && root.path("events").isArray() ? root.path("events")
                            : (root.path("data").isArray() ? root.path("data")
                            : root.path("result").path("data").isArray() ? root.path("result").path("data") : null));
                    if (arr != null && arr.isArray()) {
                        for (JsonNode node : arr) {
                            CalendarItem parsed = "EASTMONEY_CALENDAR".equals(source.getType())
                                    ? parseEastmoneyNode(node, registry) : parseForexFactoryNode(node, registry);
                            if (parsed != null) {
                                fetched.add(parsed);
                            }
                        }
                    } else {
                        errors.add(url + " -> 返回 JSON 非数组格式");
                    }
                } else {
                    errors.add(url + " -> HTTP " + resp.statusCode());
                }
            } catch (Exception ex) {
                errors.add(url + " -> " + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
            }
        }
        return fetched;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }
}
