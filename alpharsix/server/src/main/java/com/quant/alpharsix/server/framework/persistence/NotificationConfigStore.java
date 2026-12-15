package com.quant.alpharsix.server.framework.persistence;

import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Strategy SPI for persisting notification & alert configurations
 * (PostgreSQL primary store when enabled, or YAML file store fallback).
 */
public interface NotificationConfigStore {

    String backendType();

    boolean isDurableDatabase();

    Optional<IndicatorConfig.AlertConfig> loadAlertConfig();

    long saveAlertConfig(IndicatorConfig.AlertConfig config);

    Optional<WebhookStorePayload> loadWebhookConfig();

    long saveWebhookConfig(ExternalSourcesConfig.WebhookChannelsConfig config, Map<String, String> secretsByChannelId);

    Optional<List<CustomAlertService.CustomAlertRule>> loadCustomAlertRules();

    long saveCustomAlertRules(List<CustomAlertService.CustomAlertRule> rules);

    long lastUpdatedAtUtcMs();

    record WebhookStorePayload(
            ExternalSourcesConfig.WebhookChannelsConfig config,
            Map<String, String> secretsByChannelId
    ) {}
}
