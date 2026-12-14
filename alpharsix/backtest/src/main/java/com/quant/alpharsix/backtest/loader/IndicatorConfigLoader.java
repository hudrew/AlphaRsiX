package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Loads and persists config/indicators-default.yaml.
 */
public final class IndicatorConfigLoader {
    private static final ObjectMapper YAML = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER))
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
        Files.createDirectories(path.getParent());
        YAML.writeValue(path.toFile(), cfg);
    }
}
