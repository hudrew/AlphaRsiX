-- AlphaRsiX α-Rsi Durable Pending Dispatch Context (V11)
-- Strictly additive migration on top of V7–V10 (never rewrites historical migrations).
-- Persists in-flight MT5 evolution dispatch metadata (parentTrialId, hypothesis, diff, mutated_params,
-- artifact_content, slot_rel_path, llm_trace_sha256, token_usage) so server restarts never drop gene context.

CREATE TABLE IF NOT EXISTS t_rsi_pending_dispatch (
    mt5_job_id          VARCHAR(64) PRIMARY KEY,
    campaign_id         VARCHAR(64) NOT NULL,
    parent_trial_id     VARCHAR(64),
    hypothesis_json     JSONB NOT NULL DEFAULT '{}'::jsonb,
    mutation_diff_text  TEXT,
    mutated_params_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    artifact_content    TEXT,
    slot_rel_path       VARCHAR(255),
    llm_trace_sha256    VARCHAR(64),
    token_usage         INT NOT NULL DEFAULT 0,
    created_at_utc_ms   BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rsi_pending_dispatch_campaign
    ON t_rsi_pending_dispatch (campaign_id, created_at_utc_ms DESC);
