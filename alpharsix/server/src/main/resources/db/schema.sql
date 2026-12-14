-- Market Alpharsix Engine — 8 Core Structured Tables DDL (PostgreSQL 16 / Standard SQL)
-- Cold/Hot Tiering Rule: NEVER insert raw high-frequency ticks into relational tables.

CREATE TABLE IF NOT EXISTS t_instrument_spec (
    symbol                       VARCHAR(24) PRIMARY KEY,
    asset_class                  VARCHAR(24) NOT NULL,
    profile                      VARCHAR(32) NOT NULL,
    base_currency                VARCHAR(12) NOT NULL,
    quote_currency               VARCHAR(12) NOT NULL,
    affected_news_currencies     VARCHAR(64) NOT NULL,
    pip_size                     DOUBLE PRECISION NOT NULL,
    contract_size                DOUBLE PRECISION NOT NULL,
    quote_to_usd_fallback_rate   DOUBLE PRECISION NOT NULL,
    commission_per_lot_usd       DOUBLE PRECISION NOT NULL,
    max_absolute_spread_pips     DOUBLE PRECISION NOT NULL,
    default_slippage_normal_pips DOUBLE PRECISION NOT NULL,
    default_slippage_stress_pips DOUBLE PRECISION NOT NULL,
    updated_at_utc_ms            BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS t_engine_run (
    run_id            VARCHAR(64) PRIMARY KEY,
    mode              VARCHAR(16) NOT NULL,
    engine_version    VARCHAR(32) NOT NULL,
    config_hash       VARCHAR(64) NOT NULL,
    config_json       TEXT NOT NULL,
    created_at_utc_ms BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS t_market_bar (
    source_id          VARCHAR(32) NOT NULL,
    symbol             VARCHAR(24) NOT NULL,
    timeframe          VARCHAR(12) NOT NULL,
    open_time_utc      BIGINT NOT NULL,
    close_time_utc     BIGINT NOT NULL,
    open_price         DOUBLE PRECISION NOT NULL,
    high_price         DOUBLE PRECISION NOT NULL,
    low_price          DOUBLE PRECISION NOT NULL,
    close_price        DOUBLE PRECISION NOT NULL,
    tick_count         BIGINT NOT NULL,
    closed             BOOLEAN NOT NULL DEFAULT TRUE,
    PRIMARY KEY (source_id, symbol, timeframe, open_time_utc)
);

CREATE TABLE IF NOT EXISTS t_alpharsix_segment (
    id                 BIGSERIAL PRIMARY KEY,
    run_id             VARCHAR(64) NOT NULL,
    symbol             VARCHAR(24) NOT NULL,
    timeframe          VARCHAR(12) NOT NULL,
    alpharsix             VARCHAR(24) NOT NULL,
    direction          VARCHAR(16) NOT NULL,
    start_utc_ms       BIGINT NOT NULL,
    end_utc_ms         BIGINT NOT NULL,
    duration_sec       BIGINT NOT NULL,
    bar_count          INTEGER NOT NULL,
    entry_mid          DOUBLE PRECISION NOT NULL,
    exit_mid           DOUBLE PRECISION NOT NULL,
    mfe_atr            DOUBLE PRECISION,
    mae_atr            DOUBLE PRECISION
);
CREATE INDEX IF NOT EXISTS idx_alpharsix_segment_lookup
    ON t_alpharsix_segment (run_id, symbol, timeframe, start_utc_ms);

CREATE TABLE IF NOT EXISTS t_alpharsix_event (
    id                 BIGSERIAL PRIMARY KEY,
    run_id             VARCHAR(64) NOT NULL,
    source_id          VARCHAR(32) NOT NULL,
    symbol             VARCHAR(24) NOT NULL,
    timeframe          VARCHAR(12) NOT NULL,
    utc_ts             BIGINT NOT NULL,
    previous_alpharsix    VARCHAR(24) NOT NULL,
    new_alpharsix         VARCHAR(24) NOT NULL,
    direction          VARCHAR(16) NOT NULL,
    strategy_bias      VARCHAR(24) NOT NULL,
    halt_action        VARCHAR(24) NOT NULL,
    confidence         DOUBLE PRECISION NOT NULL,
    reason_code        VARCHAR(64) NOT NULL,
    feature_json       TEXT
);
CREATE INDEX IF NOT EXISTS idx_alpharsix_event_lookup
    ON t_alpharsix_event (run_id, symbol, timeframe, utc_ts);

CREATE TABLE IF NOT EXISTS t_eval_metric (
    run_id                 VARCHAR(64) NOT NULL,
    symbol                 VARCHAR(24) NOT NULL,
    timeframe              VARCHAR(12) NOT NULL,
    split_type             VARCHAR(16) NOT NULL,
    trend_precision        DOUBLE PRECISION,
    chop_precision         DOUBLE PRECISION,
    trend_opp_false_rate   DOUBLE PRECISION,
    chop_opp_false_rate    DOUBLE PRECISION,
    delta_tc_atr           DOUBLE PRECISION,
    delta_tc_p_value       DOUBLE PRECISION,
    mean_lag               DOUBLE PRECISION,
    flip_rate              DOUBLE PRECISION,
    net_expectancy_normal  DOUBLE PRECISION,
    net_expectancy_stress  DOUBLE PRECISION,
    gate_passed            BOOLEAN NOT NULL DEFAULT FALSE,
    metrics_json           TEXT,
    PRIMARY KEY (run_id, symbol, timeframe, split_type)
);

CREATE TABLE IF NOT EXISTS t_calendar_event (
    event_id               VARCHAR(64) PRIMARY KEY,
    currency               VARCHAR(12) NOT NULL,
    country                VARCHAR(32),
    importance             VARCHAR(16) NOT NULL,
    event_name             VARCHAR(256) NOT NULL,
    event_utc_ms           BIGINT NOT NULL,
    blackout_start_utc_ms  BIGINT NOT NULL,
    blackout_end_utc_ms    BIGINT NOT NULL,
    actual_val             VARCHAR(64),
    forecast_val           VARCHAR(64),
    previous_val           VARCHAR(64)
);
CREATE INDEX IF NOT EXISTS idx_calendar_event_blackout
    ON t_calendar_event (currency, blackout_start_utc_ms, blackout_end_utc_ms);

CREATE TABLE IF NOT EXISTS t_ai_assessment (
    input_hash         VARCHAR(64) PRIMARY KEY,
    run_id             VARCHAR(64) NOT NULL,
    symbol             VARCHAR(24) NOT NULL,
    timeframe          VARCHAR(12) NOT NULL,
    utc_ts             BIGINT NOT NULL,
    provider           VARCHAR(32) NOT NULL,
    model              VARCHAR(64) NOT NULL,
    ai_alpharsix          VARCHAR(24) NOT NULL,
    ai_direction       VARCHAR(16) NOT NULL,
    ai_confidence      DOUBLE PRECISION NOT NULL,
    agree_with_quant   BOOLEAN NOT NULL,
    veto_recommended   BOOLEAN NOT NULL,
    key_patterns_json  TEXT,
    reasoning_summary  TEXT,
    latency_ms         BIGINT NOT NULL,
    from_cache         BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX IF NOT EXISTS idx_ai_assessment_lookup
    ON t_ai_assessment (run_id, symbol, timeframe, utc_ts);
