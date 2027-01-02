package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.ConfigHistoryService;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizAssert;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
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
import java.util.Optional;
import java.util.Set;

/**
 * UI preferences service backed by PostgreSQL (t_ui_preference) when enabled,
 * with atomic YAML file mirror/fallback (config/ui-preferences.yaml).
 */
@Slf4j
@Service
public class UiPreferencesService {
    private static final String DEFAULT_PROFILE_KEY = "default";
    private static final String BACKEND_PG = "POSTGRESQL";
    private static final String BACKEND_YAML = "YAML_FILE";
    private static final String FAVORITES = "favoriteMenus";
    private static final String CHART = "chartIndicators";
    private static final String CHART_PRESETS = "chartPresets";
    private static final String UPDATED_AT = "updatedAtUtc";
    private static final int MAX_FAVORITE_MENUS = 12;
    private static final int MAX_CHART_PRESETS = 8;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_PRESET_ID_LENGTH = 64;
    private static final int MAX_PRESET_NAME_LENGTH = 40;
    private static final Map<String, Boolean> DEFAULT_OVERLAYS = Map.of(
            "ema", false, "boll", false, "vwap", false, "vpvr", false, "keyLevels", false,
            "bombs", false, "bands", false, "signals", false, "calendar", false, "ribbon", false);
    private static final Set<String> SUB_MODES = Set.of("NONE", "MACD", "RSI", "KDJ", "VOL", "ORDERFLOW", "ALPHARSIX", "ATR");
    private static final Set<Integer> WINDOWS = Set.of(0, 60, 120, 240);
    private static final Set<String> CHART_KEYS = Set.of("overlays", "subMode", "candleWindow");
    private static final Set<String> PRESET_KEYS = Set.of("id", "name", "prefs");

    private final AlpharsixServerProperties properties;
    private final ConfigHistoryService configHistoryService;
    private final ObjectProvider<JdbcClient> jdbcClientProvider;
    private final Object ioLock = new Object();

    public UiPreferencesService(
            AlpharsixServerProperties properties,
            ConfigHistoryService configHistoryService,
            ObjectProvider<JdbcClient> jdbcClientProvider
    ) {
        this.properties = properties;
        this.configHistoryService = configHistoryService;
        this.jdbcClientProvider = jdbcClientProvider;
    }

    public Map<String, Object> read() throws IOException {
        Path path = properties.resolveSiblingConfig("ui-preferences.yaml");
        synchronized (ioLock) {
            JdbcClient db = jdbc();
            if (db != null) {
                try {
                    Optional<Map<String, Object>> fromDb = readFromDb(db);
                    if (fromDb.isPresent()) {
                        return response(fromDb.get(), path, false, BACKEND_PG);
                    }
                    Map<String, Object> yamlDoc = readDocument(path);
                    if (!yamlDoc.isEmpty()) {
                        upsertDb(db, yamlDoc);
                    }
                    return response(yamlDoc, path, false, BACKEND_PG);
                } catch (Exception ex) {
                    log.warn("Failed to read UI preferences from PostgreSQL, falling back to YAML: {}", ex.getMessage());
                }
            }
            return response(readDocument(path), path, false, BACKEND_YAML);
        }
    }

    public Map<String, Object> update(Object body) throws IOException {
        var update = parseUpdate(body);
        Path path = properties.resolveSiblingConfig("ui-preferences.yaml");
        require(path != null, "UI preferences path is unavailable");
        synchronized (ioLock) {
            JdbcClient db = jdbc();
            Map<String, Object> document;
            if (db != null) {
                try {
                    document = readFromDb(db).orElseGet(() -> readDocumentQuietly(path));
                } catch (Exception ex) {
                    log.warn("Failed to load existing UI preferences from PostgreSQL before update: {}", ex.getMessage());
                    document = readDocument(path);
                }
            } else {
                document = readDocument(path);
            }
            if (update.favoriteMenus() != null) {
                document.put(FAVORITES, update.favoriteMenus());
            }
            if (update.chartIndicators() != null) {
                document.put(CHART, update.chartIndicators().toMap());
            }
            if (update.chartPresets() != null) {
                document.put(CHART_PRESETS, update.chartPresets().stream()
                        .map(ChartIndicatorPreset::toMap)
                        .toList());
            }
            String nowUtc = Instant.now().toString();
            document.put(UPDATED_AT, nowUtc);
            String yaml = "# Managed by Alpharsix Admin Portal (" + nowUtc + ")\n"
                    + JsonYamlUtils.writeYaml(document);
            // File I/O stays outside any database transaction.
            if (configHistoryService != null) {
                configHistoryService.snapshotBeforeWrite("ui_preferences", "ui_save");
            }
            SafePathUtils.writeStringAtomic(path, yaml);

            String backend = BACKEND_YAML;
            if (db != null) {
                upsertDb(db, document);
                backend = BACKEND_PG;
            }
            return response(document, path, true, backend);
        }
    }

    /**
     * Re-sync PostgreSQL row after a config-history YAML rollback.
     * File I/O completes before touching the database.
     */
    public void syncAfterConfigRollback() {
        JdbcClient db = jdbc();
        if (db == null) {
            return;
        }
        Path path = properties.resolveSiblingConfig("ui-preferences.yaml");
        synchronized (ioLock) {
            try {
                Map<String, Object> document = readDocument(path);
                upsertDb(db, document);
            } catch (Exception ex) {
                log.warn("Failed to sync UI preferences to PostgreSQL after rollback: {}", ex.getMessage());
            }
        }
    }

    private JdbcClient jdbc() {
        return jdbcClientProvider != null ? jdbcClientProvider.getIfAvailable() : null;
    }

    private Optional<Map<String, Object>> readFromDb(JdbcClient db) {
        return db.sql("""
                        SELECT favorite_menus_json, chart_indicators_json, chart_presets_json,
                               favorites_configured, chart_configured, updated_at_utc_ms
                        FROM t_ui_preference
                        WHERE profile_key = :key
                        """)
                .param("key", DEFAULT_PROFILE_KEY)
                .query((rs, rowNum) -> {
                    Map<String, Object> doc = new LinkedHashMap<>();
                    boolean favConfigured = rs.getBoolean("favorites_configured");
                    boolean chartConfigured = rs.getBoolean("chart_configured");
                    if (favConfigured) {
                        doc.put(FAVORITES, parseJsonList(rs.getString("favorite_menus_json")));
                    }
                    if (chartConfigured) {
                        doc.put(CHART, JsonYamlUtils.readJsonMapUnchecked(rs.getString("chart_indicators_json")));
                    }
                    List<Object> presets = parseJsonList(rs.getString("chart_presets_json"));
                    if (!presets.isEmpty()) {
                        doc.put(CHART_PRESETS, presets);
                    }
                    long updatedAtMs = rs.getLong("updated_at_utc_ms");
                    if (updatedAtMs > 0L) {
                        doc.put(UPDATED_AT, Instant.ofEpochMilli(updatedAtMs).toString());
                    }
                    return doc;
                })
                .optional();
    }

    private void upsertDb(JdbcClient db, Map<String, Object> document) {
        boolean favConfigured = document.containsKey(FAVORITES);
        boolean chartConfigured = document.containsKey(CHART);
        List<String> favorites = extractFavoriteMenus(document.get(FAVORITES));
        Map<String, Object> chartMap = parseChart(document.get(CHART), false).toMap();
        Object rawPresets = document.get(CHART_PRESETS);
        List<Map<String, Object>> presets = rawPresets instanceof List<?> list
                ? parsePresets(list, false).stream().map(ChartIndicatorPreset::toMap).toList()
                : List.of();
        long updatedAtMs = parseUpdatedAtMs(document.get(UPDATED_AT));

        db.sql("""
                        INSERT INTO t_ui_preference (
                            profile_key, favorite_menus_json, chart_indicators_json, chart_presets_json,
                            favorites_configured, chart_configured, version, updated_at_utc_ms
                        ) VALUES (
                            :key, :favorites, :chart, :presets,
                            :favConfigured, :chartConfigured, 1, :updatedAt
                        )
                        ON CONFLICT (profile_key) DO UPDATE SET
                            favorite_menus_json = EXCLUDED.favorite_menus_json,
                            chart_indicators_json = EXCLUDED.chart_indicators_json,
                            chart_presets_json = EXCLUDED.chart_presets_json,
                            favorites_configured = EXCLUDED.favorites_configured,
                            chart_configured = EXCLUDED.chart_configured,
                            version = t_ui_preference.version + 1,
                            updated_at_utc_ms = EXCLUDED.updated_at_utc_ms
                        """)
                .param("key", DEFAULT_PROFILE_KEY)
                .param("favorites", JsonYamlUtils.writeJsonUnchecked(favorites))
                .param("chart", JsonYamlUtils.writeJsonUnchecked(chartMap))
                .param("presets", JsonYamlUtils.writeJsonUnchecked(presets))
                .param("favConfigured", favConfigured)
                .param("chartConfigured", chartConfigured)
                .param("updatedAt", updatedAtMs)
                .update();
    }

    private static List<Object> parseJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Object> list = JsonYamlUtils.jsonMapper().readValue(
                    json, new com.fasterxml.jackson.core.type.TypeReference<List<Object>>() {});
            return list != null ? list : List.of();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static long parseUpdatedAtMs(Object raw) {
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Instant.parse(s).toEpochMilli();
            } catch (Exception ignored) {
                return System.currentTimeMillis();
            }
        }
        return System.currentTimeMillis();
    }

    private static Map<String, Object> readDocumentQuietly(Path path) {
        try {
            return readDocument(path);
        } catch (IOException ex) {
            return new LinkedHashMap<>();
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
        Object presets = request.get(CHART_PRESETS);
        require(favorites != null || chart != null || presets != null,
                "Provide favoriteMenus, chartIndicators, or chartPresets");
        require(favorites == null || favorites instanceof List<?>, "favoriteMenus must be an array");
        require(presets == null || presets instanceof List<?>, "chartPresets must be an array");
        return new UpdatePreferencesRequest(
                favorites == null ? null : validateAndNormalizeFavorites((List<?>) favorites),
                chart == null ? null : parseChart(chart, true),
                presets == null ? null : parsePresets((List<?>) presets, true));
    }

    private static List<ChartIndicatorPreset> parsePresets(List<?> rawList, boolean strict) {
        require(!strict || rawList.size() <= MAX_CHART_PRESETS,
                "chartPresets supports at most " + MAX_CHART_PRESETS + " presets");
        List<ChartIndicatorPreset> result = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        for (Object item : rawList) {
            if (!(item instanceof Map<?, ?> map)) {
                require(!strict, "Each chartPreset must be an object");
                continue;
            }
            require(!strict || PRESET_KEYS.containsAll(map.keySet()), "Unknown chartPreset field");
            Object rawId = map.get("id");
            Object rawName = map.get("name");
            Object rawPrefs = map.get("prefs");
            boolean validId = rawId instanceof String id && !id.isBlank()
                    && id.trim().length() <= MAX_PRESET_ID_LENGTH && isSafeMenuKey(id.trim());
            boolean validName = rawName instanceof String name && !name.isBlank()
                    && name.trim().length() <= MAX_PRESET_NAME_LENGTH && isSafeMenuKey(name.trim());
            if (!validId || !validName) {
                require(!strict, "Invalid chartPreset id or name");
                continue;
            }
            String id = ((String) rawId).trim();
            String name = ((String) rawName).trim();
            if (!seenIds.add(id)) {
                require(!strict, "Duplicate chartPreset id: " + id);
                continue;
            }
            require(!strict || rawPrefs instanceof Map<?, ?>, "chartPreset prefs must be an object");
            ChartIndicatorPreferences prefs = parseChart(rawPrefs, strict);
            result.add(new ChartIndicatorPreset(id, name, prefs));
            if (result.size() >= MAX_CHART_PRESETS) {
                break;
            }
        }
        return result;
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
        return new ChartIndicatorPreferences(Map.copyOf(overlays), validMode ? (String) rawMode : "NONE",
                validWindow ? (Integer) rawWindow : 60);
    }

    private static Map<String, Object> response(Map<String, Object> document, Path path, boolean saved, String storageBackend) {
        var response = new LinkedHashMap<String, Object>();
        if (saved) {
            response.put("saved", true);
        }
        response.put("configured", document.containsKey(FAVORITES));
        response.put(FAVORITES, extractFavoriteMenus(document.get(FAVORITES)));
        response.put("chartIndicatorsConfigured", document.containsKey(CHART));
        response.put(CHART, parseChart(document.get(CHART), false).toMap());
        Object rawPresets = document.get(CHART_PRESETS);
        List<Map<String, Object>> presets = rawPresets instanceof List<?> list
                ? parsePresets(list, false).stream().map(ChartIndicatorPreset::toMap).toList()
                : List.of();
        response.put(CHART_PRESETS, presets);
        response.put(UPDATED_AT, document.get(UPDATED_AT) instanceof String t ? t : "");
        response.put("fileName", path == null ? "ui-preferences.yaml" : path.getFileName().toString());
        response.put("storageBackend", storageBackend);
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

    public record ChartIndicatorPreset(String id, String name, ChartIndicatorPreferences prefs) {
        private Map<String, Object> toMap() {
            return Map.of("id", id, "name", name, "prefs", prefs.toMap());
        }
    }

    private record UpdatePreferencesRequest(
            List<String> favoriteMenus,
            ChartIndicatorPreferences chartIndicators,
            List<ChartIndicatorPreset> chartPresets) {}
}
