package com.quant.alpharsix.server.framework.persistence;

import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.loader.IndicatorConfigLoader;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Local YAML-file fallback store used when PostgreSQL persistence is disabled or isolated to research mode.
 */
public final class YamlFileNotificationConfigStore implements NotificationConfigStore {

    private static final Logger log = LoggerFactory.getLogger(YamlFileNotificationConfigStore.class);

    private final Path indicatorConfigPath;
    private final Path externalSourcesConfigPath;
    private final Path customAlertsConfigPath;
    private final ExternalDataSourceHub externalDataSourceHub;
    private final CustomAlertService customAlertService;
    private volatile long lastUpdatedAtUtcMs;

    public YamlFileNotificationConfigStore(
            Path indicatorConfigPath,
            Path externalSourcesConfigPath,
            Path customAlertsConfigPath,
            ExternalDataSourceHub externalDataSourceHub,
            CustomAlertService customAlertService
    ) {
        this.indicatorConfigPath = indicatorConfigPath;
        this.externalSourcesConfigPath = externalSourcesConfigPath;
        this.customAlertsConfigPath = customAlertsConfigPath;
        this.externalDataSourceHub = externalDataSourceHub;
        this.customAlertService = customAlertService;
        this.lastUpdatedAtUtcMs = computeLatestModifiedMs();
    }

    @Override
    public String backendType() {
        return "YAML_FILE";
    }

    @Override
    public boolean isDurableDatabase() {
        return false;
    }

    @Override
    public Optional<IndicatorConfig.AlertConfig> loadAlertConfig() {
        if (indicatorConfigPath == null || !Files.exists(indicatorConfigPath)) {
            return Optional.empty();
        }
        try {
            IndicatorConfig cfg = IndicatorConfigLoader.loadYaml(indicatorConfigPath);
            return Optional.ofNullable(cfg != null ? cfg.getAlerts() : null);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @Override
    public long saveAlertConfig(IndicatorConfig.AlertConfig config) {
        try {
            IndicatorConfig existing = Files.exists(indicatorConfigPath)
                    ? IndicatorConfigLoader.loadYaml(indicatorConfigPath)
                    : IndicatorConfig.defaults();
            existing.setAlerts(config != null ? config : new IndicatorConfig.AlertConfig());
            IndicatorConfigLoader.saveYaml(indicatorConfigPath, existing);
            long now = System.currentTimeMillis();
            this.lastUpdatedAtUtcMs = now;
            return now;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @Override
    public Optional<WebhookStorePayload> loadWebhookConfig() {
        if (externalSourcesConfigPath == null || !Files.exists(externalSourcesConfigPath)) {
            return Optional.empty();
        }
        ExternalSourcesConfig snap = externalDataSourceHub.getConfigSnapshot();
        return Optional.of(new WebhookStorePayload(
                snap.getWebhooks().copy(),
                externalDataSourceHub.getWebhookSecretsSnapshot()
        ));
    }

    @Override
    public long saveWebhookConfig(
            ExternalSourcesConfig.WebhookChannelsConfig config,
            Map<String, String> secretsByChannelId
    ) {
        try {
            externalDataSourceHub.applyWebhooksSnapshot(config, secretsByChannelId, true);
            long now = System.currentTimeMillis();
            this.lastUpdatedAtUtcMs = now;
            return now;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @Override
    public Optional<List<CustomAlertService.CustomAlertRule>> loadCustomAlertRules() {
        if (customAlertsConfigPath == null || !Files.exists(customAlertsConfigPath)) {
            return Optional.empty();
        }
        return Optional.of(customAlertService.listRules());
    }

    @Override
    public long saveCustomAlertRules(List<CustomAlertService.CustomAlertRule> rules) {
        try {
            customAlertService.replaceRules(rules, true);
            long now = System.currentTimeMillis();
            this.lastUpdatedAtUtcMs = now;
            return now;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @Override
    public long lastUpdatedAtUtcMs() {
        return Math.max(lastUpdatedAtUtcMs, computeLatestModifiedMs());
    }

    private long computeLatestModifiedMs() {
        long latest = 0L;
        for (Path p : List.of(indicatorConfigPath, externalSourcesConfigPath, customAlertsConfigPath)) {
            if (p != null && Files.exists(p)) {
                try {
                    latest = Math.max(latest, Files.getLastModifiedTime(p).toMillis());
                } catch (IOException ex) {
                    log.debug("Failed to read last modified time for {}: {}", p, ex.getMessage());
                }
            }
        }
        return latest;
    }
}
