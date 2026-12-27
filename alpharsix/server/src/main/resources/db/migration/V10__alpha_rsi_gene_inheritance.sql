-- AlphaRsiX α-Rsi Gene Inheritance & Full Trial Artifact Persistence (V10)
-- Strictly additive migration on top of V7–V9 (never rewrites historical migrations).
-- Adds:
--   1. mutated_params_json: structured parameter/threshold map for Optuna TPE and history-guided search.
--   2. artifact_content: full mutated .set or Slots/*.mqh source for parent inheritance & HOLDOUT champion testing.
--   3. slot_rel_path: relative target slot path (empty for L1_SET, Slots/AlphaEntryFilter.mqh for L2, Slots/AlphaExitRule.mqh for L3).

ALTER TABLE t_rsi_trial
    ADD COLUMN IF NOT EXISTS mutated_params_json JSONB
        CHECK (mutated_params_json IS NULL OR jsonb_typeof(mutated_params_json) = 'object'),
    ADD COLUMN IF NOT EXISTS artifact_content TEXT,
    ADD COLUMN IF NOT EXISTS slot_rel_path VARCHAR(255);
