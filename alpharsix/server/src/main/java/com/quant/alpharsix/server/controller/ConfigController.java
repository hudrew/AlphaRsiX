package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiSecretStore;
import com.quant.alpharsix.backtest.loader.EngineConfigLoader;
import com.quant.alpharsix.backtest.loader.IndicatorConfigLoader;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.research.AlphaReplay;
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

    @Operation(summary = "查询研究试点与券商通用结算参数配置")
    @GetMapping("/research/plan")
    public Map<String, Object> getResearchPlan() throws IOException {
        Path path = ctx.getResearchPlanPath();
        AlphaReplay.Plan plan;
        String rawYaml;
        if (path != null && Files.isRegularFile(path)) {
            rawYaml = Files.readString(path, StandardCharsets.UTF_8);
            plan = JsonYamlUtils.readYaml(rawYaml, AlphaReplay.Plan.class);
        } else {
            plan = AlphaReplay.Plan.defaultGenericXauusdPlan();
            rawYaml = JsonYamlUtils.writeYaml(plan);
        }
        String hash = CryptoHashUtils.sha256Hex(rawYaml.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
        return Map.of(
                "config", plan,
                "rawYaml", rawYaml,
                "configHash", hash,
                "fileName", path != null ? path.getFileName().toString() : "xauusd-pilot-real.yaml"
        );
    }

    @AuditLog(module = "CONFIG", action = "UPDATE_RESEARCH_PLAN")
    @Operation(summary = "保存研究试点与券商通用结算参数配置")
    @PutMapping("/research/plan")
    public Map<String, Object> putResearchPlan(@RequestBody String body) throws IOException {
        Map<String, Object> req = JsonYamlUtils.readJsonMap(body);
        AlphaReplay.Plan parsed;
        String yamlToWrite;
        if (req.containsKey("rawYaml") && req.get("rawYaml") instanceof String raw && !raw.isBlank()) {
            parsed = JsonYamlUtils.readYaml(raw, AlphaReplay.Plan.class);
            yamlToWrite = raw;
        } else if (req.containsKey("config")) {
            parsed = JsonYamlUtils.convertValue(req.get("config"), AlphaReplay.Plan.class);
            yamlToWrite = "# Managed by Alpharsix Admin Portal (" + Instant.now() + ")\n"
                    + JsonYamlUtils.writeYaml(parsed);
        } else {
            parsed = JsonYamlUtils.jsonMapper().readValue(body, AlphaReplay.Plan.class);
            yamlToWrite = "# Managed by Alpharsix Admin Portal (" + Instant.now() + ")\n"
                    + JsonYamlUtils.writeYaml(parsed);
        }
        BizAssert.notNull(parsed, ErrorCode.CONFIG_INVALID, "Invalid research plan payload");
        ctx.snapshotConfigBeforeWrite("research_plan", "ui_save");
        SafePathUtils.writeStringAtomic(ctx.getResearchPlanPath(), yamlToWrite);
        String hash = CryptoHashUtils.sha256Hex(yamlToWrite.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
        ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "research_plan", "configHash", hash));
        return Map.of(
                "saved", true,
                "config", parsed,
                "rawYaml", yamlToWrite,
                "configHash", hash,
                "fileName", ctx.getResearchPlanPath().getFileName().toString()
        );
    }

    @Operation(summary = "查询离线研究试点产物摘要（仅允许 SYNTHETIC / TRAIN，严禁暴露 HOLDOUT）")
    @GetMapping("/research/offline")
    public Map<String, Object> listOfflineResearchRuns() throws IOException {
        Path root = ctx.getOutputDir().resolve("research_pilot");
        if (!Files.isDirectory(root) || Files.isSymbolicLink(root)) {
            return Map.of("rootDir", root.toString(), "runs", List.of());
        }
        List<Map<String, Object>> runs = new ArrayList<>();
        try (var stream = Files.list(root)) {
            List<Path> dirs = stream
                    .filter(p -> Files.isDirectory(p) && !Files.isSymbolicLink(p))
                    .sorted((a, b) -> {
                        try {
                            return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a));
                        } catch (IOException e) {
                            return b.getFileName().toString().compareTo(a.getFileName().toString());
                        }
                    })
                    .limit(20)
                    .toList();
            for (Path dir : dirs) {
                Map<String, Object> entry = readOfflineRunSummarySafe(dir);
                if (entry != null) {
                    runs.add(entry);
                }
            }
        }
        return Map.of("rootDir", root.toString(), "runs", runs);
    }

    private Map<String, Object> readOfflineRunSummarySafe(Path dir) {
        try {
            Path summaryFile = dir.resolve("report/summary.json");
            if (!Files.isRegularFile(summaryFile) || Files.isSymbolicLink(summaryFile)) {
                return null;
            }
            Map<String, Object> summary = JsonYamlUtils.readJsonMap(Files.readString(summaryFile, StandardCharsets.UTF_8));
            String classification = String.valueOf(summary.getOrDefault("classification", ""));
            // Hard guardrail: NEVER expose HOLDOUT or unknown classification to web dashboard
            if (!"SYNTHETIC".equals(classification) && !"TRAIN".equals(classification)) {
                return null;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("runId", dir.getFileName().toString());
            item.put("lastModifiedUtcMs", Files.getLastModifiedTime(dir).toMillis());
            item.put("classification", classification);
            item.put("universeScope", summary.getOrDefault("universe_scope", ""));
            item.put("symbols", summary.getOrDefault("symbols", List.of()));
            item.put("costVersion", summary.getOrDefault("cost_version", ""));
            item.put("calendarDays", summary.getOrDefault("calendar_days", 0));
            item.put("samples", summary.getOrDefault("samples", 0));
            item.put("verified", summary.getOrDefault("verified", false));
            item.put("results", summary.getOrDefault("results", Map.of()));

            Path powerFile = dir.resolve("power_report.json");
            if (Files.isRegularFile(powerFile) && !Files.isSymbolicLink(powerFile)) {
                item.put("powerReport", JsonYamlUtils.readJsonMap(Files.readString(powerFile, StandardCharsets.UTF_8)));
            }
            Path wideMetaFile = dir.resolve("wide_parquet/wide_meta.json");
            if (Files.isRegularFile(wideMetaFile) && !Files.isSymbolicLink(wideMetaFile)) {
                item.put("wideMeta", JsonYamlUtils.readJsonMap(Files.readString(wideMetaFile, StandardCharsets.UTF_8)));
            }
            Path summaryMd = dir.resolve("pilot_run_summary.md");
            if (Files.isRegularFile(summaryMd) && !Files.isSymbolicLink(summaryMd)) {
                item.put("summaryMarkdown", Files.readString(summaryMd, StandardCharsets.UTF_8));
            }
            Path trialsFile = dir.resolve("trials_log.jsonl");
            if (Files.isRegularFile(trialsFile) && !Files.isSymbolicLink(trialsFile)) {
                List<String> allLines = Files.readAllLines(trialsFile, StandardCharsets.UTF_8).stream()
                        .filter(l -> !l.isBlank()).toList();
                int from = Math.max(0, allLines.size() - 20);
                List<Map<String, Object>> trials = new ArrayList<>();
                for (int i = allLines.size() - 1; i >= from; i--) {
                    trials.add(JsonYamlUtils.readJsonMap(allLines.get(i)));
                }
                item.put("trialCount", allLines.size());
                item.put("recentTrials", trials);
            }
            return item;
        } catch (Exception ignored) {
            return null;
        }
    }

    public record InstrumentsPayload(List<InstrumentSpec> instruments) {}
}
