-- AlphaRsiX α-Rsi Closure Hardening Schema (V9)
-- Strictly additive migration on top of V7 + V8 (never rewrites historical migrations).
-- Adds:
--   1. Idempotency unique index on t_rsi_trial (campaign_id, mt5_job_id) where mt5_job_id IS NOT NULL.
--   2. HOLDOUT slot binding and frozen canonical export manifest on t_rsi_candidate_promotion, plus UNIQUE(trial_id).
--   3. Active MT5 job tracking column on t_rsi_campaign.

CREATE UNIQUE INDEX IF NOT EXISTS idx_rsi_trial_mt5_job
    ON t_rsi_trial (campaign_id, mt5_job_id)
    WHERE mt5_job_id IS NOT NULL;

ALTER TABLE t_rsi_candidate_promotion
    ADD COLUMN IF NOT EXISTS holdout_slot_id VARCHAR(64) REFERENCES t_rsi_holdout_slot (holdout_slot_id),
    ADD COLUMN IF NOT EXISTS export_manifest_json JSONB
        CHECK (export_manifest_json IS NULL OR jsonb_typeof(export_manifest_json) = 'object');

CREATE UNIQUE INDEX IF NOT EXISTS idx_rsi_promotion_trial_unique
    ON t_rsi_candidate_promotion (trial_id);

ALTER TABLE t_rsi_campaign
    ADD COLUMN IF NOT EXISTS active_mt5_job_id VARCHAR(64);
