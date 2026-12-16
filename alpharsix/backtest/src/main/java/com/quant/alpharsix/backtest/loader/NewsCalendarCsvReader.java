package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Reads macroeconomic calendar CSV and builds CalendarEvent blackout windows filtered by InstrumentSpec currencies.
 * Expected CSV header: event_id,utc_time,currency,country,importance,event_name,actual,forecast,previous
 */
public final class NewsCalendarCsvReader {
    private NewsCalendarCsvReader() {}

    public static List<CalendarEvent> load(Path csvPath, int blackoutBeforeSec, int blackoutAfterSec) throws IOException {
        return load(csvPath, blackoutBeforeSec, blackoutAfterSec, CalendarRules.loadDefault());
    }

    public static List<CalendarEvent> load(Path csvPath, int blackoutBeforeSec, int blackoutAfterSec,
                                           CalendarRules rules) throws IOException {
        List<CalendarEvent> events = new ArrayList<>();
        if (csvPath == null || !Files.exists(csvPath)) {
            return events;
        }
        try (BufferedReader reader = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8)) {
            String line;
            boolean header = true;
            int seq = 0;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                if (header) {
                    header = false;
                    if (line.toLowerCase(Locale.ROOT).contains("currency") || line.toLowerCase(Locale.ROOT).contains("event")) {
                        continue;
                    }
                }
                String[] c = parseCsvLine(line);
                if (c.length < 6 || (c.length > 11 && "TEMPLATE".equalsIgnoreCase(c[11].trim()))) continue;
                try {
                    seq++;
                    String id = c[0].isBlank() ? ("EVT_" + seq) : c[0].trim();
                    long eventUtcMs = parseUtcTimestamp(c[1].trim());
                    String currency = c[2].trim().toUpperCase(Locale.ROOT);
                    String country = c[3].trim();
                    String importance = c[4].trim().toUpperCase(Locale.ROOT);
                    String name = c[5].trim();
                    String actual = c.length > 6 ? c[6].trim() : "";
                    String forecast = c.length > 7 ? c[7].trim() : "";
                    String prev = c.length > 8 ? c[8].trim() : "";
                    String category = c.length > 9 && !c[9].isBlank()
                            ? c[9].trim().toUpperCase(Locale.ROOT) : EconomicCalendarService.inferCategory(name);
                    CalendarRules.Window window = rules.blackoutFor(category, importance, blackoutBeforeSec, blackoutAfterSec);
                    events.add(new CalendarEvent(
                            id, currency, country, importance, name,
                            eventUtcMs,
                            eventUtcMs - window.beforeSec() * 1000L,
                            eventUtcMs + window.afterSec() * 1000L,
                            actual, forecast, prev
                    ));
                } catch (Exception ignored) {
                }
            }
        }
        events.sort(Comparator.comparingLong(CalendarEvent::eventUtcMs));
        return events;
    }

    public static List<CalendarEvent> filterForInstrument(List<CalendarEvent> all, InstrumentSpec spec) {
        if (all == null || all.isEmpty()) return List.of();
        return all.stream()
                .filter(e -> e.isHighImportance()
                        && (spec.affectedNewsCurrencies().contains(e.currency())
                        || "ALL".equalsIgnoreCase(e.currency())
                        || "GEO".equalsIgnoreCase(e.currency())))
                .toList();
    }

    public static long parseUtcTimestamp(String s) {
        if (s.endsWith("Z")) {
            return Instant.parse(s).toEpochMilli();
        }
        String[] parts = s.replace('T', ' ').split("\\s+");
        LocalDateTime ldt = BrokerTimeConverter.parseBrokerDateTime(parts[0], parts.length > 1 ? parts[1] : "00:00:00");
        return ldt.toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    public static String[] parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(ch);
                }
            } else {
                if (ch == '"') {
                    inQuotes = true;
                } else if (ch == ',') {
                    fields.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(ch);
                }
            }
        }
        fields.add(cur.toString());
        return fields.toArray(String[]::new);
    }
}
