-- AlphaRsiX α-Rsi Quantitative Hardening & Drift Monitoring Schema (V8)
-- Strictly additive migration on top of V7 (never rewrites V7).
-- Enforces:
--   1. Cross-campaign cumulative trial tracking on t_rsi_ea_profile (multiple-testing defense).
--   2. Macro event distance & counterfactual shadow outcome columns on t_rsi_feature_snapshot.
--   3. Purge/Embargo time gap, dataset version hash, and regime filter on t_rsi_campaign.
--   4. Single-use HOLDOUT consumption lock table (t_rsi_holdout_slot).
--   5. Live/Demo online drift & alpha decay radar snapshots (t_rsi_drift_snapshot).

ALTER TABLE t_rsi_ea_profile
    ADD COLUMN cumulative_trials_n INTEGER NOT NULL DEFAULT 0
        CHECK (cumulative_trials_n >= 0);

ALTER TABLE t_rsi_feature_snapshot
    ADD COLUMN mins_to_high_impact_event INTEGER,
    ADD COLUMN mins_since_high_impact_event INTEGER,
    ADD COLUMN shadow_r_multiple DOUBLE PRECISION,
    ADD COLUMN shadow_mfe_atr DOUBLE PRECISION,
    ADD COLUMN shadow_mae_atr DOUBLE PRECISION;

ALTER TABLE t_rsi_campaign
    ADD COLUMN embargo_sec INTEGER NOT NULL DEFAULT 3600
        CHECK (embargo_sec >= 0),
    ADD COLUMN dataset_version_sha256 TEXT
        CHECK (dataset_version_sha256 IS NULL OR dataset_version_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN regime_filter VARCHAR(32);

ALTER TABLE t_rsi_campaign
    ADD CONSTRAINT chk_rsi_campaign_embargo
        CHECK (valid_start_utc_ms >= train_end_utc_ms + (embargo_sec::BIGINT * 1000));

CREATE TABLE t_rsi_holdout_slot (
    holdout_slot_id           VARCHAR(64) PRIMARY KEY,
    symbol                    VARCHAR(24) NOT NULL,
    window_start_utc_ms       BIGINT NOT NULL,
    window_end_utc_ms         BIGINT NOT NULL,
    dataset_sha256            TEXT NOT NULL CHECK (dataset_sha256 ~ '^[0-9a-f]{64}$'),
    status                    VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE'
                              CHECK (status IN ('AVAILABLE', 'CONSUMED')),
    consumed_by_promotion_id  VARCHAR(64) REFERENCES t_rsi_candidate_promotion (promotion_id),
    consumed_at_utc_ms        BIGINT,
    created_at_utc_ms         BIGINT NOT NULL,
    CHECK (window_end_utc_ms > window_start_utc_ms),
    CHECK (
        (status = 'AVAILABLE' AND consumed_by_promotion_id IS NULL AND consumed_at_utc_ms IS NULL)
        OR (status = 'CONSUMED' AND consumed_by_promotion_id IS NOT NULL AND consumed_at_utc_ms IS NOT NULL)
    ),
    UNIQUE (symbol, window_start_utc_ms, window_end_utc_ms, dataset_sha256)
);

CREATE INDEX idx_rsi_holdout_slot_lookup
    ON t_rsi_holdout_slot (symbol, status, window_start_utc_ms);

CREATE TABLE t_rsi_drift_snapshot (
    drift_id                   VARCHAR(64) PRIMARY KEY,
    promotion_id               VARCHAR(64) NOT NULL REFERENCES t_rsi_candidate_promotion (promotion_id),
    account_id                 VARCHAR(64) NOT NULL,
    run_mode                   VARCHAR(16) NOT NULL CHECK (run_mode IN ('DEMO', 'LIVE')),
    window_trades              INTEGER NOT NULL CHECK (window_trades >= 1),
    psi_score                  DOUBLE PRECISION NOT NULL CHECK (psi_score >= 0),
    cusum_stat                 DOUBLE PRECISION NOT NULL,
    live_expectancy_r          DOUBLE PRECISION NOT NULL,
    oos_baseline_expectancy_r  DOUBLE PRECISION NOT NULL,
    slippage_overrun_ratio     DOUBLE PRECISION NOT NULL CHECK (slippage_overrun_ratio >= 0),
    drift_state                VARCHAR(24) NOT NULL
                               CHECK (drift_state IN ('HEALTHY', 'WARN', 'RETIRE_SUGGESTED')),
    evaluated_at_utc_ms        BIGINT NOT NULL
);

CREATE INDEX idx_rsi_drift_promotion
    ON t_rsi_drift_snapshot (promotion_id, evaluated_at_utc_ms DESC);
CREATE INDEX idx_rsi_drift_state
    ON t_rsi_drift_snapshot (drift_state, evaluated_at_utc_ms DESC);
