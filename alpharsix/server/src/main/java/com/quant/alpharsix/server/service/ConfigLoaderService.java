package com.quant.alpharsix.server.service;

import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiSecretStore;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.IndicatorConfigLoader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.scheduler.SchedulerConfig;
import com.quant.alpharsix.common.util.AtomicFileUtils;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Fault-tolerant YAML configuration loader & AI model status summary builder.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfigLoaderService {

    private final AlpharsixServerProperties properties;
    private volatile String lastIndicatorLoadWarning = "";

    public String getLastIndicatorLoadWarning() {
        return lastIndicatorLoadWarning;
    }

    public void clearIndicatorLoadWarning() {
        this.lastIndicatorLoadWarning = "";
    }

    public InstrumentRegistry loadRegistrySafe() {
        Path path = properties.resolveInstrumentsPath();
        try {
            return Files.exists(path) ? InstrumentRegistry.loadYaml(path) : InstrumentRegistry.builtInDefaults();
        } catch (IOException e) {
            return InstrumentRegistry.builtInDefaults();
        }
    }

    public AlpharsixEngineConfig loadEngineConfigSafe() {
        Path path = properties.resolveEngineConfigPath();
        try {
            return Files.exists(path) ? EngineConfigLoader.loadYaml(path) : AlpharsixEngineConfig.defaults();
        } catch (IOException e) {
            return AlpharsixEngineConfig.defaults();
        }
    }

    public AiAdvisorConfig loadAiConfigSafe() {
        Path path = properties.resolveAiConfigPath();
        try {
            return Files.exists(path) ? AiAdvisorConfig.loadYaml(path) : AiAdvisorConfig.defaults();
        } catch (IOException e) {
            return AiAdvisorConfig.defaults();
        }
    }

    public IndicatorConfig loadIndicatorConfigSafe() {
        Path path = properties.resolveSiblingConfig("indicators-default.yaml");
        try {
            IndicatorConfig loaded = IndicatorConfigLoader.loadYaml(path);
            this.lastIndicatorLoadWarning = "";
            return loaded;
        } catch (Exception e) {
            Path backup = AtomicFileUtils.backupCorruptFileQuietly(path);
            String hint = backup != null ? (" (backup: " + backup.getFileName() + ")") : "";
            this.lastIndicatorLoadWarning = "指标提醒配置文件加载失败，已暂用默认值" + hint + ": " + e.getMessage();
            log.error("Failed to load indicator config from {}{}: {}", path, hint, e.getMessage());
            return IndicatorConfig.defaults();
        }
    }

    public SchedulerConfig loadSchedulerConfigSafe() {
        Path path = properties.resolveSiblingConfig("scheduler-default.yaml");
        try {
            return SchedulerConfig.loadYamlOrDefault(path);
        } catch (Exception ex) {
            log.warn("Failed to load {}, falling back to disabled scheduler: {}", path, ex.getMessage());
            return SchedulerConfig.defaultsDisabled();
        }
    }

    public Map<String, Object> buildAiConfigResponse(AiAdvisorConfig cfg) throws IOException {
        Path outputDir = properties.resolveOutputDir();
        Path aiConfigPath = properties.resolveAiConfigPath();
        Path cachePath = outputDir.resolve("ai_cache.jsonl");
        long entries = countFileLines(cachePath);
        long sizeBytes = Files.exists(cachePath) ? Files.size(cachePath) : 0L;
        Path secretPath = AiSecretStore.defaultSecretPath(aiConfigPath);

        List<Map<String, Object>> modelStatuses = new ArrayList<>();
        boolean dashscopeReady = !cfg.getDashscope().resolveApiKey().isBlank();
        boolean openaiReady = !cfg.getOpenai().resolveApiKey().isBlank();
        Map<String, Object> activeSummary = new LinkedHashMap<>();

        for (AiAdvisorConfig.ModelProfile m : cfg.getModels()) {
            String key = cfg.resolveApiKeyFor(m);
            String source = cfg.resolveApiKeySourceFor(m);
            boolean ready = cfg.isModelCredentialReady(m);
            boolean isActive = m.getId().equalsIgnoreCase(cfg.getActiveModelId());
            boolean isFallback = m.getId().equalsIgnoreCase(cfg.getFallbackModelId());
            if ("dashscope".equalsIgnoreCase(m.getVendor()) && !key.isBlank()) dashscopeReady = true;
            if (("openai".equalsIgnoreCase(m.getVendor()) || "deepseek".equalsIgnoreCase(m.getVendor())) && !key.isBlank()) openaiReady = true;

            Map<String, Object> st = new LinkedHashMap<>();
            st.put("id", m.getId());
            st.put("active", isActive);
            st.put("fallback", isFallback);
            st.put("resolvedBaseUrl", m.resolveBaseUrl());
            st.put("apiKeyConfigured", !key.isBlank());
            st.put("apiKeySource", source);
            st.put("maskedApiKey", AiSecretStore.maskKey(key));
            st.put("credentialReady", ready);
            st.put("effectiveTimeoutMs", m.effectiveTimeoutMs(cfg.getTimeoutMs()));
            modelStatuses.add(st);

            if (isActive) {
                activeSummary.put("id", m.getId());
                activeSummary.put("name", m.getName());
                activeSummary.put("vendor", m.getVendor());
                activeSummary.put("protocol", m.getProtocol());
                activeSummary.put("modelName", m.getModelName());
                activeSummary.put("credentialReady", ready);
                activeSummary.put("apiKeySource", source);
                activeSummary.put("maskedApiKey", AiSecretStore.maskKey(key));
            }
        }

        String rawYaml = Files.exists(aiConfigPath)
                ? Files.readString(aiConfigPath, StandardCharsets.UTF_8)
                : JsonYamlUtils.writeYaml(cfg);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("config", cfg);
        resp.put("modelStatuses", modelStatuses);
        resp.put("activeModelSummary", activeSummary);
        resp.put("presets", AiAdvisorConfig.builtInVendorPresets());
        resp.put("rawYaml", rawYaml);
        resp.put("secretFilePath", secretPath.toString());
        resp.put("secretFileExists", Files.exists(secretPath));
        resp.put("cachePath", cachePath.toString());
        resp.put("cacheEntries", entries);
        resp.put("cacheSizeBytes", sizeBytes);
        resp.put("dashscopeKeyConfigured", dashscopeReady);
        resp.put("openaiKeyConfigured", openaiReady);
        return resp;
    }

    public static long countFileLines(Path path) {
        if (path == null || !Files.exists(path)) return 0L;
        try (Stream<String> lines = Files.lines(path, StandardCharsets.UTF_8)) {
            return lines.filter(l -> !l.isBlank()).count();
        } catch (IOException e) {
            return 0L;
        }
    }
}
