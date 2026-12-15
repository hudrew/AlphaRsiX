package com.quant.alpharsix.ai.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.quant.alpharsix.common.util.AtomicFileUtils;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Shared thread-safe Jackson 2 JSON & YAML ObjectMapper registry for extensions, backtest, and server.
 */
public final class JsonYamlMappers {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper PRETTY_JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final ObjectMapper ORDERED_JSON = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final ObjectMapper YAML = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    private JsonYamlMappers() {}

    public static ObjectMapper json() {
        return JSON;
    }

    public static ObjectMapper prettyJson() {
        return PRETTY_JSON;
    }

    public static ObjectMapper orderedJson() {
        return ORDERED_JSON;
    }

    public static ObjectMapper yaml() {
        return YAML;
    }

    public static void writeJsonAtomic(Path path, Object value) throws IOException {
        AtomicFileUtils.writeBytesAtomic(path, JSON.writeValueAsBytes(value));
    }

    public static void writePrettyJsonAtomic(Path path, Object value) throws IOException {
        AtomicFileUtils.writeBytesAtomic(path, PRETTY_JSON.writeValueAsBytes(value));
    }

    public static void writeYamlAtomic(Path path, Object value) throws IOException {
        AtomicFileUtils.writeBytesAtomic(path, YAML.writeValueAsBytes(value));
    }
}
