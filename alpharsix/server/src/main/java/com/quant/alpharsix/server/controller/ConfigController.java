package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiSecretStore;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.IndicatorConfigLoader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.common.exception.BizAssert;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Configuration management endpoints for instruments, 3-tier alpharsix engine parameters, AI models, and streaming indicators.
 */
@Tag(name = "Configuration", description = "品种规格、三层行情参数、AI 配置与指标参数中心")
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ConfigController {

    private final AlpharsixPortalContext ctx;

    @Operation(summary = "查询全部品种规格")
    @GetMapping("/instruments")
    public Map<String, Object> getInstruments() throws IOException {
        InstrumentRegistry reg = ctx.loadRegistrySafe();
        Path instPath = ctx.getInstrumentsPath();
        String specSha256 = (instPath != null && Files.isRegularFile(instPath))
                ? CryptoHashUtils.sha256Hex(instPath)
                : CryptoHashUtils.sha256Hex(JsonYamlUtils.writeYaml(Map.of("instruments", new ArrayList<>(reg.all())))
                        .getBytes(StandardCharsets.UTF_8));
        return Map.of("instruments", new ArrayList<>(reg.all()), "specSha256", specSha256);
    }

    @AuditLog(module = "CONFIG", action = "UPDATE_INSTRUMENTS")
    @Operation(summary = "更新品种规格配置")
    @PutMapping("/instruments")
    public Map<String, Object> putInstruments(@RequestBody String body) throws IOException {
        InstrumentsPayload payload = JsonYamlUtils.jsonMapper()
                .readValue(body, InstrumentsPayload.class);
        BizAssert.isTrue(payload != null && payload.instruments() != null && !payload.instruments().isEmpty(),
                ErrorCode.CONFIG_INVALID, "instruments list cannot be empty");

        List<InstrumentSpec> validated = new ArrayList<>();
        for (InstrumentSpec spec : payload.instruments()) {
            BizAssert.notBlank(spec.symbol(), ErrorCode.CONFIG_INVALID, "Symbol cannot be blank");
            validated.add(new InstrumentSpec(
                    spec.symbol().trim().toUpperCase(Locale.ROOT),
                    spec.assetClass(),
                    spec.profile(),
                    spec.baseCurrency().trim().toUpperCase(Locale.ROOT),
                    spec.quoteCurrency().trim().toUpperCase(Locale.ROOT),
                    spec.affectedNewsCurrencies(),
                    spec.pipSize(),
                    spec.contractSize(),
                    spec.quoteToUsdFallbackRate(),
                    spec.commissionPerLotUsd(),
                    spec.maxAbsoluteSpreadPips(),
                    spec.defaultSlippageNormalPips(),
                    spec.defaultSlippageStressPips()
            ));
        }
        Map<String, Object> wrapper = Map.of("instruments", validated);
        String yamlText = "# Managed by Alpharsix Admin Portal (" + Instant.now() + ")\n"
                + JsonYamlUtils.writeYaml(wrapper);
        ctx.snapshotConfigBeforeWrite("instruments", "ui_save");
        SafePathUtils.writeStringAtomic(ctx.getInstrumentsPath(), yamlText);
        ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "instruments"));
        return Map.of("saved", true, "count", validated.size(), "instruments", validated);
    }

    @Operation(summary = "查询三层行情识别引擎配置")
    @GetMapping("/config/engine")
    public Map<String, Object> getEngineConfig() throws IOException {
        AlpharsixEngineConfig cfg = ctx.loadEngineConfigSafe();
        EngineRunMeta meta = EngineConfigLoader.createRunMeta(cfg, "ADMIN");
        String rawYaml = Files.exists(ctx.getEngineConfigPath())
                ? Files.readString(ctx.getEngineConfigPath(), StandardCharsets.UTF_8)
                : JsonYamlUtils.writeYaml(cfg);
        return Map.of("config", cfg, "rawYaml", rawYaml, "configHash", meta.configHash());
    }

    @AuditLog(module = "CONFIG", action = "UPDATE_ENGINE")
    @Operation(summary = "保存三层行情识别引擎配置")
    @PutMapping("/config/engine")
    public Map<String, Object> putEngineConfig(@RequestBody String body) throws IOException {
        Map<String, Object> req = JsonYamlUtils.readJsonMap(body);
        AlpharsixEngineConfig parsed;
        String yamlToWrite;
        if (req.containsKey("rawYaml") && req.get("rawYaml") instanceof String raw && !raw.isBlank()) {
            parsed = JsonYamlUtils.readYaml(raw, AlpharsixEngineConfig.class);
            yamlToWrite = raw;
        } else if (req.containsKey("config")) {
            parsed = JsonYamlUtils.convertValue(req.get("config"), AlpharsixEngineConfig.class);
            yamlToWrite = "# Managed by Alpharsix Admin Portal (" + Instant.now() + ")\n"
                    + JsonYamlUtils.writeYaml(parsed);
        } else {
            throw new IllegalArgumentException("Request must include either 'config' or 'rawYaml'");
        }
        ctx.snapshotConfigBeforeWrite("engine", "ui_save");
        SafePathUtils.writeStringAtomic(ctx.getEngineConfigPath(), yamlToWrite);
        EngineRunMeta meta = EngineConfigLoader.createRunMeta(parsed, "ADMIN");
        ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "engine", "configHash", meta.configHash()));
        return Map.of("saved", true, "configHash", meta.configHash(), "config", parsed);
    }

    @Operation(summary = "查询 AI 模型档案库与脱敏凭证状态")
    @GetMapping("/config/ai")
    public Map<String, Object> getAiConfig() throws IOException {
        return ctx.buildAiConfigResponse(ctx.loadAiConfigSafe());
    }

    @AuditLog(module = "CONFIG", action = "UPDATE_AI")
    @Operation(summary = "保存 AI 配置及独立密钥库")
    @PutMapping("/config/ai")
    public Map<String, Object> putAiConfig(@RequestBody String body) throws IOException {
        Map<String, Object> req = JsonYamlUtils.readJsonMap(body);
        Path secretPath = AiSecretStore.defaultSecretPath(ctx.getAiConfigPath());
        Map<String, String> existingSecrets = AiSecretStore.load(secretPath);

        if (req.containsKey("rawYaml") && req.get("rawYaml") instanceof String raw && !raw.isBlank()) {
            AiAdvisorConfig updated = JsonYamlUtils.readYaml(raw, AiAdvisorConfig.class);
            BizAssert.notNull(updated, ErrorCode.CONFIG_INVALID, "YAML 内容解析为空");
            updated.ensureNormalized();
            ctx.snapshotConfigBeforeWrite("ai", "ui_save_yaml");
            AiAdvisorConfig.saveYamlAtomic(ctx.getAiConfigPath(), updated);
            ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "ai"));
        } else {
            Object cfgObj = req.containsKey("config") ? req.get("config") : req;
            AiAdvisorConfig updated = JsonYamlUtils.convertValue(cfgObj, AiAdvisorConfig.class);
            BizAssert.notNull(updated, ErrorCode.CONFIG_INVALID, "AI 配置不能为空");
            updated.ensureNormalized();

            if (req.get("clearSecretIds") instanceof List<?> clearList) {
                for (Object item : clearList) {
                    if (item != null && !String.valueOf(item).isBlank()) {
                        existingSecrets.remove(String.valueOf(item).trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (req.get("secretUpdates") instanceof Map<?, ?> secMap) {
                for (Map.Entry<?, ?> entry : secMap.entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null) continue;
                    String idKey = String.valueOf(entry.getKey()).trim().toLowerCase(Locale.ROOT);
                    String val = String.valueOf(entry.getValue()).trim();
                    if (!idKey.isBlank() && !val.isBlank()) {
                        existingSecrets.put(idKey, val);
                    }
                }
            }

            Set<String> validIds = new HashSet<>();
            for (AiAdvisorConfig.ModelProfile m : updated.getModels()) {
                if (m.getId() != null) validIds.add(m.getId().trim().toLowerCase(Locale.ROOT));
            }
            existingSecrets.keySet().removeIf(k -> !validIds.contains(k));

            ctx.snapshotConfigBeforeWrite("ai", "ui_save");
            AiAdvisorConfig.saveYamlAtomic(ctx.getAiConfigPath(), updated);
            AiSecretStore.saveAtomic(secretPath, existingSecrets);
            ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "ai"));
        }

        AiAdvisorConfig reloaded = ctx.loadAiConfigSafe();
        Map<String, Object> resp = new LinkedHashMap<>(ctx.buildAiConfigResponse(reloaded));
        resp.put("saved", true);
        return resp;
    }

    @Operation(summary = "查询流式技术指标配置")
    @GetMapping("/indicators/config")
    public Map<String, Object> getIndicatorConfig() throws IOException {
        IndicatorConfig cfg = ctx.loadIndicatorConfigSafe();
        String rawYaml = Files.exists(ctx.getIndicatorConfigPath())
                ? Files.readString(ctx.getIndicatorConfigPath(), StandardCharsets.UTF_8)
                : JsonYamlUtils.writeYaml(cfg);
        return Map.of("config", cfg, "rawYaml", rawYaml);
    }

    @AuditLog(module = "CONFIG", action = "UPDATE_INDICATORS")
    @Operation(summary = "保存流式技术指标配置")
    @PutMapping("/indicators/config")
    public Map<String, Object> putIndicatorConfig(@RequestBody String body) throws IOException {
        Map<String, Object> req = JsonYamlUtils.readJsonMap(body);
        IndicatorConfig cfg;
        boolean hasExplicitAlerts = false;
        if (req.containsKey("rawYaml") && req.get("rawYaml") != null && !String.valueOf(req.get("rawYaml")).isBlank()) {
            String rawYaml = String.valueOf(req.get("rawYaml"));
            Map<String, Object> yamlMap = JsonYamlUtils.readYamlMap(rawYaml);
            hasExplicitAlerts = yamlMap != null && yamlMap.containsKey("alerts") && yamlMap.get("alerts") != null;
            cfg = JsonYamlUtils.readYaml(rawYaml, IndicatorConfig.class);
        } else if (req.containsKey("config")) {
            Object cfgObj = req.get("config");
            hasExplicitAlerts = cfgObj instanceof Map<?, ?> m && m.containsKey("alerts") && m.get("alerts") != null;
            cfg = JsonYamlUtils.convertValue(cfgObj, IndicatorConfig.class);
        } else {
            hasExplicitAlerts = req.containsKey("alerts") && req.get("alerts") != null;
            cfg = JsonYamlUtils.jsonMapper().readValue(body, IndicatorConfig.class);
        }
        BizAssert.notNull(cfg, ErrorCode.CONFIG_INVALID, "Invalid indicator config payload");
        if (!hasExplicitAlerts) {
            cfg.setAlerts(ctx.loadIndicatorConfigSafe().getAlerts());
        }
        ctx.snapshotConfigBeforeWrite("indicators", "ui_save");
        IndicatorConfigLoader.saveYaml(ctx.getIndicatorConfigPath(), cfg);
        ctx.getNotificationConfigService().syncAlertsFromIndicatorConfig(cfg.getAlerts());
        ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "indicators"));
        return Map.of("saved", true, "config", cfg);
    }

    public record InstrumentsPayload(List<InstrumentSpec> instruments) {}
}
