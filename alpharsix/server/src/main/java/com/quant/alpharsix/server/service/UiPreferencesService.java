package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.ConfigHistoryService;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizAssert;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class UiPreferencesService {
    private static final String FAVORITES = "favoriteMenus";
    private static final String CHART = "chartIndicators";
    private static final String UPDATED_AT = "updatedAtUtc";
    private static final int MAX_FAVORITE_MENUS = 12;
    private static final int MAX_KEY_LENGTH = 128;
    private static final Map<String, Boolean> DEFAULT_OVERLAYS = Map.of(
            "ema", true, "boll", false, "vwap", false, "vpvr", true, "keyLevels", true,
            "bombs", true, "bands", false, "signals", true, "calendar", true, "ribbon", true);
    private static final Set<String> SUB_MODES = Set.of("MACD", "RSI", "KDJ", "VOL", "ORDERFLOW", "ALPHARSIX", "ATR");
    private static final Set<Integer> WINDOWS = Set.of(0, 60, 120, 240);
    private static final Set<String> CHART_KEYS = Set.of("overlays", "subMode", "candleWindow");

    private final AlpharsixServerProperties properties;
    private final ConfigHistoryService configHistoryService;
    private final Object ioLock = new Object();

    public Map<String, Object> read() throws IOException {
        Path path = properties.resolveSiblingConfig("ui-preferences.yaml");
        synchronized (ioLock) {
            return response(readDocument(path), path, false);
        }
    }

    public Map<String, Object> update(Object body) throws IOException {
        var update = parseUpdate(body);
        Path path = properties.resolveSiblingConfig("ui-preferences.yaml");
        require(path != null, "UI preferences path is unavailable");
        synchronized (ioLock) {
            var document = readDocument(path);
            if (update.favoriteMenus() != null) {
                document.put(FAVORITES, update.favoriteMenus());
            }
            if (update.chartIndicators() != null) {
                document.put(CHART, update.chartIndicators().toMap());
            }
            String nowUtc = Instant.now().toString();
            document.put(UPDATED_AT, nowUtc);
            String yaml = "# Managed by Alpharsix Admin Portal (" + nowUtc + ")\n"
                    + JsonYamlUtils.writeYaml(document);
            if (configHistoryService != null) {
                configHistoryService.snapshotBeforeWrite("ui_preferences", "ui_save");
            }
            SafePathUtils.writeStringAtomic(path, yaml);
            return response(document, path, true);
        }
    }

    private static Map<String, Object> readDocument(Path path) throws IOException {
        if (path == null || !Files.isRegularFile(path)) {
            return new LinkedHashMap<>();
        }
        return new LinkedHashMap<>(JsonYamlUtils.readYamlMap(Files.readString(path, StandardCharsets.UTF_8)));
    }

    private static UpdatePreferencesRequest parseUpdate(Object body) {
        require(body instanceof Map<?, ?>, "UI preferences request must be an object");
        var request = (Map<?, ?>) body;
        Object favorites = request.get(FAVORITES);
        Object chart = request.get(CHART);
        require(favorites != null || chart != null, "Provide favoriteMenus or chartIndicators");
        require(favorites == null || favorites instanceof List<?>, "favoriteMenus must be an array");
        return new UpdatePreferencesRequest(
                favorites == null ? null : validateAndNormalizeFavorites((List<?>) favorites),
                chart == null ? null : parseChart(chart, true));
    }

    private static ChartIndicatorPreferences parseChart(Object value, boolean strict) {
        require(!strict || value instanceof Map<?, ?>, "chartIndicators must be an object");
        Map<?, ?> chart = value instanceof Map<?, ?> m ? m : Map.of();
        require(!strict || CHART_KEYS.containsAll(chart.keySet()), "Unknown chartIndicators field");
        Object rawOverlays = chart.get("overlays");
        require(!strict || !chart.containsKey("overlays") || rawOverlays instanceof Map<?, ?>,
                "overlays must be an object");
        var overlays = new LinkedHashMap<>(DEFAULT_OVERLAYS);
        if (rawOverlays instanceof Map<?, ?> raw) {
            raw.forEach((key, flag) -> {
                boolean valid = key instanceof String && DEFAULT_OVERLAYS.containsKey(key) && flag instanceof Boolean;
                require(!strict || valid, "Invalid overlay key or value");
                if (valid) {
                    overlays.put((String) key, (Boolean) flag);
                }
            });
        }
        Object rawMode = chart.get("subMode");
        boolean validMode = rawMode instanceof String && SUB_MODES.contains(rawMode);
        require(!strict || !chart.containsKey("subMode") || validMode, "Invalid subMode");
        Object rawWindow = chart.get("candleWindow");
        boolean validWindow = rawWindow instanceof Integer && WINDOWS.contains(rawWindow);
        require(!strict || !chart.containsKey("candleWindow") || validWindow, "Invalid candleWindow");
        return new ChartIndicatorPreferences(Map.copyOf(overlays), validMode ? (String) rawMode : "MACD",
                validWindow ? (Integer) rawWindow : 60);
    }

    private static Map<String, Object> response(Map<String, Object> document, Path path, boolean saved) {
        var response = new LinkedHashMap<String, Object>();
        if (saved) {
            response.put("saved", true);
        }
        response.put("configured", document.containsKey(FAVORITES));
        response.put(FAVORITES, extractFavoriteMenus(document.get(FAVORITES)));
        response.put("chartIndicatorsConfigured", document.containsKey(CHART));
        response.put(CHART, parseChart(document.get(CHART), false).toMap());
        response.put(UPDATED_AT, document.get(UPDATED_AT) instanceof String t ? t : "");
        response.put("fileName", path == null ? "ui-preferences.yaml" : path.getFileName().toString());
        return response;
    }

    private static void require(boolean check, String message) {
        BizAssert.isTrue(check, ErrorCode.CONFIG_INVALID, message);
    }

    private static List<String> validateAndNormalizeFavorites(List<?> rawKeys) {
        Set<String> deduped = new LinkedHashSet<>();
        for (Object item : rawKeys) {
            require(item == null || item instanceof String, "favoriteMenus entries must be strings");
            if (!(item instanceof String raw) || raw.isBlank()) {
                continue;
            }
            String key = raw.trim();
            BizAssert.isTrue(key.startsWith("/") && key.length() <= MAX_KEY_LENGTH && isSafeMenuKey(key),
                    ErrorCode.CONFIG_INVALID, "非法菜单标识: " + key);
            if ("/dashboard".equals(key)) {
                continue;
            }
            deduped.add(key);
        }
        BizAssert.isTrue(deduped.size() <= MAX_FAVORITE_MENUS,
                ErrorCode.CONFIG_INVALID, "常用菜单最多支持 " + MAX_FAVORITE_MENUS + " 项");
        return new ArrayList<>(deduped);
    }

    private static List<String> extractFavoriteMenus(Object value) {
        if (!(value instanceof List<?> rawList)) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (Object item : rawList) {
            if (!(item instanceof String s) || s.isBlank()) {
                continue;
            }
            String key = s.trim();
            if (key.startsWith("/") && key.length() <= MAX_KEY_LENGTH && isSafeMenuKey(key) && !"/dashboard".equals(key)) {
                deduped.add(key);
                if (deduped.size() >= MAX_FAVORITE_MENUS) {
                    break;
                }
            }
        }
        return new ArrayList<>(deduped);
    }

    private static boolean isSafeMenuKey(String key) {
        for (int i = 0; i < key.length(); i++) {
            char ch = key.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return false;
            }
        }
        return true;
    }

    public record ChartIndicatorPreferences(Map<String, Boolean> overlays, String subMode, Integer candleWindow) {
        private Map<String, Object> toMap() {
            return Map.of("overlays", overlays, "subMode", subMode, "candleWindow", candleWindow);
        }
    }

    private record UpdatePreferencesRequest(List<String> favoriteMenus, ChartIndicatorPreferences chartIndicators) {}
}
