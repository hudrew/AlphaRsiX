package com.quant.alpharsix.server.framework.persistence;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** Explicit maintenance command; does not start the server, run Flyway or send notifications. */
public final class WebhookUrlMigration {
    public static final String COMMAND = "--webhook-url-migration";

    private WebhookUrlMigration() {}

    public static void run(String[] args) {
        if (args.length != 2 || !COMMAND.equals(args[0])
                || !("--check".equals(args[1]) || "--apply".equals(args[1]))) {
            throw new IllegalArgumentException("Usage: " + COMMAND + " --check|--apply");
        }
        boolean apply = "--apply".equals(args[1]);
        String url = requiredEnv("ALPHARSIX_DB_URL");
        if (!url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("ALPHARSIX_DB_URL must be a PostgreSQL JDBC URL");
        }
        var cipher = new NotificationSecretCipher(requiredEnv("ALPHARSIX_CONFIG_SECRET_KEY"), null);
        String user = requiredEnv("ALPHARSIX_DB_USER");
        String password = System.getenv("ALPHARSIX_DB_PASSWORD");
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            int rows = run(connection, cipher, apply);
            System.out.printf("Webhook URL %s: %d legacy row(s)%n", apply ? "migrated" : "preflight passed", rows);
        } catch (SQLException failure) {
            throw new IllegalStateException("Webhook maintenance failed (SQLSTATE " + failure.getSQLState()
                    + "); verify the target database, permissions and Flyway V4.");
        }
    }

    static int run(Connection connection, NotificationSecretCipher cipher, boolean apply) throws SQLException {
        if (!"ENV_MASTER_KEY".equals(cipher.keySource())) {
            throw new IllegalArgumentException("Set ALPHARSIX_CONFIG_SECRET_KEY to the server's persistent master key.");
        }
        if (!connection.getAutoCommit()) {
            throw new IllegalArgumentException("Webhook maintenance requires a dedicated connection.");
        }
        connection.setAutoCommit(false);
        try {
            // Validate all encrypted credentials with the same key before writing any row.
            String sql = """
                    SELECT channel_id, url, url_ciphertext, secret_ciphertext
                    FROM t_notification_channel
                    WHERE url <> '' OR url_ciphertext <> '' OR secret_ciphertext <> ''
                    ORDER BY channel_id
                    """ + (apply ? " FOR UPDATE" : "");
            int pending = 0;
            try (var select = connection.prepareStatement(sql);
                 var rows = select.executeQuery();
                 var update = connection.prepareStatement("""
                         UPDATE t_notification_channel SET url = '', url_ciphertext = ? WHERE channel_id = ?
                         """)) {
                while (rows.next()) {
                    verifyCiphertext(cipher, rows.getString("url_ciphertext"));
                    verifyCiphertext(cipher, rows.getString("secret_ciphertext"));
                    String literal = rows.getString("url");
                    if (literal.isEmpty()) continue;
                    if (literal.isBlank()) {
                        throw new IllegalStateException("A legacy webhook URL contains only whitespace; correct it before migration.");
                    }
                    pending++;
                    if (apply) {
                        String encrypted = cipher.encrypt(literal);
                        verifyCiphertext(cipher, encrypted);
                        update.setString(1, encrypted);
                        update.setString(2, rows.getString("channel_id"));
                        update.addBatch();
                    }
                }
                if (apply) {
                    for (int count : update.executeBatch()) {
                        if (count == 0) throw new SQLException("Webhook migration row changed.");
                    }
                }
            }
            if (apply) connection.commit();
            else connection.rollback();
            return pending;
        } catch (SQLException | RuntimeException failure) {
            connection.rollback();
            throw failure;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static void verifyCiphertext(NotificationSecretCipher cipher, String value) {
        if (value.startsWith("v1:") && cipher.decrypt(value).isBlank()) {
            throw new IllegalStateException("Existing notification credentials do not match the supplied master key. No URLs migrated.");
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required.");
        return value;
    }
}
