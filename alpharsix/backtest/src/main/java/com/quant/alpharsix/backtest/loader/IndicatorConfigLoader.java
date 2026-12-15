package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.common.util.AtomicFileUtils;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Loads and persists config/indicators-default.yaml.
 */
public final class IndicatorConfigLoader {
    private static final ObjectMapper YAML = JsonYamlMappers.yaml().copy()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private IndicatorConfigLoader() {}

    public static IndicatorConfig loadYaml(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return IndicatorConfig.defaults();
        }
        IndicatorConfig cfg = YAML.readValue(path.toFile(), IndicatorConfig.class);
        return cfg != null ? cfg : IndicatorConfig.defaults();
    }

    public static void saveYaml(Path path, IndicatorConfig cfg) throws IOException {
        AtomicFileUtils.writeBytesAtomic(path, YAML.writeValueAsBytes(cfg));
    }
}
