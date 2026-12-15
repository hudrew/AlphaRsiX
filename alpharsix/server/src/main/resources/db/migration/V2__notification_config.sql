-- Persistent notification & alert configuration tables for alpharsix-server (PostgreSQL 16).
-- Managed exclusively via classpath:db/migration (never mixed into isolated research DB).

CREATE TABLE IF NOT EXISTS t_notification_channel (
    channel_id          VARCHAR(64) PRIMARY KEY,
    name                VARCHAR(128) NOT NULL,
    provider            VARCHAR(24) NOT NULL,
    enabled             BOOLEAN NOT NULL DEFAULT FALSE,
    url                 TEXT NOT NULL DEFAULT '',
    url_env             VARCHAR(128) NOT NULL DEFAULT '',
    secret_ciphertext   TEXT NOT NULL DEFAULT '',
    secret_env          VARCHAR(128) NOT NULL DEFAULT '',
    notify_alerts       BOOLEAN NOT NULL DEFAULT TRUE,
    notify_briefings    BOOLEAN NOT NULL DEFAULT TRUE,
    notify_failover     BOOLEAN NOT NULL DEFAULT TRUE,
    description         TEXT NOT NULL DEFAULT '',
    sort_order          INTEGER NOT NULL DEFAULT 0,
    updated_at_utc_ms   BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS t_notification_config (
    config_key          VARCHAR(64) PRIMARY KEY,
    payload_json        TEXT NOT NULL,
    version             BIGINT NOT NULL DEFAULT 1,
    updated_at_utc_ms   BIGINT NOT NULL
);
