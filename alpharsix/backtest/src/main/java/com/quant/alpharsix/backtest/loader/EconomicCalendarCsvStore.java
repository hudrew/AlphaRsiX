package com.quant.alpharsix.backtest.loader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Canonical CSV storage and recurring macro schedule template generator extracted from
 * {@link EconomicCalendarService} (Architecture Refactoring Plan P2-2).
 *
 * <p>Templates are strictly tagged with {@code source="TEMPLATE"} and empty actual/forecast/previous
 * fields so they are never mistaken for real published events.</p>
 */
final class EconomicCalendarCsvStore {
    private static final Logger log = LoggerFactory.getLogger(EconomicCalendarCsvStore.class);

    private static final ZoneId NY_ZONE = ZoneId.of("America/New_York");
    private static final DateTimeFormatter UTC_DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    private static final String CSV_HEADER =
            "event_id,utc_time,currency,country,importance,event_name,actual,forecast,previous,category,gold_impact_mode,source,notes";

    private EconomicCalendarCsvStore() {}

    static List<EconomicCalendarService.CalendarItem> loadRawRecords(
            Path calendarCsvPath,
            EconomicCalendarService service,
            InstrumentRegistry registry
    ) throws IOException {
        List<EconomicCalendarService.CalendarItem> list = new ArrayList<>();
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
                    String currency = EconomicCalendarService.normUpper(c[2], "USD");
                    String country = c[3].trim().isBlank() ? EconomicCalendarService.defaultCountryForCurrency(currency) : c[3].trim();
                    String importance = EconomicCalendarService.normImportance(c[4]);
                    String name = c[5].trim();
                    String actual = c.length > 6 ? c[6].trim() : "";
                    String forecast = c.length > 7 ? c[7].trim() : "";
                    String previous = c.length > 8 ? c[8].trim() : "";
                    String category = (c.length > 9 && !c[9].isBlank()) ? c[9].trim().toUpperCase(Locale.ROOT)
                            : EconomicCalendarService.inferCategory(name);
                    String goldMode = (c.length > 10 && !c[10].isBlank()) ? c[10].trim().toUpperCase(Locale.ROOT)
                            : EconomicCalendarService.inferGoldImpactMode(category, name);
                    String source = (c.length > 11 && !c[11].isBlank()) ? c[11].trim().toUpperCase(Locale.ROOT) : "CSV";
                    String notes = c.length > 12 ? c[12].trim() : "";

                    list.add(service.buildItem(id, utcMs, currency, country, importance, name,
                            actual, forecast, previous, category, goldMode, source, notes, registry));
                } catch (Exception ex) {
                    log.debug("Skipping malformed calendar CSV row: {}", ex.getMessage());
                }
            }
        }
        list.sort(Comparator.comparingLong(EconomicCalendarService.CalendarItem::eventUtcMs));
        return list;
    }

    static void saveAllAtomic(Path calendarCsvPath, List<EconomicCalendarService.CalendarItem> items) throws IOException {
        Files.createDirectories(calendarCsvPath.getParent());
        Path tmp = calendarCsvPath.getParent().resolve(".news_calendar.csv.tmp_" + System.nanoTime());
        try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            w.write(CSV_HEADER);
            w.newLine();
            for (EconomicCalendarService.CalendarItem e : items) {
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

    static String templateDedupeKey(EconomicCalendarService.CalendarItem item) {
        return UTC_DAY_FMT.format(Instant.ofEpochMilli(item.eventUtcMs())) + "|" + item.currency() + "|" + item.category();
    }

    static List<EconomicCalendarService.CalendarItem> generateStandardMacroTemplates(
            Instant now,
            CalendarRules rules,
            EconomicCalendarService service,
            InstrumentRegistry registry
    ) {
        List<EconomicCalendarService.CalendarItem> list = new ArrayList<>();
        LocalDate today = now.atZone(NY_ZONE).toLocalDate();
        YearMonth current = YearMonth.from(today);
        for (YearMonth ym : List.of(current, current.plusMonths(1))) {
            LocalDate firstFri = ym.atDay(1).with(TemporalAdjusters.firstInMonth(DayOfWeek.FRIDAY));
            LocalDate secondWed = ym.atDay(1).with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.WEDNESDAY));
            LocalDate lastFri = ym.atEndOfMonth().with(TemporalAdjusters.previousOrSame(DayOfWeek.FRIDAY));
            addTemplate(list, service, registry, "NFP", "USD", "US Non-Farm Payrolls", firstFri, 8, 30, NY_ZONE);
            addTemplate(list, service, registry, "UNEMP", "USD", "US Unemployment Rate", firstFri, 8, 30, NY_ZONE);
            addTemplate(list, service, registry, "ADP", "USD", "US ADP Employment", firstFri.minusDays(2), 8, 15, NY_ZONE);
            addTemplate(list, service, registry, "ISM", "USD", "US ISM Manufacturing PMI", ym.atDay(1), 10, 0, NY_ZONE);
            addTemplate(list, service, registry, "CPI", "USD", "US Consumer Price Index", secondWed, 8, 30, NY_ZONE);
            addTemplate(list, service, registry, "RETAIL", "USD", "US Retail Sales", ym.atDay(15), 8, 30, NY_ZONE);
            addTemplate(list, service, registry, "PCE", "USD", "US Core PCE", lastFri, 8, 30, NY_ZONE);
            addTemplate(list, service, registry, "EURPMI", "EUR", "Eurozone Manufacturing PMI", ym.atDay(1), 10, 0, ZoneId.of("Europe/Brussels"));
            addTemplate(list, service, registry, "GBPCPI", "GBP", "UK Consumer Price Index", secondWed, 7, 0, ZoneId.of("Europe/London"));
            addTemplate(list, service, registry, "JPYCPI", "JPY", "Japan Consumer Price Index", lastFri, 8, 30, ZoneId.of("Asia/Tokyo"));
            addTemplate(list, service, registry, "AUDJOBS", "AUD", "Australia Unemployment Rate", ym.atDay(15), 11, 30, ZoneId.of("Australia/Sydney"));
            addTemplate(list, service, registry, "CADJOBS", "CAD", "Canada Unemployment Rate", firstFri, 8, 30, ZoneId.of("America/Toronto"));
        }
        LocalDate startThu = today.minusDays(2).with(TemporalAdjusters.nextOrSame(DayOfWeek.THURSDAY));
        for (LocalDate d = startThu; !d.isAfter(today.plusDays(32)); d = d.plusWeeks(1)) {
            addTemplate(list, service, registry, "CLAIMS", "USD", "US Initial Jobless Claims", d, 8, 30, NY_ZONE);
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
            list.add(service.buildItem("MACRO_" + meeting.bank() + "_" + meeting.at().toEpochMilli(),
                    meeting.at().toEpochMilli(), currency, EconomicCalendarService.defaultCountryForCurrency(currency), "HIGH",
                    meeting.bank() + " Rate Decision", "", "", "",
                    "FOMC".equals(meeting.bank()) ? "FOMC" : "CENTRAL_BANK", "NEUTRAL_VOLATILITY",
                    "TEMPLATE", "官方年度议息日程（无实值或预期）；请同步真实日历。", registry));
        }
        list.sort(Comparator.comparingLong(EconomicCalendarService.CalendarItem::eventUtcMs));
        return list;
    }

    private static void addTemplate(
            List<EconomicCalendarService.CalendarItem> into,
            EconomicCalendarService service,
            InstrumentRegistry registry,
            String key,
            String currency,
            String name,
            LocalDate date,
            int hour,
            int minute,
            ZoneId zone
    ) {
        LocalDate adjusted = date;
        while (isClosedTemplateDay(adjusted, currency)) adjusted = adjusted.plusDays(1);
        String category = EconomicCalendarService.inferCategory(name);
        into.add(service.buildItem("MACRO_" + key + "_" + date, adjusted.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli(),
                currency, EconomicCalendarService.defaultCountryForCurrency(currency), "HIGH", name, "", "", "", category,
                EconomicCalendarService.inferGoldImpactMode(category, name), "TEMPLATE",
                "估算兜底日程，建议同步真实日历；不代表正式发布时间。", registry));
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

    private static String csvCell(String s) {
        if (s == null) return "";
        String cleaned = s.replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.contains(",") || cleaned.contains("\"")) {
            return "\"" + cleaned.replace("\"", "\"\"") + "\"";
        }
        return cleaned;
    }
}
