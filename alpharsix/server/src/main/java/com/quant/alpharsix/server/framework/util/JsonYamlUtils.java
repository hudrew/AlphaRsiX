package com.quant.alpharsix.server.framework.util;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.quant.alpharsix.ai.util.JsonYamlMappers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Reusable JSON & YAML serialization utilities bridging existing domain models (Jackson 2) cleanly.
 */
public final class JsonYamlUtils {

    private static final ObjectMapper JSON = JsonYamlMappers.prettyJson();
    private static final ObjectMapper YAML = JsonYamlMappers.yaml();

    private JsonYamlUtils() {}

    public static ObjectMapper jsonMapper() {
        return JSON;
    }

    public static ObjectMapper yamlMapper() {
        return YAML;
    }

    public static ObjectReader strictJsonReader() {
        return JSON.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature())
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    public static Map<String, Object> readJsonMap(String json) throws IOException {
        if (json == null || json.isBlank()) return Map.of();
        return JSON.readValue(json, new TypeReference<>() {});
    }

    public static Map<String, Object> readJsonMap(Path file) throws IOException {
        if (file == null || !Files.exists(file)) return null;
        return JSON.readValue(file.toFile(), new TypeReference<>() {});
    }

    public static Map<String, Object> readYamlMap(String yaml) throws IOException {
        if (yaml == null || yaml.isBlank()) return Map.of();
        return YAML.readValue(yaml, new TypeReference<>() {});
    }

    public static <T> T readJsonUnchecked(String json, Class<T> targetType) {
        try {
            return JSON.readValue(json, targetType);
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException("Failed to deserialize JSON into " + targetType.getSimpleName(), ex);
        }
    }

    public static Map<String, Object> readJsonMapUnchecked(String json) {
        try {
            return readJsonMap(json);
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException("Failed to deserialize JSON map", ex);
        }
    }

    public static String writeJsonUnchecked(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException("Failed to serialize JSON", ex);
        }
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
