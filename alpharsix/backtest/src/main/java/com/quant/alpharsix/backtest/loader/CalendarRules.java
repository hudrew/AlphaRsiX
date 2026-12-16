package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.ai.util.JsonYamlMappers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public record CalendarRules(Map<String, Window> blackout, Map<String, Deviation> deviations, List<Meeting> meetings, List<UntimedMeeting> untimedMeetings) {
    record Window(int beforeSec, int afterSec) {}
    record Deviation(double std, String unit) {}
    record Meeting(String bank, Instant at) {}
    record UntimedMeeting(String bank, LocalDate date) {}
    private static final Set<String> MAJOR = Set.of("FOMC", "NFP", "CPI");
    private static final Pattern QUANTITY = Pattern.compile("^([+-]?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+))\\s*([KMBT%]?)$");
    private static final System.Logger LOG = System.getLogger(CalendarRules.class.getName());

    public static CalendarRules load(Path path) {
        if (path == null || !Files.isRegularFile(path)) return defaults();
        try {
            JsonNode root = JsonYamlMappers.yaml().readTree(path.toFile());
            if (root == null || !root.isObject()) throw new IllegalArgumentException("expected rules map");
            Map<String, Window> windows = new HashMap<>();
            root.path("blackout").properties().forEach(e -> windows.put(e.getKey().toUpperCase(Locale.ROOT),
                    new Window(seconds(e.getValue().path("beforeSec")), seconds(e.getValue().path("afterSec")))));
            Map<String, Deviation> deviations = new HashMap<>();
            root.path("surprise").properties().forEach(e -> {
                JsonNode rule = e.getValue();
                double std = rule.path("std").asDouble(Double.NaN);
                String unit = rule.path("unit").asText();
                if (Double.isFinite(std) && std > 0 && Set.of("NUMBER", "PERCENT").contains(unit)) {
                    deviations.put(e.getKey().toUpperCase(Locale.ROOT), new Deviation(std, unit));
                }
            });
            List<Meeting> meetings = new ArrayList<>();
            List<UntimedMeeting> untimed = new ArrayList<>();
            for (JsonNode node : root.path("meetings")) {
                String bank = node.path("bank").asText();
                if (!Set.of("FOMC", "ECB", "BOE", "BOJ").contains(bank)) continue;
                if (node.path("sourceUrl").asText().startsWith(switch (bank) {
                    case "FOMC" -> "https://www.federalreserve.gov/";
                    case "ECB" -> "https://www.ecb.europa.eu/";
                    case "BOE" -> "https://www.bankofengland.co.uk/";
                    default -> "https://www.boj.or.jp/";
                })) {
                    if (node.path("utc").isTextual() && !node.path("utc").asText().isBlank()) {
                        meetings.add(new Meeting(bank, Instant.parse(node.path("utc").asText())));
                    } else if ("BOJ".equals(bank) && node.path("localDate").isTextual()) {
                        untimed.add(new UntimedMeeting(bank, LocalDate.parse(node.path("localDate").asText())));
                    }
                }
            }
            return new CalendarRules(Map.copyOf(windows), Map.copyOf(deviations), List.copyOf(meetings), List.copyOf(untimed));
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Invalid calendar rules; using built-in defaults");
            return defaults();
        }
    }

    private static int seconds(JsonNode node) {
        int result = node.asInt(-1);
        if (!node.isIntegralNumber() || result < 0 || result > 86400)
            throw new IllegalArgumentException("invalid blackout seconds");
        return result;
    }

    private static CalendarRules defaults() {
        return new CalendarRules(Map.of(), Map.of(), List.of(), List.of());
    }

    public static CalendarRules loadDefault() {
        String configured = System.getenv("ALPHARSIX_CALENDAR_RULES");
        if (configured != null && !configured.isBlank()) return load(Path.of(configured));
        Path path = Path.of("config", "calendar-rules.yaml");
        return load(Files.isRegularFile(path) ? path : Path.of("..").resolve(path));
    }

    Window blackoutFor(String category, String importance, int legacyBefore, int legacyAfter) {
        if (!"HIGH".equalsIgnoreCase(importance)) return new Window(legacyBefore, legacyAfter);
        Window specific = blackout.get(category);
        if (specific != null) return specific;
        if (MAJOR.contains(category)) return new Window(600, 900);
        return blackout.getOrDefault("HIGH", new Window(legacyBefore, legacyAfter));
    }

    Double surpriseZScore(String currency, String category, String eventName, String actual, String forecast) {
        // Exact title avoids applying a YoY baseline to a MoM event in the same category.
        Deviation d = deviations.get((currency + "|" + category + "|" + eventName).toUpperCase(Locale.ROOT));
        if (d == null) return null;
        Double a = quantity(actual, d.unit()), f = quantity(forecast, d.unit());
        if (a == null || f == null) return null;
        double z = (a - f) / d.std();
        return Double.isFinite(z) ? z : null;
    }

    private static Double quantity(String input, String unit) {
        var m = QUANTITY.matcher(input == null ? "" : input.trim().replace(",", "").toUpperCase(Locale.ROOT));
        if (!m.matches()) return null;
        String suffix = m.group(2);
        if ("%".equals(suffix) != "PERCENT".equals(unit)) return null;
        return Double.parseDouble(m.group(1)) * switch (suffix) {
            case "K" -> 1_000d;
            case "M" -> 1_000_000d;
            case "B" -> 1_000_000_000d;
            case "T" -> 1_000_000_000_000d;
            default -> 1d;
        };
    }
}
