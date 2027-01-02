package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import com.quant.alpharsix.server.service.MarketDataPersistenceService;
import com.quant.alpharsix.server.service.NotificationConfigService;
import com.quant.alpharsix.server.service.ResilientMarketOpsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Tag(name = "Alerts", description = "11 类实时技术指标提醒、自定义预警规则、胜率质量与 Webhook 测试")
@RestController
@RequiredArgsConstructor
public class AlertController {

    private final AlpharsixPortalContext ctx;
    private final CustomAlertService customAlertService;
    private final NotificationConfigService notificationConfigService;
    private final ResilientMarketOpsService resilientOps;
    private final MarketDataPersistenceService marketDataPersistence;
    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();

    @Operation(summary = "查询实时指标提醒规则配置")
    @GetMapping("/api/alerts/config")
    public Map<String, Object> getAlertsConfig() {
        IndicatorConfig cfg = ctx.loadIndicatorConfigSafe();
        return Map.of(
                "indicatorEnabled", cfg.isEnabled(),
                "alerts", cfg.getAlerts(),
                "persistence", notificationConfigService.describePersistence()
        );
    }

    @Operation(summary = "更新实时指标提醒规则配置")
    @PutMapping("/api/alerts/config")
    @AuditLog(module = "ALERT", action = "putAlertsConfig")
    public Map<String, Object> putAlertsConfig(@RequestBody Map<String, Object> req) throws IOException {
        IndicatorConfig.AlertConfig updatedAlerts = (req.containsKey("alerts") && req.get("alerts") != null)
                ? jsonMapper.convertValue(req.get("alerts"), IndicatorConfig.AlertConfig.class)
                : jsonMapper.convertValue(req, IndicatorConfig.AlertConfig.class);
        if (updatedAlerts == null) {
            throw new IllegalArgumentException("Invalid alert config payload");
        }
        ctx.snapshotConfigBeforeWrite("indicators", "alerts_save");
        IndicatorConfig existing = notificationConfigService.saveAlertConfig(updatedAlerts);
        ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "indicators"));
        return Map.of(
                "saved", true,
                "indicatorEnabled", existing.isEnabled(),
                "alerts", existing.getAlerts(),
                "persistence", notificationConfigService.describePersistence()
        );
    }

    @Operation(summary = "查询最新指标提醒与自定义触发提醒列表")
    @GetMapping("/api/alerts")
    public Map<String, Object> getAlerts() throws IOException {
        Path alertsFile = DashboardGeneration.active(ctx.getOutputDir()).resolve("alerts_live.json");
        Map<String, Object> data = new LinkedHashMap<>();
        List<Map<String, Object>> merged = new ArrayList<>();
        if (Files.exists(alertsFile)) {
            Map<String, Object> raw = jsonMapper.readValue(alertsFile.toFile(), new TypeReference<>() {});
            data.putAll(raw);
            if (raw.get("alerts") instanceof List<?> rawList) {
                for (Object item : rawList) {
                    if (item instanceof Map<?, ?> m) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> e : m.entrySet()) {
                            copy.put(String.valueOf(e.getKey()), e.getValue());
                        }
                        merged.add(copy);
                    }
                }
            }
        }
        Set<String> seenIds = new HashSet<>();
        for (Map<String, Object> m : merged) {
            Object idObj = m.get("alertId");
            if (idObj != null) seenIds.add(String.valueOf(idObj));
        }
        if (customAlertService != null) {
            for (AlertSignal sig : customAlertService.listRecentTriggered()) {
                if (sig != null && seenIds.add(sig.alertId())) {
                    Map<String, Object> mapped = jsonMapper.convertValue(sig, new TypeReference<>() {});
                    merged.add(mapped);
                }
            }
        }
        merged.sort((a, b) -> {
            long ta = a.get("utcTimestampMs") instanceof Number n ? n.longValue() : 0L;
            long tb = b.get("utcTimestampMs") instanceof Number n ? n.longValue() : 0L;
            return Long.compare(tb, ta);
        });
        Map<String, CustomAlertService.AlertLifecycleState> states =
                customAlertService != null ? customAlertService.getAlertStates() : Map.of();
        long highCount = merged.stream().filter(m -> "HIGH".equals(m.get("severity"))).count();
        data.put("totalCount", merged.size());
        data.put("highCount", highCount);
        data.put("alerts", merged);
        data.put("alertStates", states);
        return data;
    }

    @Operation(summary = "查询各类提醒规则历史胜率统计")
    @GetMapping("/api/alerts/quality")
    public Map<String, Object> getAlertQuality() throws IOException {
        Path qualityFile = DashboardGeneration.active(ctx.getOutputDir()).resolve("alert_quality.json");
        if (Files.exists(qualityFile)) {
            return jsonMapper.readValue(qualityFile.toFile(), new TypeReference<>() {});
        }
        return Map.of("report", Map.of(
                "totalAlertsEvaluated", 0,
                "overallWinRate", 0.0,
                "overallAlignedWinRate", 0.0,
                "overallUnalignedWinRate", 0.0,
                "byAlertType", List.of(),
                "bySymbolAndType", List.of()
        ));
    }

    @Operation(summary = "确认或忽略指定提醒记录")
    @PostMapping("/api/alerts/ack")
    @AuditLog(module = "ALERT", action = "ackAlerts")
    public Map<String, Object> ackAlerts(@RequestBody ControlPlaneDtos.AlertAckRequest req) throws IOException {
        List<String> ids = new ArrayList<>();
        if (req.alertIds() != null && !req.alertIds().isEmpty()) {
            ids.addAll(req.alertIds());
        } else if (req.alertId() != null && !req.alertId().isBlank()) {
            ids.add(req.alertId());
        }
        String status = req.status() != null && !req.status().isBlank() ? req.status() : "ACKNOWLEDGED";
        Map<String, CustomAlertService.AlertLifecycleState> states =
                customAlertService.updateAlertStates(ids, status, req.note());
        marketDataPersistence.updateAlertAckStates(states);
        return Map.of("updated", true, "alertStates", states);
    }

    @Operation(summary = "列出全部用户自定义预警规则")
    @GetMapping("/api/alerts/custom")
    public Map<String, Object> getCustomAlerts() {
        return Map.of("rules", customAlertService != null ? customAlertService.listRules() : List.of());
    }

    @Operation(summary = "创建自定义预警规则")
    @PostMapping("/api/alerts/custom")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "ALERT", action = "createCustomAlert")
    public Map<String, Object> createCustomAlert(@RequestBody Map<String, Object> body) throws IOException {
        ctx.snapshotConfigBeforeWrite("custom_alerts", "create_rule");
        CustomAlertService.CustomAlertRule rule = jsonMapper.convertValue(body, CustomAlertService.CustomAlertRule.class);
        CustomAlertService.CustomAlertRule created = customAlertService.createRule(rule);
        notificationConfigService.syncCustomAlertsFromService();
        return Map.of("created", true, "rule", created, "rules", customAlertService.listRules());
    }

    @Operation(summary = "更新自定义预警规则")
    @PutMapping("/api/alerts/custom/{ruleId}")
    @AuditLog(module = "ALERT", action = "updateCustomAlert")
    public Map<String, Object> updateCustomAlert(@PathVariable String ruleId, @RequestBody Map<String, Object> body) throws IOException {
        ctx.snapshotConfigBeforeWrite("custom_alerts", "update_rule");
        CustomAlertService.CustomAlertRule updated = jsonMapper.convertValue(body, CustomAlertService.CustomAlertRule.class);
        CustomAlertService.CustomAlertRule saved = customAlertService.updateRule(ruleId, updated);
        notificationConfigService.syncCustomAlertsFromService();
        return Map.of("updated", true, "rule", saved, "rules", customAlertService.listRules());
    }

    @Operation(summary = "删除自定义预警规则")
    @DeleteMapping("/api/alerts/custom/{ruleId}")
    @AuditLog(module = "ALERT", action = "deleteCustomAlert")
    public Map<String, Object> deleteCustomAlert(@PathVariable String ruleId) throws IOException {
        ctx.snapshotConfigBeforeWrite("custom_alerts", "delete_rule");
        boolean removed = customAlertService.deleteRule(ruleId);
        if (removed) {
            notificationConfigService.syncCustomAlertsFromService();
        }
        return Map.of("deleted", removed, "rules", customAlertService.listRules());
    }

    @Operation(summary = "测试 Webhook 推送连通性（Resilience4j 自动重试）")
    @PostMapping("/api/alerts/test-webhook")
    @AuditLog(module = "ALERT", action = "testWebhook")
    public Map<String, Object> testWebhook(@RequestBody(required = false) ControlPlaneDtos.TestWebhookRequest req) {
        String url = req != null && req.webhookUrl() != null ? req.webhookUrl().trim() : "";
        if (url.isEmpty()) {
            url = ctx.loadIndicatorConfigSafe().getAlerts().getWebhookUrl();
        }
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("请先填写有效的 Webhook URL");
        }
        AlertSignal testSig = new AlertSignal(
                "TEST_" + System.currentTimeMillis(),
                "XAUUSD",
                Timeframe.M15,
                System.currentTimeMillis(),
                "WEBHOOK_TEST",
                "SYSTEM",
                "INFO",
                MarketDirection.BULLISH,
                3800.0,
                MarketAlpharsix.NORMAL_MOMENTUM,
                true,
                "测试推送 · 指标实时提醒已连通",
                "Market Alpharsix Engine 指标引擎 Webhook 连通性测试成功"
        );
        int status = resilientOps.sendTestWebhookResilient(url, testSig);
        return Map.of("sent", status >= 200 && status < 300, "httpStatus", status);
    }
}
