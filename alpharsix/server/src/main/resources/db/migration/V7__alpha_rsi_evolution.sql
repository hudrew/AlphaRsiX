-- AlphaRsiX α-Rsi Controlled Strategy Self-Evolution Schema (V7)
-- Strictly additive migration: 7 core tables for Phase 1-4.
-- Redlines enforced at DB level:
--   1. No raw tick storage (signal/deal-level snapshots only).
--   2. t_rsi_campaign physically forbids dataset_role = 'HOLDOUT'.
--   3. Content integrity hashes enforced as 64-char lowercase hex SHA-256.

CREATE TABLE t_rsi_ea_profile (
    profile_id           VARCHAR(64) PRIMARY KEY,
    ea_name              VARCHAR(128) NOT NULL,
    symbol               VARCHAR(24) NOT NULL,
    magic_number         BIGINT,
    base_mq5_path        TEXT NOT NULL,
    core_manifest_sha256 TEXT NOT NULL CHECK (core_manifest_sha256 ~ '^[0-9a-f]{64}$'),
    core_files_json      JSONB NOT NULL CHECK (jsonb_typeof(core_files_json) = 'array'),
    evolvable_slots_json JSONB NOT NULL CHECK (jsonb_typeof(evolvable_slots_json) = 'array'),
    param_bounds_json    JSONB NOT NULL CHECK (jsonb_typeof(param_bounds_json) = 'object'),
    base_set_content     TEXT NOT NULL,
    base_set_sha256      TEXT NOT NULL CHECK (base_set_sha256 ~ '^[0-9a-f]{64}$'),
    status               VARCHAR(24) NOT NULL DEFAULT 'ACTIVE'
                         CHECK (status IN ('ACTIVE', 'ARCHIVED')),
    created_at_utc_ms    BIGINT NOT NULL,
    updated_at_utc_ms    BIGINT NOT NULL
);

CREATE INDEX idx_rsi_ea_profile_symbol ON t_rsi_ea_profile (symbol, status);

CREATE TABLE t_rsi_feature_snapshot (
    id                      BIGSERIAL PRIMARY KEY,
    schema_version          VARCHAR(16) NOT NULL DEFAULT 'v1',
    run_mode                VARCHAR(16) NOT NULL
                            CHECK (run_mode IN ('LIVE', 'DEMO', 'BACKTEST')),
    dataset_role            VARCHAR(16) NOT NULL DEFAULT 'UNASSIGNED'
                            CHECK (dataset_role IN ('UNASSIGNED', 'TRAIN', 'VALID', 'LIVE_OBS')),
    source_ref_id           VARCHAR(64) NOT NULL,
    profile_id              VARCHAR(64) REFERENCES t_rsi_ea_profile (profile_id),
    signal_uid              VARCHAR(64) NOT NULL,
    deal_ticket             BIGINT NOT NULL DEFAULT 0,
    magic_number            BIGINT NOT NULL DEFAULT 0,
    symbol                  VARCHAR(24) NOT NULL,
    direction               VARCHAR(8) NOT NULL CHECK (direction IN ('BUY', 'SELL')),
    signal_action           VARCHAR(24) NOT NULL
                            CHECK (signal_action IN ('EXECUTED', 'FILTERED_BY_SLOT', 'BLOCKED_BY_RISK')),
    open_time_utc_ms        BIGINT NOT NULL,
    close_time_utc_ms       BIGINT,
    session_bucket          VARCHAR(24) NOT NULL,
    hour_utc                SMALLINT NOT NULL CHECK (hour_utc BETWEEN 0 AND 23),
    weekday_utc             SMALLINT NOT NULL CHECK (weekday_utc BETWEEN 1 AND 7),
    atr_m1_pips             DOUBLE PRECISION,
    atr_m5_pips             DOUBLE PRECISION,
    atr_pct_rank_60m        DOUBLE PRECISION CHECK (atr_pct_rank_60m IS NULL OR atr_pct_rank_60m BETWEEN 0 AND 1),
    move_5s_atr_ratio       DOUBLE PRECISION,
    move_30s_atr_ratio      DOUBLE PRECISION,
    spread_atr_ratio        DOUBLE PRECISION,
    spread_pips             DOUBLE PRECISION,
    dist_ema20_atr          DOUBLE PRECISION,
    tick_rate_zscore_30s    DOUBLE PRECISION,
    regime_state            VARCHAR(32) NOT NULL DEFAULT 'UNKNOWN',
    expected_slippage_pips  DOUBLE PRECISION,
    net_profit_usd          DOUBLE PRECISION,
    r_multiple              DOUBLE PRECISION,
    mfe_atr                 DOUBLE PRECISION,
    mae_atr                 DOUBLE PRECISION,
    hold_duration_sec       BIGINT CHECK (hold_duration_sec IS NULL OR hold_duration_sec >= 0),
    extra_features_json     JSONB NOT NULL DEFAULT '{}'::jsonb
                            CHECK (jsonb_typeof(extra_features_json) = 'object'),
    ingested_at_utc_ms      BIGINT NOT NULL,
    UNIQUE (run_mode, source_ref_id, signal_uid)
);

CREATE INDEX idx_rsi_snapshot_query
    ON t_rsi_feature_snapshot (symbol, run_mode, magic_number, open_time_utc_ms);
CREATE INDEX idx_rsi_snapshot_source
    ON t_rsi_feature_snapshot (source_ref_id, signal_action);
CREATE INDEX idx_rsi_snapshot_buckets
    ON t_rsi_feature_snapshot (symbol, run_mode, session_bucket, hour_utc);

CREATE TABLE t_rsi_diagnosis_report (
    diagnosis_id        VARCHAR(64) PRIMARY KEY,
    profile_id          VARCHAR(64) REFERENCES t_rsi_ea_profile (profile_id),
    symbol              VARCHAR(24) NOT NULL,
    query_filter_json   JSONB NOT NULL CHECK (jsonb_typeof(query_filter_json) = 'object'),
    input_stats_sha256  TEXT NOT NULL CHECK (input_stats_sha256 ~ '^[0-9a-f]{64}$'),
    sample_count        INTEGER NOT NULL CHECK (sample_count >= 0),
    provider            VARCHAR(32) NOT NULL,
    model               VARCHAR(64) NOT NULL,
    prompt_version      VARCHAR(32) NOT NULL,
    findings_json       JSONB NOT NULL CHECK (jsonb_typeof(findings_json) = 'object'),
    hypotheses_json     JSONB NOT NULL CHECK (jsonb_typeof(hypotheses_json) = 'array'),
    token_usage         INTEGER NOT NULL DEFAULT 0 CHECK (token_usage >= 0),
    latency_ms          BIGINT NOT NULL DEFAULT 0 CHECK (latency_ms >= 0),
    created_by          VARCHAR(64) NOT NULL,
    created_at_utc_ms   BIGINT NOT NULL
);

CREATE INDEX idx_rsi_diagnosis_lookup
    ON t_rsi_diagnosis_report (symbol, created_at_utc_ms DESC);

CREATE TABLE t_rsi_campaign (
    campaign_id              VARCHAR(64) PRIMARY KEY,
    campaign_name            VARCHAR(128) NOT NULL,
    profile_id               VARCHAR(64) NOT NULL REFERENCES t_rsi_ea_profile (profile_id),
    seed_diagnosis_id        VARCHAR(64) REFERENCES t_rsi_diagnosis_report (diagnosis_id),
    symbol                   VARCHAR(24) NOT NULL,
    evolution_level          VARCHAR(24) NOT NULL
                             CHECK (evolution_level IN ('L1_SET', 'L2_DSL', 'L3_SLOT_CODE')),
    dataset_role             VARCHAR(16) NOT NULL DEFAULT 'TRAIN_VALID'
                             CHECK (dataset_role IN ('TRAIN_VALID')),
    train_start_utc_ms       BIGINT NOT NULL,
    train_end_utc_ms         BIGINT NOT NULL,
    valid_start_utc_ms       BIGINT NOT NULL,
    valid_end_utc_ms         BIGINT NOT NULL,
    wfa_folds                INTEGER NOT NULL DEFAULT 4 CHECK (wfa_folds BETWEEN 1 AND 12),
    harness_policy_json      JSONB NOT NULL CHECK (jsonb_typeof(harness_policy_json) = 'object'),
    budget_config_json       JSONB NOT NULL CHECK (jsonb_typeof(budget_config_json) = 'object'),
    max_generations          INTEGER NOT NULL DEFAULT 20 CHECK (max_generations BETWEEN 1 AND 200),
    current_generation       INTEGER NOT NULL DEFAULT 0 CHECK (current_generation >= 0),
    total_trials_n           INTEGER NOT NULL DEFAULT 0 CHECK (total_trials_n >= 0),
    token_usage_total        BIGINT NOT NULL DEFAULT 0 CHECK (token_usage_total >= 0),
    best_trial_id            VARCHAR(64),
    best_fitness_score       DOUBLE PRECISION,
    status                   VARCHAR(24) NOT NULL DEFAULT 'CREATED'
                             CHECK (status IN ('CREATED', 'RUNNING', 'PAUSED', 'COMPLETED', 'EARLY_STOPPED', 'BUDGET_EXCEEDED', 'STOPPED', 'FAILED')),
    stop_reason              TEXT,
    created_by               VARCHAR(64) NOT NULL,
    created_at_utc_ms        BIGINT NOT NULL,
    updated_at_utc_ms        BIGINT NOT NULL,
    CHECK (train_end_utc_ms > train_start_utc_ms),
    CHECK (valid_start_utc_ms >= train_end_utc_ms),
    CHECK (valid_end_utc_ms > valid_start_utc_ms)
);

CREATE INDEX idx_rsi_campaign_status ON t_rsi_campaign (status, updated_at_utc_ms DESC);

CREATE TABLE t_rsi_trial (
    trial_id                 VARCHAR(64) PRIMARY KEY,
    campaign_id              VARCHAR(64) NOT NULL REFERENCES t_rsi_campaign (campaign_id),
    generation               INTEGER NOT NULL CHECK (generation >= 1),
    trial_seq_no             INTEGER NOT NULL CHECK (trial_seq_no >= 1),
    parent_trial_id          VARCHAR(64) REFERENCES t_rsi_trial (trial_id),
    hypothesis_json          JSONB NOT NULL CHECK (jsonb_typeof(hypothesis_json) = 'object'),
    mutation_type            VARCHAR(24) NOT NULL
                             CHECK (mutation_type IN ('L1_SET', 'L2_DSL', 'L3_SLOT_CODE')),
    mutation_diff_text       TEXT NOT NULL,
    artifact_sha256          TEXT NOT NULL CHECK (artifact_sha256 ~ '^[0-9a-f]{64}$'),
    artifact_rel_path        TEXT,
    guardrail_passed         BOOLEAN NOT NULL DEFAULT FALSE,
    guardrail_report_json    JSONB NOT NULL DEFAULT '{}'::jsonb
                             CHECK (jsonb_typeof(guardrail_report_json) = 'object'),
    critic_verdict           VARCHAR(16) NOT NULL DEFAULT 'PENDING'
                             CHECK (critic_verdict IN ('PENDING', 'APPROVED', 'REJECTED', 'SKIPPED')),
    critic_reason            TEXT,
    compile_passed           BOOLEAN,
    compile_retries          SMALLINT NOT NULL DEFAULT 0 CHECK (compile_retries >= 0),
    mt5_job_id               VARCHAR(64),
    is_metrics_json          JSONB,
    oos_metrics_json         JSONB,
    stress_metrics_json      JSONB,
    plateau_metrics_json     JSONB,
    gates_verdict_json       JSONB NOT NULL DEFAULT '{}'::jsonb
                             CHECK (jsonb_typeof(gates_verdict_json) = 'object'),
    fitness_score            DOUBLE PRECISION,
    deflated_penalty         DOUBLE PRECISION,
    final_verdict            VARCHAR(24) NOT NULL
                             CHECK (final_verdict IN ('PASSED', 'REJECTED_GUARDRAIL', 'REJECTED_CRITIC', 'FAILED_COMPILE', 'REJECTED_GATES', 'ERROR')),
    reject_code              VARCHAR(64),
    reject_detail            TEXT,
    llm_trace_sha256         TEXT CHECK (llm_trace_sha256 IS NULL OR llm_trace_sha256 ~ '^[0-9a-f]{64}$'),
    token_usage              INTEGER NOT NULL DEFAULT 0 CHECK (token_usage >= 0),
    duration_ms              BIGINT NOT NULL DEFAULT 0 CHECK (duration_ms >= 0),
    created_at_utc_ms        BIGINT NOT NULL,
    UNIQUE (campaign_id, trial_seq_no)
);

CREATE INDEX idx_rsi_trial_campaign_gen ON t_rsi_trial (campaign_id, generation, final_verdict);
CREATE INDEX idx_rsi_trial_fitness ON t_rsi_trial (campaign_id, fitness_score DESC NULLS LAST);

CREATE TABLE t_rsi_evolution_memory (
    memory_id          VARCHAR(64) PRIMARY KEY,
    campaign_id        VARCHAR(64) NOT NULL REFERENCES t_rsi_campaign (campaign_id),
    trial_id           VARCHAR(64) NOT NULL REFERENCES t_rsi_trial (trial_id),
    symbol             VARCHAR(24) NOT NULL,
    lesson_type        VARCHAR(24) NOT NULL
                       CHECK (lesson_type IN ('SUCCESS_PATTERN', 'OVERFIT_TRAP', 'FRICTION_FAILURE', 'LOW_SAMPLE', 'CODE_PITFALL')),
    factor_tags_json   JSONB NOT NULL CHECK (jsonb_typeof(factor_tags_json) = 'array'),
    summary_text       TEXT NOT NULL,
    actionable_rule    TEXT NOT NULL,
    confidence         DOUBLE PRECISION NOT NULL CHECK (confidence BETWEEN 0 AND 1),
    created_at_utc_ms  BIGINT NOT NULL
);

CREATE INDEX idx_rsi_memory_lookup ON t_rsi_evolution_memory (symbol, lesson_type, created_at_utc_ms DESC);
CREATE INDEX idx_rsi_memory_tags_gin ON t_rsi_evolution_memory USING GIN (factor_tags_json);

CREATE TABLE t_rsi_candidate_promotion (
    promotion_id          VARCHAR(64) PRIMARY KEY,
    trial_id              VARCHAR(64) NOT NULL REFERENCES t_rsi_trial (trial_id),
    profile_id            VARCHAR(64) NOT NULL REFERENCES t_rsi_ea_profile (profile_id),
    symbol                VARCHAR(24) NOT NULL,
    stage                 VARCHAR(32) NOT NULL
                          CHECK (stage IN ('BACKTEST_PASS', 'OOS_REQUESTED', 'OOS_PASS', 'OOS_FAILED', 'DEMO_OBSERVE', 'APPROVED_EXPORT', 'RETIRED')),
    holdout_prereg_id     VARCHAR(64),
    holdout_pass          BOOLEAN,
    holdout_summary_json  JSONB,
    demo_account_id       VARCHAR(64),
    demo_start_utc_ms     BIGINT,
    demo_trades_count     INTEGER DEFAULT 0 CHECK (demo_trades_count >= 0),
    export_bundle_sha256  TEXT CHECK (export_bundle_sha256 IS NULL OR export_bundle_sha256 ~ '^[0-9a-f]{64}$'),
    reviewer_note         TEXT,
    approved_by           VARCHAR(64),
    approved_at_utc_ms    BIGINT,
    created_at_utc_ms     BIGINT NOT NULL,
    updated_at_utc_ms     BIGINT NOT NULL
);

CREATE INDEX idx_rsi_promotion_stage ON t_rsi_candidate_promotion (stage, updated_at_utc_ms DESC);
