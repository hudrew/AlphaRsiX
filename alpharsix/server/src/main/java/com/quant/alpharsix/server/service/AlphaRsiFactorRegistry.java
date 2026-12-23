package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Loads the dimensionless factor whitelist & metadata from {@code config/alpha-rsi-factors.yaml}
 * (single source of truth shared with Python {@code alpharsix_rsi.domain.policies}).
 */
@Slf4j
public final class AlphaRsiFactorRegistry {

    public record FactorSpec(String key, String label, String kind) {}

    private static final List<FactorSpec> DEFAULT_SPECS = List.of(
            new FactorSpec("session_bucket", "交易盘口时段", "categorical"),
            new FactorSpec("hour_utc", "UTC 小时", "discrete_numeric"),
            new FactorSpec("weekday_utc", "UTC 星期", "discrete_numeric"),
            new FactorSpec("atr_pct_rank_60m", "ATR 60m 分位", "continuous"),
            new FactorSpec("atr_m1_pips", "M1 ATR (pips)", "continuous"),
            new FactorSpec("atr_m5_pips", "M5 ATR (pips)", "continuous"),
            new FactorSpec("move_5s_atr_ratio", "5s 波动 / ATR", "continuous"),
            new FactorSpec("move_30s_atr_ratio", "30s 波动 / ATR", "continuous"),
            new FactorSpec("spread_atr_ratio", "点差 / ATR", "continuous"),
            new FactorSpec("spread_pips", "点差 (pips)", "continuous"),
            new FactorSpec("dist_ema20_atr", "EMA20 偏离 / ATR", "continuous"),
            new FactorSpec("tick_rate_zscore_30s", "30s Tick 频率 Z-Score", "continuous"),
            new FactorSpec("regime_state", "行情五态", "categorical"),
            new FactorSpec("hold_duration_sec", "持仓时长 (秒)", "continuous"),
            new FactorSpec("mins_to_high_impact_event", "距下次高影响事件 (分)", "continuous"),
            new FactorSpec("mins_since_high_impact_event", "距上次高影响事件 (分)", "continuous")
    );

    private static final List<FactorSpec> LOADED_SPECS = loadSpecs();
    private static final Set<String> ALLOWED_KEYS = buildKeySet(LOADED_SPECS);

    private AlphaRsiFactorRegistry() {}

    public static List<FactorSpec> listFactors() {
        return LOADED_SPECS;
    }

    public static Set<String> allowedKeys() {
        return ALLOWED_KEYS;
    }

    public static boolean isAllowed(String key) {
        return key != null && ALLOWED_KEYS.contains(key);
    }

    private static Set<String> buildKeySet(List<FactorSpec> specs) {
        Set<String> keys = new LinkedHashSet<>();
        for (FactorSpec spec : specs) {
            keys.add(spec.key());
        }
        return Collections.unmodifiableSet(keys);
    }

    @SuppressWarnings("unchecked")
    private static List<FactorSpec> loadSpecs() {
        List<Path> candidates = List.of(
                Path.of("config", "alpha-rsi-factors.yaml"),
                Path.of("..", "config", "alpha-rsi-factors.yaml"),
                Path.of("..", "..", "config", "alpha-rsi-factors.yaml")
        );
        ObjectMapper yaml = JsonYamlUtils.yamlMapper();
        for (Path p : candidates) {
            if (!Files.isRegularFile(p)) continue;
            try {
                Map<String, Object> root = yaml.readValue(p.toFile(), Map.class);
                Object rawFactors = root != null ? root.get("factors") : null;
                if (rawFactors instanceof List<?> list && !list.isEmpty()) {
                    List<FactorSpec> parsed = new ArrayList<>();
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> m) {
                            String key = m.get("key") != null ? String.valueOf(m.get("key")).trim() : "";
                            String label = m.get("label") != null ? String.valueOf(m.get("label")).trim() : key;
                            String kind = m.get("kind") != null ? String.valueOf(m.get("kind")).trim() : "continuous";
                            if (!key.isEmpty()) {
                                parsed.add(new FactorSpec(key, label, kind));
                            }
                        }
                    }
                    if (!parsed.isEmpty()) {
                        return Collections.unmodifiableList(parsed);
                    }
                }
            } catch (Exception ex) {
                log.warn("Failed to read factor registry from {}, using defaults: {}", p, ex.getMessage());
            }
        }
        return DEFAULT_SPECS;
    }
}
