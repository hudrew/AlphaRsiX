package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Persists chart drawings (trendlines & Fibonacci retracements) scoped by (symbol, timeframe).
 * Uses PostgreSQL (t_chart_drawing) when enabled, with atomic JSON fallback (output/chart_drawings.json).
 */
@Slf4j
@Service
public class ChartDrawingsService {
    private static final String BACKEND_PG = "POSTGRESQL";
    private static final String BACKEND_JSON = "JSON_FILE";
    private static final int MAX_DRAWINGS = 64;
    private static final int MAX_FIB_INPUT_LEVELS = 32;
    private static final long MAX_TIME_MS = 8_640_000_000_000_000L;
    private static final Pattern SCOPE_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9-]{1,80}$");
    private static final List<Double> ALLOWED_FIB_LEVELS = List.of(0.0, 0.236, 0.382, 0.5, 0.618, 0.786, 1.0);
    private static final Set<String> VALID_KINDS = Set.of("trend", "fib");

    private final AlpharsixServerProperties properties;
    private final ObjectProvider<JdbcClient> jdbcClientProvider;
    private final Object ioLock = new Object();

    public ChartDrawingsService(
            AlpharsixServerProperties properties,
            ObjectProvider<JdbcClient> jdbcClientProvider
    ) {
        this.properties = properties;
        this.jdbcClientProvider = jdbcClientProvider;
    }

    public Map<String, Object> getDrawings(String rawSymbol, String rawTimeframe) throws IOException {
        String symbol = requireScope(rawSymbol, "symbol");
        String timeframe = requireScope(rawTimeframe, "timeframe");
        synchronized (ioLock) {
            JdbcClient db = jdbc();
            if (db != null) {
                try {
                    Optional<StoredScope> row = db.sql("""
                                    SELECT drawings_json, updated_at_utc_ms
                                    FROM t_chart_drawing
                                    WHERE scope_symbol = :symbol AND scope_timeframe = :timeframe
                                    """)
                            .param("symbol", symbol)
                            .param("timeframe", timeframe)
                            .query((rs, i) -> new StoredScope(rs.getString("drawings_json"), rs.getLong("updated_at_utc_ms")))
                            .optional();
                    if (row.isPresent()) {
                        List<Map<String, Object>> drawings = parseStoredList(row.get().drawingsJson());
                        return buildResponse(symbol, timeframe, drawings, row.get().updatedAtUtcMs(), BACKEND_PG, false);
                    }
                    return buildResponse(symbol, timeframe, List.of(), 0L, BACKEND_PG, false);
                } catch (Exception ex) {
                    log.warn("Failed to read chart drawings from PostgreSQL, falling back to JSON: {}", ex.getMessage());
                }
            }
            Map<String, StoredScope> fileMap = readJsonFile(filePath());
            StoredScope entry = fileMap.get(scopeKey(symbol, timeframe));
            if (entry == null) {
                return buildResponse(symbol, timeframe, List.of(), 0L, BACKEND_JSON, false);
            }
            return buildResponse(symbol, timeframe, parseStoredList(entry.drawingsJson()), entry.updatedAtUtcMs(), BACKEND_JSON, false);
        }
    }

    public Map<String, Object> saveDrawings(Object body) throws IOException {
        BizAssert.isTrue(body instanceof Map<?, ?>, ErrorCode.CONFIG_INVALID, "绘图保存请求必须为对象");
        Map<?, ?> req = (Map<?, ?>) body;
        String symbol = requireScope(req.get("symbol") instanceof String s ? s : null, "symbol");
        String timeframe = requireScope(req.get("timeframe") instanceof String s ? s : null, "timeframe");
        Object rawDrawings = req.get("drawings");
        BizAssert.isTrue(rawDrawings instanceof List<?>, ErrorCode.CONFIG_INVALID, "drawings 必须为数组");
        List<Map<String, Object>> validated = validateDrawings((List<?>) rawDrawings);
        String json = JsonYamlUtils.writeJsonUnchecked(validated);
        long now = System.currentTimeMillis();

        synchronized (ioLock) {
            // File mirror I/O stays outside any DB transaction.
            Path path = filePath();
            Map<String, StoredScope> fileMap = readJsonFile(path);
            fileMap.put(scopeKey(symbol, timeframe), new StoredScope(json, now));
            writeJsonFile(path, fileMap);

            JdbcClient db = jdbc();
            String backend = BACKEND_JSON;
            if (db != null) {
                db.sql("""
                                INSERT INTO t_chart_drawing (scope_symbol, scope_timeframe, drawings_json, updated_at_utc_ms)
                                VALUES (:symbol, :timeframe, :json, :updatedAt)
                                ON CONFLICT (scope_symbol, scope_timeframe) DO UPDATE SET
                                    drawings_json = EXCLUDED.drawings_json,
                                    updated_at_utc_ms = EXCLUDED.updated_at_utc_ms
                                """)
                        .param("symbol", symbol)
                        .param("timeframe", timeframe)
                        .param("json", json)
                        .param("updatedAt", now)
                        .update();
                backend = BACKEND_PG;
            }
            return buildResponse(symbol, timeframe, validated, now, backend, true);
        }
    }

    private JdbcClient jdbc() {
        return jdbcClientProvider != null ? jdbcClientProvider.getIfAvailable() : null;
    }

    private Path filePath() {
        return properties.resolveOutputDir().resolve("chart_drawings.json");
    }

    private static String scopeKey(String symbol, String timeframe) {
        return symbol + ":" + timeframe;
    }

    private static String requireScope(String value, String field) {
        BizAssert.isTrue(value != null && SCOPE_PATTERN.matcher(value).matches(),
                ErrorCode.CONFIG_INVALID, "非法绘图作用域字段: " + field);
        return value;
    }

    private static List<Map<String, Object>> validateDrawings(List<?> rawList) {
        BizAssert.isTrue(rawList.size() <= MAX_DRAWINGS,
                ErrorCode.CONFIG_INVALID, "单个品种与周期最多支持 " + MAX_DRAWINGS + " 个绘图对象");
        List<Map<String, Object>> normalized = new ArrayList<>(rawList.size());
        Set<String> seenIds = new LinkedHashSet<>();
        for (Object item : rawList) {
            BizAssert.isTrue(item instanceof Map<?, ?>, ErrorCode.CONFIG_INVALID, "绘图项必须为对象");
            Map<?, ?> m = (Map<?, ?>) item;
            Object rawId = m.get("id");
            BizAssert.isTrue(rawId instanceof String id && ID_PATTERN.matcher(id).matches(),
                    ErrorCode.CONFIG_INVALID, "非法绘图 ID");
            String id = (String) rawId;
            BizAssert.isTrue(seenIds.add(id), ErrorCode.CONFIG_INVALID, "重复的绘图 ID: " + id);

            Object rawKind = m.get("kind");
            BizAssert.isTrue(rawKind instanceof String k && VALID_KINDS.contains(k),
                    ErrorCode.CONFIG_INVALID, "不支持的绘图类型");
            String kind = (String) rawKind;

            Map<String, Object> from = parsePoint(m.get("from"), "from");
            Map<String, Object> to = parsePoint(m.get("to"), "to");
            long t1 = (Long) from.get("timeMs");
            long t2 = (Long) to.get("timeMs");
            double p1 = (Double) from.get("price");
            double p2 = (Double) to.get("price");
            BizAssert.isTrue(!(t1 == t2 && Double.compare(p1, p2) == 0),
                    ErrorCode.CONFIG_INVALID, "绘图起点与终点不能重合");

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", id);
            entry.put("kind", kind);
            entry.put("from", from);
            entry.put("to", to);
            if ("fib".equals(kind)) {
                BizAssert.isTrue(t1 != t2 && Double.compare(p1, p2) != 0,
                        ErrorCode.CONFIG_INVALID, "斐波那契回撤需要不同时间与不同价格的两个锚点");
                Object rawLevels = m.get("levels");
                BizAssert.isTrue(rawLevels instanceof List<?>, ErrorCode.CONFIG_INVALID, "levels 必须为数组");
                List<?> lvlList = (List<?>) rawLevels;
                BizAssert.isTrue(lvlList.size() <= MAX_FIB_INPUT_LEVELS,
                        ErrorCode.CONFIG_INVALID, "fib levels 超出上限");
                List<Double> levels = parseFibLevels(lvlList);
                entry.put("levels", levels);
            }
            normalized.add(entry);
        }
        return normalized;
    }

    private static Map<String, Object> parsePoint(Object raw, String label) {
        BizAssert.isTrue(raw instanceof Map<?, ?>, ErrorCode.CONFIG_INVALID, label + " 必须为对象");
        Map<?, ?> p = (Map<?, ?>) raw;
        Object rawTime = p.get("timeMs");
        Object rawPrice = p.get("price");
        BizAssert.isTrue(rawTime instanceof Integer || rawTime instanceof Long,
                ErrorCode.CONFIG_INVALID, label + ".timeMs 必须为整数");
        long timeMs = ((Number) rawTime).longValue();
        BizAssert.isTrue(timeMs >= 0L && timeMs <= MAX_TIME_MS,
                ErrorCode.CONFIG_INVALID, label + ".timeMs 超出有效范围");
        BizAssert.isTrue(rawPrice instanceof Number, ErrorCode.CONFIG_INVALID, label + ".price 必须为数值");
        double price = ((Number) rawPrice).doubleValue();
        BizAssert.isTrue(Double.isFinite(price) && price > 0.0,
                ErrorCode.CONFIG_INVALID, label + ".price 必须为正有限数");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("timeMs", timeMs);
        out.put("price", price);
        return out;
    }

    private static List<Double> parseFibLevels(List<?> rawLevels) {
        Set<Double> matched = new LinkedHashSet<>();
        for (Object lvl : rawLevels) {
            BizAssert.isTrue(lvl instanceof Number, ErrorCode.CONFIG_INVALID, "fib level 必须为数值");
            double v = ((Number) lvl).doubleValue();
            Double canonical = ALLOWED_FIB_LEVELS.stream()
                    .filter(a -> Math.abs(a - v) < 1e-9)
                    .findFirst()
                    .orElse(null);
            BizAssert.isTrue(canonical != null, ErrorCode.CONFIG_INVALID, "非法的斐波那契回撤档位: " + v);
            matched.add(canonical);
        }
        return ALLOWED_FIB_LEVELS.stream().filter(matched::contains).toList();
    }

    private static List<Map<String, Object>> parseStoredList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> list = JsonYamlUtils.jsonMapper().readValue(json, new TypeReference<>() {});
            return list != null ? list : List.of();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static Map<String, StoredScope> readJsonFile(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return new LinkedHashMap<>();
        }
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8);
            Map<String, Map<String, Object>> raw = JsonYamlUtils.jsonMapper().readValue(content, new TypeReference<>() {});
            Map<String, StoredScope> out = new LinkedHashMap<>();
            if (raw != null) {
                raw.forEach((k, v) -> {
                    String json = JsonYamlUtils.writeJsonUnchecked(v.getOrDefault("drawings", List.of()));
                    long ts = v.get("updatedAtUtcMs") instanceof Number n ? n.longValue() : 0L;
                    out.put(k, new StoredScope(json, ts));
                });
            }
            return out;
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private static void writeJsonFile(Path path, Map<String, StoredScope> map) throws IOException {
        if (path == null) {
            return;
        }
        Map<String, Object> serialized = new LinkedHashMap<>();
        map.forEach((k, v) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("drawings", parseStoredList(v.drawingsJson()));
            entry.put("updatedAtUtcMs", v.updatedAtUtcMs());
            serialized.put(k, entry);
        });
        SafePathUtils.writeStringAtomic(path, JsonYamlUtils.jsonMapper().writerWithDefaultPrettyPrinter().writeValueAsString(serialized));
    }

    private static Map<String, Object> buildResponse(
            String symbol,
            String timeframe,
            List<Map<String, Object>> drawings,
            long updatedAtUtcMs,
            String storageBackend,
            boolean saved
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (saved) {
            out.put("saved", true);
        }
        out.put("symbol", symbol);
        out.put("timeframe", timeframe);
        out.put("drawings", drawings);
        out.put("updatedAtUtcMs", updatedAtUtcMs);
        out.put("storageBackend", storageBackend);
        return out;
    }

    private record StoredScope(String drawingsJson, long updatedAtUtcMs) {}
}
