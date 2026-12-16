package com.quant.alpharsix.server.framework.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.DriverManager;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WebhookUrlMigrationTest {
    private static final String LEGACY = "https://legacy.example.invalid/hooks/fixture";

    @Test
    void upgradesLegacyRowsWithoutMutatingNormalReadsAndCanApplyOnce() throws Exception {
        var ds = fixture();
        var db = JdbcClient.create(ds);
        seed(db, "legacy", LEGACY, "", "");
        seed(db, "env", "", "", "");
        db.sql("UPDATE t_notification_channel SET url_env = 'WEBHOOK_FIXTURE' WHERE channel_id = 'env'").update();
        var withoutKey = new NotificationSecretCipher("", null);
        var store = new PostgresNotificationConfigStore(db,
                new TransactionTemplate(new DataSourceTransactionManager(ds)), withoutKey);
        var config = store.loadWebhookConfig().orElseThrow().config();
        assertEquals(LEGACY, config.getChannels().stream().filter(ch -> ch.getId().equals("legacy"))
                .findFirst().orElseThrow().getUrl());
        assertEquals("WEBHOOK_FIXTURE", config.getChannels().stream().filter(ch -> ch.getId().equals("env"))
                .findFirst().orElseThrow().getUrlEnv());
        assertEquals(LEGACY, cell(db, "legacy", "url"));
        assertEquals("", cell(db, "legacy", "url_ciphertext"));

        var cipher = new NotificationSecretCipher("fixture-master-key", null);
        try (var conn = ds.getConnection()) {
            assertThrows(IllegalArgumentException.class, () -> WebhookUrlMigration.run(conn, withoutKey, true));
            assertEquals(1, WebhookUrlMigration.run(conn, cipher, false));
            assertEquals(LEGACY, cell(db, "legacy", "url"));
            assertEquals(1, WebhookUrlMigration.run(conn, cipher, true));
            assertEquals(0, WebhookUrlMigration.run(conn, cipher, true));
        }
        assertEquals("", cell(db, "legacy", "url"));
        String encrypted = cell(db, "legacy", "url_ciphertext");
        assertTrue(encrypted.startsWith("v1:"));
        assertEquals(LEGACY, cipher.decrypt(encrypted));
        var restarted = new PostgresNotificationConfigStore(db,
                new TransactionTemplate(new DataSourceTransactionManager(ds)),
                new NotificationSecretCipher("fixture-master-key", null));
        assertEquals(LEGACY, restarted.loadWebhookConfig().orElseThrow().config().getChannels().stream()
                .filter(ch -> ch.getId().equals("legacy")).findFirst().orElseThrow().getUrl());
        assertEquals("WEBHOOK_FIXTURE", cell(db, "env", "url_env"));
    }

    @Test
    void wrongKeyDoesNotBackfillAnyRow() throws Exception {
        var ds = fixture();
        var db = JdbcClient.create(ds);
        seed(db, "a-legacy", LEGACY, "", "");
        var existingKey = new NotificationSecretCipher("correct-fixture-key", null);
        String ciphertext = existingKey.encrypt("existing-fixture-secret");
        seed(db, "z-existing", "", "", ciphertext);
        try (var conn = ds.getConnection()) {
            var wrongKey = new NotificationSecretCipher("wrong-fixture-key", null);
            assertThrows(IllegalStateException.class, () -> WebhookUrlMigration.run(conn, wrongKey, false));
            assertThrows(IllegalStateException.class, () -> WebhookUrlMigration.run(conn, wrongKey, true));
            assertEquals(LEGACY, cell(db, "a-legacy", "url"));
            assertEquals("", cell(db, "a-legacy", "url_ciphertext"));
            assertEquals(ciphertext, cell(db, "z-existing", "secret_ciphertext"));
            assertEquals(1, WebhookUrlMigration.run(conn, existingKey, true));
        }
    }

    private static DriverManagerDataSource fixture() throws Exception {
        String base = System.getenv("ALPHARSIX_WEBHOOK_TEST_POSTGRES");
        assumeTrue("jdbc:postgresql://127.0.0.1:5432/alpharsix_webhook_fixture".equals(base),
                "Only runs against the isolated loopback fixture database.");
        String schema = "test_" + UUID.randomUUID().toString().replace("-", "");
        try (var conn = DriverManager.getConnection(base, "postgres", "alpharsix-disposable-fixture");
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA " + schema);
        }
        var ds = new DriverManagerDataSource(base + "?currentSchema=" + schema, "postgres", "alpharsix-disposable-fixture");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql"),
                new ClassPathResource("db/migration/V2__notification_config.sql"),
                new ClassPathResource("db/migration/V3__version_backtest_archive.sql"),
                new ClassPathResource("db/migration/V4__encrypt_webhook_url.sql")).execute(ds);
        return ds;
    }

    private static void seed(JdbcClient db, String id, String url, String encrypted, String secret) {
        db.sql("""
                INSERT INTO t_notification_channel (channel_id, name, provider, enabled, url, url_ciphertext,
                    secret_ciphertext, updated_at_utc_ms)
                VALUES (:id, :id, 'GENERIC', true, :url, :encrypted, :secret, 1)
                """).param("id", id).param("url", url).param("encrypted", encrypted).param("secret", secret).update();
    }

    private static String cell(JdbcClient db, String id, String column) {
        return db.sql("SELECT " + column + " FROM t_notification_channel WHERE channel_id = :id")
                .param("id", id).query(String.class).single();
    }
}
