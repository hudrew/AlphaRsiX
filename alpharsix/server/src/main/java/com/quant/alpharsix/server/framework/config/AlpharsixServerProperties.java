package com.quant.alpharsix.server.framework.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;

/**
 * Typed configuration properties for {@code alpharsix-server}.
 */
@Data
@ConfigurationProperties(prefix = "alpharsix.server")
public class AlpharsixServerProperties {

    private String engineConfigPath = "config/alpharsix-engine-default.yaml";
    private String instrumentsPath = "config/instruments.yaml";
    private String aiConfigPath = "config/ai-advisor-default.yaml";
    private String tickDir = "data/ticks";
    private String warmupDir = "data/warmup";
    private String outputDir = "output";
    public static final String DEFAULT_SQL_SCHEMA_PATH = "sql/schema.sql";

    private String sqlSchemaPath = DEFAULT_SQL_SCHEMA_PATH;
    private String apiToken = "";
    private String viewerToken = "";
    private String configSecretKey = "";
    private boolean remoteAccess;
    private String liveSyncSchedulerEnabled = "";
    private int jobPoolSize = 2;
    private String rsiAgentUrl = "http://127.0.0.1:8095";
    private String rsiInternalToken = "";
    private String rsiEaRootDir = "";

    public Path resolveEngineConfigPath() {
        return Path.of(engineConfigPath);
    }

    public Path resolveConfigDir() {
        Path parent = resolveEngineConfigPath().getParent();
        return parent != null ? parent : Path.of("config");
    }

    public Path resolveSiblingConfig(String filename) {
        return resolveConfigDir().resolve(filename);
    }

    public Path resolveInstrumentsPath() {
        return Path.of(instrumentsPath);
    }

    public Path resolveAiConfigPath() {
        return Path.of(aiConfigPath);
    }

    public Path resolveTickDir() {
        return Path.of(tickDir);
    }

    public Path resolveWarmupDir() {
        return Path.of(warmupDir);
    }

    public Path resolveOutputDir() {
        return Path.of(outputDir);
    }

    public Path resolveSqlSchemaPath() {
        return Path.of(sqlSchemaPath);
    }

    public boolean isAuthEnabled() {
        return remoteAccess || (apiToken != null && !apiToken.isBlank())
                || (viewerToken != null && !viewerToken.isBlank());
    }
}
