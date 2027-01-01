package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.loader.IndicatorConfigLoader;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.persistence.NotificationConfigStore;
import com.quant.alpharsix.server.framework.persistence.NotificationSecretCipher;
import com.quant.alpharsix.server.framework.persistence.PostgresNotificationConfigStore;
import com.quant.alpharsix.server.framework.persistence.YamlFileNotificationConfigStore;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Facade coordinating durable notification configuration persistence across PostgreSQL (primary when enabled
 * in non-research mode) and local YAML mirrors (fallback + ConfigHistoryService compatibility).
 */
@Slf4j
@Service
public class NotificationConfigService {

    private final AlpharsixServerProperties properties;
    private final ConfigLoaderService configLoaderService;
    private final ExternalDataSourceHub externalDataSourceHub;
    private final CustomAlertService customAlertService;
    private final NotificationConfigStore primaryStore;
    private final NotificationSecretCipher secretCipher;
    private volatile String bootstrapWarning = "";
    private volatile IndicatorConfig.AlertConfig authoritativeAlertConfig;

    public NotificationConfigService(
            AlpharsixServerProperties properties,
            ConfigLoaderService configLoaderService,
            ExternalDataSourceHub externalDataSourceHub,
            CustomAlertService customAlertService,
            ObjectProvider<JdbcClient> jdbcClientProvider,
            ObjectProvider<TransactionOperations> txProvider
    ) {
        this.properties = properties;
        this.configLoaderService = configLoaderService;
        this.externalDataSourceHub = externalDataSourceHub;
        this.customAlertService = customAlertService;
        this.secretCipher = new NotificationSecretCipher(properties.getConfigSecretKey(), properties.resolveConfigDir());

        JdbcClient db = jdbcClientProvider.getIfAvailable();
        if (db != null) {
            this.primaryStore = new PostgresNotificationConfigStore(db, txProvider.getIfAvailable(), secretCipher);
        } else {
            this.primaryStore = new YamlFileNotificationConfigStore(
                    properties.resolveSiblingConfig("indicators-default.yaml"),
                    properties.resolveSiblingConfig("external-sources.yaml"),
                    properties.resolveSiblingConfig("custom-alerts.yaml"),
                    externalDataSourceHub,
                    customAlertService
            );
        }
    }

    @PostConstruct
    public void bootstrap() {
        customAlertService.setOnRulesChanged(this::syncCustomAlertsQuietly);
        if (!primaryStore.isDurableDatabase()) {
            log.info("Notification config persistence initialized in YAML_FILE mode (configDir={})",
                    properties.resolveConfigDir().toAbsolutePath());
            return;
        }
        try {
            bootstrapAlertsFromDatabase();
            bootstrapWebhooksFromDatabase();
            bootstrapCustomAlertsFromDatabase();
            this.bootstrapWarning = "";
            log.info("Notification config persistence initialized in POSTGRESQL mode (keySource={}, configDir={})",
                    secretCipher.keySource(), properties.resolveConfigDir().toAbsolutePath());
        } catch (Exception ex) {
            this.bootstrapWarning = "PostgreSQL 通知配置启动同步失败，已回退本地状态: " + ex.getMessage();
            log.error("Failed to bootstrap notification configs from PostgreSQL: {}", ex.getMessage(), ex);
        }
    }

    public Optional<IndicatorConfig.AlertConfig> getAuthoritativeAlertConfig() {
        return Optional.ofNullable(authoritativeAlertConfig);
    }

    public IndicatorConfig saveAlertConfig(IndicatorConfig.AlertConfig updatedAlerts) throws IOException {
        IndicatorConfig existing = configLoaderService.loadIndicatorConfigSafe();
        existing.setAlerts(updatedAlerts);
        if (primaryStore.isDurableDatabase()) {
            primaryStore.saveAlertConfig(existing.getAlerts());
            this.authoritativeAlertConfig = existing.getAlerts();
            mirrorIndicatorYamlQuietly(existing);
        } else {
            IndicatorConfigLoader.saveYaml(indicatorConfigPath(), existing);
        }
        configLoaderService.clearIndicatorLoadWarning();
        return existing;
    }

    public void syncAlertsFromIndicatorConfig(IndicatorConfig.AlertConfig alerts) {
        if (primaryStore.isDurableDatabase() && alerts != null) {
            primaryStore.saveAlertConfig(alerts);
            this.authoritativeAlertConfig = alerts;
        }
    }

    public void syncWebhooksFromHub() {
        if (!primaryStore.isDurableDatabase()) {
            return;
        }
        ExternalSourcesConfig snap = externalDataSourceHub.getConfigSnapshot();
        primaryStore.saveWebhookConfig(snap.getWebhooks(), externalDataSourceHub.getWebhookSecretsSnapshot());
    }

    public void syncCustomAlertsFromService() {
        if (!primaryStore.isDurableDatabase()) {
            return;
        }
        primaryStore.saveCustomAlertRules(customAlertService.listRules());
    }

    public void syncAfterConfigRollback(String configKey) {
        if (configKey == null || configKey.isBlank()) {
            return;
        }
        switch (configKey.trim().toLowerCase()) {
            case "external_sources" -> {
                externalDataSourceHub.reloadFromDisk();
                syncWebhooksFromHub();
            }
            case "indicators" -> {
                IndicatorConfig reloaded = configLoaderService.loadIndicatorConfigSafe();
                syncAlertsFromIndicatorConfig(reloaded.getAlerts());
            }
            case "custom_alerts" -> syncCustomAlertsFromService();
            default -> {
            }
        }
    }

    public Map<String, Object> describePersistence() {
        List<String> warnings = new ArrayList<>();
        if (bootstrapWarning != null && !bootstrapWarning.isBlank()) {
            warnings.add(bootstrapWarning);
        }
        String indWarn = configLoaderService.getLastIndicatorLoadWarning();
        if (indWarn != null && !indWarn.isBlank()) {
            warnings.add(indWarn);
        }
        String extWarn = externalDataSourceHub.getLastLoadWarning();
        if (extWarn != null && !extWarn.isBlank()) {
            warnings.add(extWarn);
        }
        String customWarn = customAlertService.getLastLoadWarning();
        if (customWarn != null && !customWarn.isBlank()) {
            warnings.add(customWarn);
        }
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("backend", primaryStore.backendType());
        status.put("durableDatabase", primaryStore.isDurableDatabase());
        status.put("mirrorYamlEnabled", true);
        status.put("secretKeySource", primaryStore.isDurableDatabase() ? secretCipher.keySource() : "LOCAL_YAML");
        status.put("lastSavedUtcMs", primaryStore.lastUpdatedAtUtcMs());
        status.put("configDir", properties.resolveConfigDir().toAbsolutePath().toString());
        status.put("healthStatus", warnings.isEmpty() ? "OK" : "DEGRADED");
        status.put("warnings", warnings);
        return status;
    }

    private void bootstrapAlertsFromDatabase() {
        Optional<IndicatorConfig.AlertConfig> stored = primaryStore.loadAlertConfig();
        Path path = indicatorConfigPath();
        if (stored.isPresent()) {
            this.authoritativeAlertConfig = stored.get();
            IndicatorConfig current = configLoaderService.loadIndicatorConfigSafe();
            current.setAlerts(stored.get());
            mirrorIndicatorYamlQuietly(current);
        } else if (Files.isRegularFile(path)) {
            IndicatorConfig existing = configLoaderService.loadIndicatorConfigSafe();
            primaryStore.saveAlertConfig(existing.getAlerts());
            this.authoritativeAlertConfig = existing.getAlerts();
            log.info("Migrated existing indicator alerts from {} into PostgreSQL", path);
        }
    }

    private void bootstrapWebhooksFromDatabase() {
        Optional<NotificationConfigStore.WebhookStorePayload> stored = primaryStore.loadWebhookConfig();
        Path path = externalSourcesConfigPath();
        if (stored.isPresent()) {
            NotificationConfigStore.WebhookStorePayload payload = stored.get();
            try {
                externalDataSourceHub.applyWebhooksSnapshot(payload.config(), payload.secretsByChannelId(), true);
            } catch (IOException ex) {
                log.warn("Loaded webhook channels from PostgreSQL, but YAML mirror write failed: {}", ex.getMessage());
                try {
                    externalDataSourceHub.applyWebhooksSnapshot(payload.config(), payload.secretsByChannelId(), false);
                } catch (IOException fallbackEx) {
                    log.warn("Failed to apply webhook snapshot in-memory fallback: {}", fallbackEx.getMessage());
                }
            }
        } else if (Files.isRegularFile(path)) {
            ExternalSourcesConfig snap = externalDataSourceHub.getConfigSnapshot();
            primaryStore.saveWebhookConfig(snap.getWebhooks(), externalDataSourceHub.getWebhookSecretsSnapshot());
            log.info("Migrated existing webhook channels from {} into PostgreSQL", path);
        }
    }

    private void bootstrapCustomAlertsFromDatabase() {
        Optional<List<CustomAlertService.CustomAlertRule>> stored = primaryStore.loadCustomAlertRules();
        Path path = customAlertsConfigPath();
        if (stored.isPresent()) {
            try {
                customAlertService.replaceRules(stored.get(), true);
            } catch (IOException ex) {
                log.warn("Loaded custom alerts from PostgreSQL, but YAML mirror write failed: {}", ex.getMessage());
            }
        } else if (Files.isRegularFile(path)) {
            List<CustomAlertService.CustomAlertRule> rules = customAlertService.listRules();
            if (!rules.isEmpty()) {
                primaryStore.saveCustomAlertRules(rules);
                log.info("Migrated {} existing custom alert rules from {} into PostgreSQL", rules.size(), path);
            }
        }
    }

    private void syncCustomAlertsQuietly(List<CustomAlertService.CustomAlertRule> rules) {
        if (!primaryStore.isDurableDatabase()) {
            return;
        }
        try {
            primaryStore.saveCustomAlertRules(rules);
        } catch (Exception ex) {
            log.warn("Failed to sync custom alert rules to PostgreSQL: {}", ex.getMessage());
        }
    }

    private void mirrorIndicatorYamlQuietly(IndicatorConfig cfg) {
        try {
            IndicatorConfigLoader.saveYaml(indicatorConfigPath(), cfg);
        } catch (Exception ex) {
            log.warn("Saved alert config to PostgreSQL, but YAML mirror write failed: {}", ex.getMessage());
        }
    }

    private Path indicatorConfigPath() {
        return properties.resolveSiblingConfig("indicators-default.yaml");
    }

    private Path externalSourcesConfigPath() {
        return properties.resolveSiblingConfig("external-sources.yaml");
    }

    private Path customAlertsConfigPath() {
        return properties.resolveSiblingConfig("custom-alerts.yaml");
    }
}
