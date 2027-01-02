-- AlphaRsiX Flyway V14: UI preferences, chart drawings/notes, macro snapshots,
-- datasource health audit log, and alert lifecycle event persistence.
-- Strictly additive migration preserving V1-V13 historical schemas and db/schema.sql.
-- Cold/Hot Tiering Rule: NEVER store raw high-frequency ticks or plaintext secrets here.

CREATE TABLE IF NOT EXISTS t_ui_preference (
    profile_key           VARCHAR(64) PRIMARY KEY,
    favorite_menus_json   TEXT NOT NULL DEFAULT '[]',
    chart_indicators_json TEXT NOT NULL DEFAULT '{}',
    chart_presets_json    TEXT NOT NULL DEFAULT '[]',
    favorites_configured  BOOLEAN NOT NULL DEFAULT FALSE,
    chart_configured      BOOLEAN NOT NULL DEFAULT FALSE,
    version               BIGINT NOT NULL DEFAULT 1,
    updated_at_utc_ms     BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS t_chart_drawing (
    scope_symbol    VARCHAR(64) NOT NULL,
    scope_timeframe VARCHAR(64) NOT NULL,
    drawings_json   TEXT NOT NULL DEFAULT '[]',
    updated_at_utc_ms BIGINT NOT NULL,
    PRIMARY KEY (scope_symbol, scope_timeframe)
);

CREATE TABLE IF NOT EXISTS t_chart_note (
    note_id         VARCHAR(64) PRIMARY KEY,
    symbol          VARCHAR(24) NOT NULL,
    timeframe       VARCHAR(16) NOT NULL,
    bar_utc_ms      BIGINT NOT NULL,
    price           DOUBLE PRECISION NOT NULL,
    tag             VARCHAR(64) NOT NULL,
    content         TEXT NOT NULL,
    created_at_utc_ms BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_chart_note_scope
    ON t_chart_note (symbol, timeframe, created_at_utc_ms DESC);

CREATE TABLE IF NOT EXISTS t_macro_factor_snapshot (
    id                 BIGSERIAL PRIMARY KEY,
    captured_at_utc_ms BIGINT NOT NULL,
    source_id          VARCHAR(64) NOT NULL,
    regime_label       VARCHAR(64),
    stale              BOOLEAN NOT NULL DEFAULT FALSE,
    payload_json       TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_macro_snapshot_time
    ON t_macro_factor_snapshot (captured_at_utc_ms DESC);

CREATE TABLE IF NOT EXISTS t_datasource_health_log (
    id                BIGSERIAL PRIMARY KEY,
    domain            VARCHAR(24) NOT NULL,
    source_id         VARCHAR(64) NOT NULL,
    event_type        VARCHAR(32) NOT NULL,
    healthy           BOOLEAN,
    latency_ms        BIGINT,
    message           TEXT,
    checked_at_utc_ms BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ds_health_log_lookup
    ON t_datasource_health_log (domain, checked_at_utc_ms DESC);

CREATE TABLE IF NOT EXISTS t_alert_event (
    alert_id           VARCHAR(128) PRIMARY KEY,
    symbol             VARCHAR(24) NOT NULL,
    timeframe          VARCHAR(16) NOT NULL,
    alert_type         VARCHAR(64) NOT NULL,
    category           VARCHAR(32),
    severity           VARCHAR(16),
    direction          VARCHAR(16),
    price              DOUBLE PRECISION,
    alpharsix          VARCHAR(32),
    aligned            BOOLEAN,
    title              VARCHAR(256),
    detail             TEXT,
    triggered_utc_ms   BIGINT NOT NULL,
    ack_status         VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
    ack_note           TEXT,
    ack_updated_utc_ms BIGINT
);
CREATE INDEX IF NOT EXISTS idx_alert_event_time
    ON t_alert_event (triggered_utc_ms DESC);
CREATE INDEX IF NOT EXISTS idx_alert_event_symbol
    ON t_alert_event (symbol, triggered_utc_ms DESC);
