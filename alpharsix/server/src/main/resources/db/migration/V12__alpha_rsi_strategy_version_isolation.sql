-- AlphaRsiX α-Rsi Immutable Strategy Versions & Campaign Snapshot Freeze (V12)
-- Strictly additive migration on top of V7–V11 (never rewrites historical migrations).
-- Implements Doc 23 (Strategy Family -> Immutable StrategyVersion -> Frozen Campaign -> Trial):
--   1. t_rsi_strategy_version: immutable execution baseline with unique (profile_id, version_no)
--      and unique (profile_id, content_fingerprint) for concurrency-safe idempotent reuse.
--   2. t_rsi_campaign: binds strategy_version_id, frozen_profile_snapshot_json, and execution hashes
--      (manifest_sha256, base_set_sha256, search_space_sha256, policy_sha256).
--   3. t_rsi_pending_dispatch / t_rsi_trial / t_rsi_candidate_promotion: propagate strategy_version_id
--      and expected_artifact_sha256 for fail-closed receipt & HOLDOUT verification.
--   4. Historical campaigns without verified version snapshots are marked legacy_unverified = TRUE
--      (read-only audit only; never backfilled from current mutable profile).

CREATE TABLE IF NOT EXISTS t_rsi_strategy_version (
    version_id            VARCHAR(64) PRIMARY KEY,
    profile_id            VARCHAR(64) NOT NULL REFERENCES t_rsi_ea_profile (profile_id),
    version_no            INTEGER NOT NULL CHECK (version_no >= 1),
    parent_version_id     VARCHAR(64) REFERENCES t_rsi_strategy_version (version_id),
    origin_trial_id       VARCHAR(64) REFERENCES t_rsi_trial (trial_id),
    ea_name               VARCHAR(128) NOT NULL,
    symbol                VARCHAR(24) NOT NULL,
    magic_number          BIGINT,
    base_mq5_path         TEXT NOT NULL,
    core_manifest_sha256  TEXT NOT NULL CHECK (core_manifest_sha256 ~ '^[0-9a-f]{64}$'),
    core_files_json       JSONB NOT NULL CHECK (jsonb_typeof(core_files_json) = 'array'),
    evolvable_slots_json  JSONB NOT NULL CHECK (jsonb_typeof(evolvable_slots_json) = 'array'),
    param_bounds_json     JSONB NOT NULL CHECK (jsonb_typeof(param_bounds_json) = 'object'),
    base_set_content      TEXT NOT NULL,
    base_set_sha256       TEXT NOT NULL CHECK (base_set_sha256 ~ '^[0-9a-f]{64}$'),
    search_space_sha256   TEXT NOT NULL CHECK (search_space_sha256 ~ '^[0-9a-f]{64}$'),
    manifest_json         JSONB NOT NULL DEFAULT '{}'::jsonb
                          CHECK (jsonb_typeof(manifest_json) = 'object'),
    manifest_sha256       TEXT NOT NULL CHECK (manifest_sha256 ~ '^[0-9a-f]{64}$'),
    content_fingerprint   TEXT NOT NULL CHECK (content_fingerprint ~ '^[0-9a-f]{64}$'),
    change_reason         TEXT,
    legacy_unverified     BOOLEAN NOT NULL DEFAULT FALSE,
    created_at_utc_ms     BIGINT NOT NULL,
    UNIQUE (profile_id, version_no),
    UNIQUE (profile_id, content_fingerprint)
);

CREATE INDEX IF NOT EXISTS idx_rsi_strategy_version_profile
    ON t_rsi_strategy_version (profile_id, version_no DESC);

ALTER TABLE t_rsi_ea_profile
    ADD COLUMN IF NOT EXISTS active_version_id VARCHAR(64)
        REFERENCES t_rsi_strategy_version (version_id);

ALTER TABLE t_rsi_campaign
    ADD COLUMN IF NOT EXISTS strategy_version_id VARCHAR(64)
        REFERENCES t_rsi_strategy_version (version_id),
    ADD COLUMN IF NOT EXISTS frozen_profile_snapshot_json JSONB
        CHECK (frozen_profile_snapshot_json IS NULL OR jsonb_typeof(frozen_profile_snapshot_json) = 'object'),
    ADD COLUMN IF NOT EXISTS manifest_sha256 TEXT
        CHECK (manifest_sha256 IS NULL OR manifest_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN IF NOT EXISTS base_set_sha256 TEXT
        CHECK (base_set_sha256 IS NULL OR base_set_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN IF NOT EXISTS search_space_sha256 TEXT
        CHECK (search_space_sha256 IS NULL OR search_space_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN IF NOT EXISTS policy_sha256 TEXT
        CHECK (policy_sha256 IS NULL OR policy_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN IF NOT EXISTS legacy_unverified BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX IF NOT EXISTS idx_rsi_campaign_strategy_version
    ON t_rsi_campaign (strategy_version_id, updated_at_utc_ms DESC);

UPDATE t_rsi_campaign
SET legacy_unverified = TRUE
WHERE strategy_version_id IS NULL;

ALTER TABLE t_rsi_pending_dispatch
    ADD COLUMN IF NOT EXISTS strategy_version_id VARCHAR(64),
    ADD COLUMN IF NOT EXISTS manifest_sha256 TEXT
        CHECK (manifest_sha256 IS NULL OR manifest_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN IF NOT EXISTS expected_artifact_sha256 TEXT
        CHECK (expected_artifact_sha256 IS NULL OR expected_artifact_sha256 ~ '^[0-9a-f]{64}$');

ALTER TABLE t_rsi_trial
    ADD COLUMN IF NOT EXISTS strategy_version_id VARCHAR(64)
        REFERENCES t_rsi_strategy_version (version_id),
    ADD COLUMN IF NOT EXISTS manifest_sha256 TEXT
        CHECK (manifest_sha256 IS NULL OR manifest_sha256 ~ '^[0-9a-f]{64}$');

CREATE INDEX IF NOT EXISTS idx_rsi_trial_strategy_version
    ON t_rsi_trial (strategy_version_id, created_at_utc_ms DESC);

ALTER TABLE t_rsi_candidate_promotion
    ADD COLUMN IF NOT EXISTS strategy_version_id VARCHAR(64)
        REFERENCES t_rsi_strategy_version (version_id);
