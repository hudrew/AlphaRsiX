package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.persistence.NotificationSecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class NotificationPersistenceTest {

    @Test
    void secretCipherEncryptsAndDecryptsAcrossRestart(@TempDir Path dir) {
        NotificationSecretCipher c1 = new NotificationSecretCipher("", dir);
        assertEquals("KEY_FILE", c1.keySource());
        assertTrue(Files.isRegularFile(dir.resolve(".notification-master.key")));

        String enc1 = c1.encrypt("SEC_dingtalk_12345");
        String enc2 = c1.encrypt("SEC_dingtalk_12345");
        assertTrue(enc1.startsWith("v1:"));
        assertNotEquals(enc1, enc2); // fresh random IV per encryption

        // Simulate restart with same config directory
        NotificationSecretCipher c2 = new NotificationSecretCipher("", dir);
        assertEquals("SEC_dingtalk_12345", c2.decrypt(enc1));
        assertEquals("SEC_dingtalk_12345", c2.decrypt(enc2));

        // Explicit master key takes priority
        NotificationSecretCipher envCipher = new NotificationSecretCipher("custom-master-secret", dir);
        assertEquals("ENV_MASTER_KEY", envCipher.keySource());
        String envEnc = envCipher.encrypt("feishu-secret-xyz");
        assertEquals("feishu-secret-xyz", new NotificationSecretCipher("custom-master-secret", dir).decrypt(envEnc));
    }

    @Test
    void corruptConfigsAreBackedUpAndReportedInsteadOfSilentReset(@TempDir Path dir) throws Exception {
        Path extPath = dir.resolve("external-sources.yaml");
        Files.writeString(extPath, "webhooks:\n  channels: [not-a-valid-channel\n");
        ExternalDataSourceHub hub = new ExternalDataSourceHub(extPath);
        assertFalse(hub.getLastLoadWarning().isBlank());
        try (var stream = Files.list(dir)) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().startsWith("external-sources.yaml.corrupt.")));
        }

        Path indPath = dir.resolve("indicators-default.yaml");
        Files.writeString(indPath, "alerts: [broken\n");
        AlpharsixServerProperties props = new AlpharsixServerProperties();
        props.setEngineConfigPath(dir.resolve("alpharsix-engine-default.yaml").toString());
        ConfigLoaderService loader = new ConfigLoaderService(props);
        loader.loadIndicatorConfigSafe();
        assertFalse(loader.getLastIndicatorLoadWarning().isBlank());
        try (var stream = Files.list(dir)) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().startsWith("indicators-default.yaml.corrupt.")));
        }
    }

    @Test
    void externalHubSnapshotApplyAndReloadWorkCleanly(@TempDir Path dir) throws Exception {
        Path extPath = dir.resolve("external-sources.yaml");
        ExternalDataSourceHub hub = new ExternalDataSourceHub(extPath);

        ExternalSourcesConfig.WebhookChannelsConfig webhooks = new ExternalSourcesConfig.WebhookChannelsConfig();
        webhooks.setNotifyOnDataSourceFailover(false);
        webhooks.setChannels(List.of(
                ExternalSourcesConfig.WebhookChannelEntry.of(
                        "feishu-ops", "飞书告警群", "FEISHU", true,
                        "https://open.feishu.cn/open-apis/bot/v2/hook/test", "", "",
                        true, false, true, "Ops channel")
        ));

        hub.applyWebhooksSnapshot(webhooks, Map.of("feishu-ops", "secret-feishu-999"), true);
        assertEquals("secret-feishu-999", hub.getWebhookSecretsSnapshot().get("feishu-ops"));
        assertTrue(Files.isRegularFile(extPath));

        // Simulate fresh restart reading persisted YAML + secrets
        ExternalDataSourceHub restarted = new ExternalDataSourceHub(extPath);
        assertFalse(restarted.getConfigSnapshot().getWebhooks().isNotifyOnDataSourceFailover());
        assertEquals(1, restarted.getConfigSnapshot().getWebhooks().getChannels().size());
        assertEquals("secret-feishu-999", restarted.getWebhookSecretsSnapshot().get("feishu-ops"));

        // Mutate file externally (like rollback) and verify reloadFromDisk updates memory
        ExternalSourcesConfig rollbackCfg = ExternalSourcesConfig.builtInDefaults();
        rollbackCfg.getWebhooks().setNotifyOnDataSourceFailover(true);
        ExternalSourcesConfig.saveYamlAtomic(extPath, rollbackCfg);
        restarted.reloadFromDisk();
        assertTrue(restarted.getConfigSnapshot().getWebhooks().isNotifyOnDataSourceFailover());
    }

    @Test
    void customAlertServiceFiresChangeListenerAndReplacesRules(@TempDir Path dir) throws Exception {
        CustomAlertService svc = new CustomAlertService(dir.resolve("custom-alerts.yaml"), dir.resolve("out"));
        AtomicInteger notifications = new AtomicInteger();
        svc.setOnRulesChanged(rules -> notifications.incrementAndGet());

        CustomAlertService.CustomAlertRule rule = new CustomAlertService.CustomAlertRule();
        rule.setSymbol("XAUUSD");
        rule.setConditionType("PRICE_ABOVE");
        rule.setThreshold(3200.0);
        svc.createRule(rule);
        assertEquals(1, notifications.get());
        assertEquals(1, svc.listRules().size());

        // replaceRules (used during DB bootstrap) should not re-trigger listener
        svc.replaceRules(List.of(), true);
        assertEquals(1, notifications.get());
        assertTrue(svc.listRules().isEmpty());
    }
}
