-- AlphaRsiX Flyway V13: α-Rsi Multi-Timeframe, Target EA Parameter Subset & AI Dual-Mode Research (Doc 25)
-- Strictly additive migration preserving V7-V12 historical schemas and append-only audit trails.

-- 1. EA Profile: supported timeframes & default timeframe metadata
ALTER TABLE t_rsi_ea_profile
    ADD COLUMN IF NOT EXISTS supported_timeframes_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS default_timeframe VARCHAR(16);

-- 2. Immutable Strategy Version: frozen supported timeframes & default timeframe snapshot
ALTER TABLE t_rsi_strategy_version
    ADD COLUMN IF NOT EXISTS supported_timeframes_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS default_timeframe VARCHAR(16);

-- 3. Evolution Campaign: per-timeframe isolation, L1 target EA parameter subset, AI research mode & prompt
ALTER TABLE t_rsi_campaign
    ADD COLUMN IF NOT EXISTS timeframe VARCHAR(16),
    ADD COLUMN IF NOT EXISTS target_param_keys_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS research_prompt TEXT,
    ADD COLUMN IF NOT EXISTS research_mode VARCHAR(16) NOT NULL DEFAULT 'AUTO';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'chk_rsi_campaign_research_mode'
    ) THEN
        ALTER TABLE t_rsi_campaign
            ADD CONSTRAINT chk_rsi_campaign_research_mode
            CHECK (research_mode IN ('AUTO', 'GUIDED'));
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_rsi_campaign_version_tf
    ON t_rsi_campaign (strategy_version_id, timeframe, updated_at_utc_ms DESC);

-- 4. AI Diagnosis Report: AUTO / GUIDED dual-mode trace, guided prompt & timeframe context
ALTER TABLE t_rsi_diagnosis_report
    ADD COLUMN IF NOT EXISTS research_mode VARCHAR(16) NOT NULL DEFAULT 'AUTO',
    ADD COLUMN IF NOT EXISTS user_prompt TEXT,
    ADD COLUMN IF NOT EXISTS timeframe VARCHAR(16);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'chk_rsi_diagnosis_research_mode'
    ) THEN
        ALTER TABLE t_rsi_diagnosis_report
            ADD CONSTRAINT chk_rsi_diagnosis_research_mode
            CHECK (research_mode IN ('AUTO', 'GUIDED'));
    END IF;
END $$;
