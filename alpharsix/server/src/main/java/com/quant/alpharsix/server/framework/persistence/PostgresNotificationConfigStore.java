package com.quant.alpharsix.server.framework.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * PostgreSQL-backed durable store for notification rules, custom alerts, and encrypted webhook channels.
 */
@Slf4j
public final class PostgresNotificationConfigStore implements NotificationConfigStore {

    public static final String KEY_ALERTS_RULES = "alerts_rules";
    public static final String KEY_WEBHOOKS_SETTINGS = "webhooks_settings";
    public static final String KEY_CUSTOM_ALERTS = "custom_alerts";

    private final JdbcClient db;
    private final TransactionOperations tx;
    private final NotificationSecretCipher cipher;
    private volatile long lastUpdatedAtUtcMs;

    public PostgresNotificationConfigStore(
            JdbcClient db,
            TransactionOperations tx,
            NotificationSecretCipher cipher
    ) {
        this.db = db;
        this.tx = tx != null ? tx : TransactionOperations.withoutTransaction();
        this.cipher = cipher;
        this.lastUpdatedAtUtcMs = queryLatestTimestampQuietly();
    }

    @Override
    public String backendType() {
        return "POSTGRESQL";
    }

    @Override
    public boolean isDurableDatabase() {
        return true;
    }

    @Override
    public Optional<IndicatorConfig.AlertConfig> loadAlertConfig() {
        return readConfigRow(KEY_ALERTS_RULES).map(row -> {
            recordTimestamp(row.updatedAtUtcMs());
            return JsonYamlUtils.readJsonUnchecked(row.payloadJson(), IndicatorConfig.AlertConfig.class);
        });
    }

    @Override
    public long saveAlertConfig(IndicatorConfig.AlertConfig config) {
        long now = System.currentTimeMillis();
        String json = JsonYamlUtils.writeJsonUnchecked(config != null ? config : new IndicatorConfig.AlertConfig());
        upsertConfigRow(KEY_ALERTS_RULES, json, now);
        recordTimestamp(now);
        return now;
    }

    @Override
    public Optional<WebhookStorePayload> loadWebhookConfig() {
        encryptLegacyWebhookUrls();
        Optional<ConfigRow> settingsRow = readConfigRow(KEY_WEBHOOKS_SETTINGS);
        List<ChannelRow> rows = db.sql("""
                        SELECT channel_id, name, provider, enabled, url_ciphertext, url_env,
                               secret_ciphertext, secret_env, notify_alerts,
                               notify_briefings, notify_failover, description, updated_at_utc_ms
                        FROM t_notification_channel
                        ORDER BY sort_order ASC, channel_id ASC
                        """)
                .query((rs, rowNum) -> new ChannelRow(
                        rs.getString("channel_id"),
                        rs.getString("name"),
                        rs.getString("provider"),
                        rs.getBoolean("enabled"),
                        rs.getString("url_ciphertext"),
                        rs.getString("url_env"),
                        rs.getString("secret_ciphertext"),
                        rs.getString("secret_env"),
                        rs.getBoolean("notify_alerts"),
                        rs.getBoolean("notify_briefings"),
                        rs.getBoolean("notify_failover"),
                        rs.getString("description"),
                        rs.getLong("updated_at_utc_ms")
                ))
                .list();

        if (settingsRow.isEmpty() && rows.isEmpty()) {
            return Optional.empty();
        }

        ExternalSourcesConfig.WebhookChannelsConfig cfg = new ExternalSourcesConfig.WebhookChannelsConfig();
        if (settingsRow.isPresent()) {
            recordTimestamp(settingsRow.get().updatedAtUtcMs());
            Map<String, Object> map = JsonYamlUtils.readJsonMapUnchecked(settingsRow.get().payloadJson());
            Object notifyFailover = map.get("notifyOnDataSourceFailover");
            if (notifyFailover instanceof Boolean b) {
                cfg.setNotifyOnDataSourceFailover(b);
            }
        }

        List<ExternalSourcesConfig.WebhookChannelEntry> channels = new ArrayList<>(rows.size());
        Map<String, String> secrets = new LinkedHashMap<>();
        for (ChannelRow r : rows) {
            recordTimestamp(r.updatedAtUtcMs());
            ExternalSourcesConfig.WebhookChannelEntry entry = ExternalSourcesConfig.WebhookChannelEntry.of(
                    r.channelId(), r.name(), r.provider(), r.enabled(),
                    decryptUrl(r.urlCiphertext()), r.urlEnv(), r.secretEnv(),
                    r.notifyAlerts(), r.notifyBriefings(), r.notifyFailover(),
                    r.description()
            );
            channels.add(entry);
            String plainSecret = cipher.decrypt(r.secretCiphertext());
            if (!plainSecret.isBlank()) {
                secrets.put(r.channelId(), plainSecret);
            }
        }
        cfg.setChannels(channels);
        cfg.validateAndNormalize();
        return Optional.of(new WebhookStorePayload(cfg, secrets));
    }

    private void encryptLegacyWebhookUrls() {
        tx.executeWithoutResult(status -> {
            var legacyUrls = db.sql("""
                            SELECT channel_id, url FROM t_notification_channel
                            WHERE url <> '' ORDER BY channel_id FOR UPDATE
                            """)
                    .query((rs, row) -> new LegacyUrl(rs.getString("channel_id"), rs.getString("url")))
                    .list();
            for (var legacy : legacyUrls) {
                String ciphertext = encryptUrl(legacy.url());
                decryptUrl(ciphertext);
                db.sql("UPDATE t_notification_channel SET url = '', url_ciphertext = :ciphertext WHERE channel_id = :id")
                        .param("ciphertext", ciphertext)
                        .param("id", legacy.channelId())
                        .update();
            }
        });
    }

    private String encryptUrl(String url) {
        if (!url.isBlank() && "FALLBACK_LOCAL".equals(cipher.keySource())) {
            throw new IllegalStateException("A persistent notification master key is required to store a literal webhook URL");
        }
        return cipher.encrypt(url);
    }

    private String decryptUrl(String ciphertext) {
        String url = cipher.decrypt(ciphertext);
        if (!ciphertext.isBlank() && url.isBlank()) {
            throw new IllegalStateException("Cannot decrypt webhook URL with the configured notification master key");
        }
        return url;
    }

    @Override
    public long saveWebhookConfig(
            ExternalSourcesConfig.WebhookChannelsConfig config,
            Map<String, String> secretsByChannelId
    ) {
        ExternalSourcesConfig.WebhookChannelsConfig safeCfg =
                config != null ? config.copy() : ExternalSourcesConfig.WebhookChannelsConfig.defaults();
        safeCfg.validateAndNormalize();
        long now = System.currentTimeMillis();
        String settingsJson = JsonYamlUtils.writeJsonUnchecked(Map.of(
                "notifyOnDataSourceFailover", safeCfg.isNotifyOnDataSourceFailover()
        ));

        tx.executeWithoutResult(status -> {
            upsertConfigRow(KEY_WEBHOOKS_SETTINGS, settingsJson, now);
            List<ExternalSourcesConfig.WebhookChannelEntry> channels = safeCfg.getChannels();
            List<String> activeIds = new ArrayList<>(channels.size());
            for (int i = 0; i < channels.size(); i++) {
                ExternalSourcesConfig.WebhookChannelEntry ch = channels.get(i);
                activeIds.add(ch.getId());
                String plainSecret = secretsByChannelId != null ? secretsByChannelId.getOrDefault(ch.getId(), "") : "";
                String encrypted = cipher.encrypt(plainSecret);
                db.sql("""
                                INSERT INTO t_notification_channel (
                                    channel_id, name, provider, enabled, url_ciphertext, url_env,
                                    secret_ciphertext, secret_env, notify_alerts,
                                    notify_briefings, notify_failover, description,
                                    sort_order, updated_at_utc_ms
                                ) VALUES (
                                    :id, :name, :provider, :enabled, :urlCiphertext, :urlEnv,
                                    :secretCiphertext, :secretEnv, :notifyAlerts,
                                    :notifyBriefings, :notifyFailover, :description,
                                    :sortOrder, :updatedAt
                                )
                                ON CONFLICT (channel_id) DO UPDATE SET
                                    name = EXCLUDED.name,
                                    provider = EXCLUDED.provider,
                                    enabled = EXCLUDED.enabled,
                                    url = '',
                                    url_ciphertext = EXCLUDED.url_ciphertext,
                                    url_env = EXCLUDED.url_env,
                                    secret_ciphertext = EXCLUDED.secret_ciphertext,
                                    secret_env = EXCLUDED.secret_env,
                                    notify_alerts = EXCLUDED.notify_alerts,
                                    notify_briefings = EXCLUDED.notify_briefings,
                                    notify_failover = EXCLUDED.notify_failover,
                                    description = EXCLUDED.description,
                                    sort_order = EXCLUDED.sort_order,
                                    updated_at_utc_ms = EXCLUDED.updated_at_utc_ms
                                """)
                        .param("id", ch.getId())
                        .param("name", ch.getName())
                        .param("provider", ch.getProvider())
                        .param("enabled", ch.isEnabled())
                        .param("urlCiphertext", encryptUrl(ch.getUrl()))
                        .param("urlEnv", ch.getUrlEnv())
                        .param("secretCiphertext", encrypted)
                        .param("secretEnv", ch.getSecretEnv())
                        .param("notifyAlerts", ch.isNotifyAlerts())
                        .param("notifyBriefings", ch.isNotifyBriefings())
                        .param("notifyFailover", ch.isNotifyFailover())
                        .param("description", ch.getDescription())
                        .param("sortOrder", i)
                        .param("updatedAt", now)
                        .update();
            }
            if (activeIds.isEmpty()) {
                db.sql("DELETE FROM t_notification_channel").update();
            } else {
                db.sql("DELETE FROM t_notification_channel WHERE channel_id NOT IN (:ids)")
                        .param("ids", activeIds)
                        .update();
            }
        });
        recordTimestamp(now);
        return now;
    }

    @Override
    public Optional<List<CustomAlertService.CustomAlertRule>> loadCustomAlertRules() {
        return readConfigRow(KEY_CUSTOM_ALERTS).map(row -> {
            recordTimestamp(row.updatedAtUtcMs());
            try {
                List<CustomAlertService.CustomAlertRule> list = JsonYamlUtils.jsonMapper()
                        .readValue(row.payloadJson(), new TypeReference<>() {});
                return list != null ? new ArrayList<>(list) : new ArrayList<>();
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to deserialize custom alert rules from PostgreSQL", ex);
            }
        });
    }

    @Override
    public long saveCustomAlertRules(List<CustomAlertService.CustomAlertRule> rules) {
        long now = System.currentTimeMillis();
        String json = JsonYamlUtils.writeJsonUnchecked(rules != null ? rules : List.of());
        upsertConfigRow(KEY_CUSTOM_ALERTS, json, now);
        recordTimestamp(now);
        return now;
    }

    @Override
    public long lastUpdatedAtUtcMs() {
        return lastUpdatedAtUtcMs;
    }

    private Optional<ConfigRow> readConfigRow(String key) {
        return db.sql("SELECT payload_json, updated_at_utc_ms FROM t_notification_config WHERE config_key = :key")
                .param("key", key)
                .query((rs, rowNum) -> new ConfigRow(rs.getString("payload_json"), rs.getLong("updated_at_utc_ms")))
                .optional();
    }

    private void upsertConfigRow(String key, String payloadJson, long updatedAtUtcMs) {
        db.sql("""
                        INSERT INTO t_notification_config (config_key, payload_json, version, updated_at_utc_ms)
                        VALUES (:key, :payload, 1, :updatedAt)
                        ON CONFLICT (config_key) DO UPDATE SET
                            payload_json = EXCLUDED.payload_json,
                            version = t_notification_config.version + 1,
                            updated_at_utc_ms = EXCLUDED.updated_at_utc_ms
                        """)
                .param("key", key)
                .param("payload", payloadJson)
                .param("updatedAt", updatedAtUtcMs)
                .update();
    }

    private long queryLatestTimestampQuietly() {
        try {
            Long maxConfig = db.sql("SELECT COALESCE(MAX(updated_at_utc_ms), 0) FROM t_notification_config")
                    .query(Long.class).single();
            Long maxChannel = db.sql("SELECT COALESCE(MAX(updated_at_utc_ms), 0) FROM t_notification_channel")
                    .query(Long.class).single();
            return Math.max(maxConfig != null ? maxConfig : 0L, maxChannel != null ? maxChannel : 0L);
        } catch (Exception ex) {
            log.debug("Could not query latest notification timestamp: {}", ex.getMessage());
            return 0L;
        }
    }

    private void recordTimestamp(long ts) {
        if (ts > this.lastUpdatedAtUtcMs) {
            this.lastUpdatedAtUtcMs = ts;
        }
    }

    private record ConfigRow(String payloadJson, long updatedAtUtcMs) {}

    private record LegacyUrl(String channelId, String url) {}

    private record ChannelRow(
            String channelId,
            String name,
            String provider,
            boolean enabled,
            String urlCiphertext,
            String urlEnv,
            String secretCiphertext,
            String secretEnv,
            boolean notifyAlerts,
            boolean notifyBriefings,
            boolean notifyFailover,
            String description,
            long updatedAtUtcMs
    ) {}
}
