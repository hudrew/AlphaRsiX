package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.datasource.OutboundHttpClientFactory;
import com.quant.alpharsix.common.model.InstrumentSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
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
import java.util.stream.Collectors;

/**
 * Macroeconomic & Gold-Moving Event Calendar Service.
 * - Persists canonically to <tickDir>/news_calendar.csv via {@link EconomicCalendarCsvStore}
 * - Supports full CRUD, configured feed sync via {@link EconomicCalendarFeedFetcher}, and standard US/global macro schedule seeding
 * - Computes strictly causal Indicator x Calendar pre-event outlook via {@link EconomicCalendarOutlookBuilder}
 */
public final class EconomicCalendarService {
    private static final Logger log = LoggerFactory.getLogger(EconomicCalendarService.class);
    private static final Pattern NUMBER_PATTERN = Pattern.compile("[-+]?\\d+(?:[.,]\\d+)?");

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
    private final CalendarRules rules;
    private final CalendarImpactBaseline impactBaseline;
    private final EconomicCalendarFeedFetcher feedFetcher;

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
        this.feedFetcher = new EconomicCalendarFeedFetcher(httpFactory, mt5LocalQuoteStore);
    }

    public Path calendarCsvPath() {
        return calendarCsvPath;
    }

    public synchronized List<CalendarItem> listEvents(InstrumentRegistry registry, boolean bootstrapIfMissing) throws IOException {
        if (!Files.exists(calendarCsvPath) && bootstrapIfMissing) {
            seedStandardMacroSchedule(registry, Instant.now());
        }
        return EconomicCalendarCsvStore.loadRawRecords(calendarCsvPath, this, registry);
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
        List<CalendarItem> all = new ArrayList<>(EconomicCalendarCsvStore.loadRawRecords(calendarCsvPath, this, registry));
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
        EconomicCalendarCsvStore.saveAllAtomic(calendarCsvPath, all);
        return item;
    }

    public synchronized boolean deleteEvent(String eventId, InstrumentRegistry registry) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId cannot be blank");
        }
        List<CalendarItem> all = new ArrayList<>(EconomicCalendarCsvStore.loadRawRecords(calendarCsvPath, this, registry));
        boolean removed = all.removeIf(e -> e.eventId().equals(eventId.trim()));
        if (removed) {
            EconomicCalendarCsvStore.saveAllAtomic(calendarCsvPath, all);
        }
        return removed;
    }

    /**
     * Generates recurring gold-moving US/global macro schedule (NFP, CPI, FOMC, Core PCE, Initial Jobless Claims, PMI, ADP, Retail Sales)
     * for the current & next month without overwriting MANUAL or SYNC_FF records.
     */
    public synchronized Map<String, Object> seedStandardMacroSchedule(InstrumentRegistry registry, Instant now) throws IOException {
        List<CalendarItem> existing = new ArrayList<>(EconomicCalendarCsvStore.loadRawRecords(calendarCsvPath, this, registry));
        Set<String> existingDayCat = new HashSet<>();
        Set<String> existingIds = new HashSet<>();
        for (CalendarItem e : existing) {
            existingIds.add(e.eventId());
            if (!"TEMPLATE".equals(e.source())) existingDayCat.add(EconomicCalendarCsvStore.templateDedupeKey(e));
        }

        List<CalendarItem> candidates = EconomicCalendarCsvStore.generateStandardMacroTemplates(now, rules, this, registry);
        Set<String> currentIds = candidates.stream().map(CalendarItem::eventId).collect(Collectors.toSet());
        // Remove obsolete legacy guesses, so a stale third-Wednesday FOMC cannot survive upgrades.
        existing.removeIf(e -> "TEMPLATE".equals(e.source()) &&
                (!currentIds.contains(e.eventId()) || existingDayCat.contains(EconomicCalendarCsvStore.templateDedupeKey(e))));
        int added = 0;
        for (CalendarItem cand : candidates) {
            String key = EconomicCalendarCsvStore.templateDedupeKey(cand);
            if (!existingIds.contains(cand.eventId()) && !existingDayCat.contains(key)) {
                existing.add(cand);
                existingIds.add(cand.eventId());
                added++;
            }
        }
        existing.sort(Comparator.comparingLong(CalendarItem::eventUtcMs));
        EconomicCalendarCsvStore.saveAllAtomic(calendarCsvPath, existing);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("seeded", true);
        resp.put("addedCount", added);
        resp.put("totalCount", existing.size());
        resp.put("csvPath", calendarCsvPath.toString());
        return resp;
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
            List<CalendarItem> srcFetched = feedFetcher.fetchFromCalendarSource(candidate, apiKey, this, registry, srcErrors);
            if (!srcFetched.isEmpty()) {
                fetched = srcFetched;
                usedSource = candidate;
                if (primary != null && !candidate.getId().equalsIgnoreCase(primary.getId())) {
                    failoverOccurred = true;
                    if (onAutoSwitch != null && !"MT5_LOCAL".equals(primary.getType())) {
                        try {
                            onAutoSwitch.accept(candidate.getId(),
                                    "财经日历主源 " + primary.getName() + " 拉取失败，自动切换至 " + candidate.getName());
                        } catch (Exception ex) {
                            log.warn("Calendar auto-switch callback to {} failed: {}", candidate.getId(), ex.getMessage());
                        }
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
        List<CalendarItem> existing = new ArrayList<>(EconomicCalendarCsvStore.loadRawRecords(calendarCsvPath, this, registry));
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
        EconomicCalendarCsvStore.saveAllAtomic(calendarCsvPath, existing);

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
        List<CalendarItem> allEvents = listEvents(registry, false);
        return EconomicCalendarOutlookBuilder.buildIndicatorLinkageOutlook(
                rawSymbol, requestedEventId, dashboardDataDir, calendarCsvPath, allEvents,
                registry, nowUtcMs, macroService, rules, impactBaseline, blackoutBeforeSec, blackoutAfterSec);
    }

    public Map<String, Object> probeSource(
            ExternalSourcesConfig.CalendarSourceEntry source,
            String apiKey,
            InstrumentRegistry registry
    ) {
        return feedFetcher.probeSource(source, apiKey, this, registry);
    }

    CalendarItem buildItem(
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

    private static String sanitizeId(String id) {
        String s = id.trim().replaceAll("[^A-Za-z0-9_\\-]", "_");
        return s.isBlank() ? ("EVT_" + UUID.randomUUID().toString().substring(0, 8)) : s;
    }

    static String normUpper(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s.trim().toUpperCase(Locale.ROOT);
    }

    static String normImportance(String s) {
        if (s == null || s.isBlank()) return "HIGH";
        String u = s.trim().toUpperCase(Locale.ROOT);
        if ("3".equals(u) || "HIGH".equals(u)) return "HIGH";
        if ("2".equals(u) || "MEDIUM".equals(u)) return "MEDIUM";
        return "LOW";
    }

    static String defaultCountryForCurrency(String cur) {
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

    static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }
}
