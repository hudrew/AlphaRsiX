package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.ai.util.JsonYamlMappers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.LoggerFactory;

final class MacroSensitivity {
    private static final Map<String, Integer> METALS = Map.of("DXY", -1, "US10Y", -1, "VIX", 1);
    private static final Map<String, Map<String, Integer>> DEFAULTS = Map.of(
            "XAUUSD", METALS, "XAGUSD", METALS,
            "USDJPY", Map.of("DXY", 1, "US10Y", 1, "VIX", -1),
            "AUDUSD", Map.of("VIX", -1), "GBPJPY", Map.of("VIX", -1),
            "USDCAD", Map.of("DXY", 1, "WTI", -1));
    private static final Set<String> FACTORS = Set.of("DXY", "US10Y", "VIX", "WTI");
    private final Map<String, Map<String, Integer>> weights;

    private MacroSensitivity(Map<String, Map<String, Integer>> weights) {
        this.weights = weights;
    }

    static MacroSensitivity load(Path path) {
        if (path == null || !Files.isRegularFile(path)) return new MacroSensitivity(DEFAULTS);
        try {
            if (Files.size(path) > 64 * 1024) throw new IllegalArgumentException("Macro sensitivity exceeds 64 KiB");
            var symbols = JsonYamlMappers.yaml().readTree(path.toFile()).path("symbols");
            if (!symbols.isObject() || symbols.isEmpty()) throw new IllegalArgumentException("Expected symbols mapping");
            var parsed = new LinkedHashMap<>(DEFAULTS);
            symbols.properties().forEach(entry -> {
                if (!entry.getKey().matches("[A-Z0-9][A-Z0-9._-]{1,23}")
                        || !entry.getValue().isObject() || entry.getValue().isEmpty()) {
                    throw new IllegalArgumentException("Invalid symbol weights");
                }
                var row = new LinkedHashMap<String, Integer>();
                entry.getValue().properties().forEach(factor -> {
                    var weight = factor.getValue();
                    if (!FACTORS.contains(factor.getKey()) || !weight.isIntegralNumber()
                            || !weight.canConvertToInt() || weight.intValue() == 0 || Math.abs((long) weight.intValue()) > 10) {
                        throw new IllegalArgumentException("Invalid factor weight");
                    }
                    row.put(factor.getKey(), weight.intValue());
                });
                parsed.put(entry.getKey(), Map.copyOf(row));
            });
            return new MacroSensitivity(Map.copyOf(parsed));
        } catch (Exception ex) {
            LoggerFactory.getLogger(MacroSensitivity.class).warn("Invalid macro sensitivity; using built-in weights");
            return new MacroSensitivity(DEFAULTS);
        }
    }

    List<String> symbols() {
        return weights.keySet().stream().sorted().toList();
    }

    MacroFactorService.SymbolMacroBias evaluate(String symbol, Map<String, Object> context) {
        var row = weights.getOrDefault(symbol == null ? "" : symbol.toUpperCase(Locale.ROOT), Map.of());
        var values = new LinkedHashMap<String, Double>();
        if (context != null && !Boolean.TRUE.equals(context.get("stale")) && context.get("factors") instanceof List<?> factors) {
            for (Object item : factors) {
                if (item instanceof Map<?, ?> f && Boolean.TRUE.equals(f.get("ok")) && f.get("code") instanceof String code
                        && f.get("changePct") instanceof Number pct && Double.isFinite(pct.doubleValue())) {
                    values.put(code, pct.doubleValue());
                }
            }
        }
        List<String> used = new ArrayList<>(), missing = new ArrayList<>();
        int denominator = 0;
        double score = 0;
        for (String factor : row.keySet().stream().sorted().toList()) {
            Double pct = values.get(factor);
            if (pct == null) {
                missing.add(factor);
                continue;
            }
            int weight = row.get(factor);
            used.add(factor);
            score += weight * pct;
            denominator += Math.abs(weight);
        }
        score = denominator == 0 ? 0 : score / denominator;
        return new MacroFactorService.SymbolMacroBias(
                denominator == 0 ? "UNKNOWN" : score > 0 ? "BULLISH" : score < 0 ? "BEARISH" : "NEUTRAL",
                score, List.copyOf(used), List.copyOf(missing));
    }
}
