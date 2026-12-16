package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.common.util.UtcFormatters;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

/**
 * Loads AlpharsixEngineConfig YAML and produces auditable EngineRunMeta with SHA-256 configHash.
 */
public final class EngineConfigLoader {

    private EngineConfigLoader() {}

    public static AlpharsixEngineConfig loadYaml(Path path) throws IOException {
        return JsonYamlMappers.yaml().readValue(path.toFile(), AlpharsixEngineConfig.class);
    }

    /** Parse the exact bounded bytes independently bound to a private custody grant. */
    public static AlpharsixEngineConfig loadYaml(byte[] bytes) throws IOException {
        return JsonYamlMappers.yaml().readValue(bytes, AlpharsixEngineConfig.class);
    }

    public static EngineRunMeta createRunMeta(AlpharsixEngineConfig config, String mode) {
        return createRunMeta(config, mode, System.currentTimeMillis());
    }

    static EngineRunMeta createRunMeta(AlpharsixEngineConfig config, String mode, long now) {
        try {
            String json = JsonYamlMappers.orderedJson().writeValueAsString(config);
            String hash = CryptoHashUtils.sha256Hex(json);
            // The config hash aids comparison, not uniqueness. Two tasks can start in the same millisecond.
            String runId = "run_" + UtcFormatters.UTC_COMPACT_SEC.format(Instant.ofEpochMilli(now))
                    + "_" + hash.substring(0, 8) + "_" + UUID.randomUUID().toString().replace("-", "");
            return new EngineRunMeta(runId, mode, config.getEngineVersion(), hash, json, now);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to build EngineRunMeta", e);
        }
    }
}
