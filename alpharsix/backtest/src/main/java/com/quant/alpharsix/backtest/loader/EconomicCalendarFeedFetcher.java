package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.datasource.OutboundHttpClientFactory;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provider feed fetching, JSON parsing, and connectivity probing extracted from
 * {@link EconomicCalendarService} (Architecture Refactoring Plan P2-2).
 */
final class EconomicCalendarFeedFetcher {

    private static final ObjectMapper MAPPER = JsonYamlMappers.json();
    // The MT5 bridge emits a calendar refresh every 30 minutes.
    private static final long MT5_CALENDAR_MAX_AGE_MS = 45 * 60_000L;

    private final OutboundHttpClientFactory httpFactory;
    private final Mt5LocalQuoteStore mt5LocalQuoteStore;

    EconomicCalendarFeedFetcher(OutboundHttpClientFactory httpFactory, Mt5LocalQuoteStore mt5LocalQuoteStore) {
        this.httpFactory = httpFactory != null ? httpFactory : new OutboundHttpClientFactory();
        this.mt5LocalQuoteStore = mt5LocalQuoteStore;
    }

    Map<String, Object> probeSource(
            ExternalSourcesConfig.CalendarSourceEntry source,
            String apiKey,
            EconomicCalendarService service,
            InstrumentRegistry registry
    ) {
        long t0 = System.currentTimeMillis();
        List<String> errors = new ArrayList<>();
        List<EconomicCalendarService.CalendarItem> items = fetchFromCalendarSource(source, apiKey, service, registry, errors);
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

    List<EconomicCalendarService.CalendarItem> fetchFromCalendarSource(
            ExternalSourcesConfig.CalendarSourceEntry source,
            String apiKey,
            EconomicCalendarService service,
            InstrumentRegistry registry,
            List<String> errors
    ) {
        List<EconomicCalendarService.CalendarItem> fetched = new ArrayList<>();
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
                String ccy = EconomicCalendarService.normUpper(ev.currency(), "USD");
                String country = ev.country().isBlank() ? EconomicCalendarService.defaultCountryForCurrency(ccy) : ev.country();
                String imp = EconomicCalendarService.normImportance(ev.importance());
                String cat = EconomicCalendarService.inferCategory(ev.title());
                String mode = EconomicCalendarService.inferGoldImpactMode(cat, ev.title());
                fetched.add(service.buildItem(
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
                            EconomicCalendarService.CalendarItem parsed = "EASTMONEY_CALENDAR".equals(source.getType())
                                    ? parseEastmoneyNode(node, service, registry)
                                    : parseForexFactoryNode(node, service, registry);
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

    private static EconomicCalendarService.CalendarItem parseForexFactoryNode(
            JsonNode node,
            EconomicCalendarService service,
            InstrumentRegistry registry
    ) {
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
        String currency = EconomicCalendarService.normUpper(node.path("country").asText("USD"), "USD");
        String impactRaw = node.path("impact").asText("Low");
        String importance;
        if ("High".equalsIgnoreCase(impactRaw)) importance = "HIGH";
        else if ("Medium".equalsIgnoreCase(impactRaw)) importance = "MEDIUM";
        else if ("Holiday".equalsIgnoreCase(impactRaw)) return null;
        else importance = "LOW";

        String forecast = EconomicCalendarService.safeStr(node.path("forecast").asText(""));
        String previous = EconomicCalendarService.safeStr(node.path("previous").asText(""));
        String actual = EconomicCalendarService.safeStr(node.path("actual").asText(""));

        String category = EconomicCalendarService.inferCategory(title);
        String goldMode = EconomicCalendarService.inferGoldImpactMode(category, title);
        String idSeed = currency + "_" + (utcMs / 60_000L) + "_" + title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        String id = "FF_" + Integer.toHexString(idSeed.hashCode()).toUpperCase(Locale.ROOT);

        return service.buildItem(
                id, utcMs, currency, EconomicCalendarService.defaultCountryForCurrency(currency), importance, title,
                actual, forecast, previous, category, goldMode, "SYNC_FF",
                "同步自公网财经日历 (ForexFactory)", registry);
    }

    // Machine feed transport must be configured explicitly; the public HTML page is not a feed contract.
    private static EconomicCalendarService.CalendarItem parseEastmoneyNode(
            JsonNode node,
            EconomicCalendarService service,
            InstrumentRegistry registry
    ) {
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
        } catch (DateTimeException ex) {
            return null; // no silent assumption of Beijing or UTC time
        }
        String category = EconomicCalendarService.inferCategory(title);
        String id = "EM_" + UUID.nameUUIDFromBytes((currency + "|" + utcMs + "|" + title)
                .getBytes(StandardCharsets.UTF_8));
        return service.buildItem(id, utcMs, currency, EconomicCalendarService.defaultCountryForCurrency(currency),
                importance, title,
                node.path("ACTUAL_VALUE").asText(""), node.path("FORECAST_VALUE").asText(""),
                node.path("PREVIOUS_VALUE").asText(""), category,
                EconomicCalendarService.inferGoldImpactMode(category, title),
                "SYNC_EASTMONEY", "", registry);
    }
}
