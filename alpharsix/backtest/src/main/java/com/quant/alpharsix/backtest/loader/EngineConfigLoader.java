package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/**
 * Loads AlpharsixEngineConfig YAML and produces auditable EngineRunMeta with SHA-256 configHash.
 */
public final class EngineConfigLoader {
    private static final DateTimeFormatter RUN_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);

    private EngineConfigLoader() {}

    public static AlpharsixEngineConfig loadYaml(Path path) throws IOException {
        ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());
        return yamlMapper.readValue(path.toFile(), AlpharsixEngineConfig.class);
    }

    public static EngineRunMeta createRunMeta(AlpharsixEngineConfig config, String mode) {
        try {
            ObjectMapper jsonMapper = new ObjectMapper();
            jsonMapper.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
            String json = jsonMapper.writeValueAsString(config);

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String hash = HexFormat.of().formatHex(md.digest(json.getBytes(StandardCharsets.UTF_8)));
            long now = System.currentTimeMillis();
            String runId = "run_" + RUN_TS_FMT.format(Instant.ofEpochMilli(now)) + "_" + hash.substring(0, 8);
            return new EngineRunMeta(runId, mode, config.getEngineVersion(), hash, json, now);
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Failed to build EngineRunMeta", e);
        }
    }
}
