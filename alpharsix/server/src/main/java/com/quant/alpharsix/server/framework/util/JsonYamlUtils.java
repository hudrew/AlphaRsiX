package com.quant.alpharsix.server.framework.util;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Reusable JSON & YAML serialization utilities bridging existing domain models (Jackson 2) cleanly.
 */
public final class JsonYamlUtils {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final ObjectMapper YAML = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    private JsonYamlUtils() {}

    public static ObjectMapper jsonMapper() {
        return JSON;
    }

    public static ObjectMapper yamlMapper() {
        return YAML;
    }

    public static Map<String, Object> readJsonMap(String json) throws IOException {
        if (json == null || json.isBlank()) return Map.of();
        return JSON.readValue(json, new TypeReference<>() {});
    }

    public static Map<String, Object> readJsonMap(Path file) throws IOException {
        if (file == null || !Files.exists(file)) return null;
        return JSON.readValue(file.toFile(), new TypeReference<>() {});
    }

    public static <T> T convertValue(Object source, Class<T> targetType) {
        return JSON.convertValue(source, targetType);
    }

    public static <T> T readYaml(String yaml, Class<T> targetType) throws IOException {
        return YAML.readValue(yaml, targetType);
    }

    public static String writeYaml(Object value) throws IOException {
        return YAML.writeValueAsString(value);
    }
}
