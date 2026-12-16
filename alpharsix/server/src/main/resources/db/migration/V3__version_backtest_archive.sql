CREATE TABLE t_market_bar_series (
    series_id       TEXT PRIMARY KEY CHECK (series_id ~ '^[0-9a-f]{64}$'),
    source_id       VARCHAR(32),
    symbol          VARCHAR(24),
    input_sha256    TEXT CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    aggregation_sha TEXT CHECK (aggregation_sha ~ '^[0-9a-f]{64}$'),
    CHECK (series_id = repeat('0', 64) OR
           (source_id IS NOT NULL AND symbol IS NOT NULL AND
            input_sha256 IS NOT NULL AND aggregation_sha IS NOT NULL))
);

-- The original Bar rows have no recoverable input version in this database.
INSERT INTO t_market_bar_series (series_id) VALUES (repeat('0', 64));
ALTER TABLE t_market_bar ADD COLUMN series_id TEXT NOT NULL DEFAULT repeat('0', 64)
    REFERENCES t_market_bar_series (series_id);
ALTER TABLE t_market_bar ALTER COLUMN series_id DROP DEFAULT;
ALTER TABLE t_market_bar DROP CONSTRAINT t_market_bar_pkey,
    ADD PRIMARY KEY (source_id, symbol, timeframe, open_time_utc, series_id),
    ADD CONSTRAINT market_bar_values CHECK (
        close_time_utc > open_time_utc AND tick_count >= 0
        AND low_price > '-Infinity' AND high_price < 'Infinity'
        AND open_price BETWEEN low_price AND high_price
        AND close_price BETWEEN low_price AND high_price
    ) NOT VALID;
CREATE INDEX idx_market_bar_series_time ON t_market_bar (series_id, timeframe, open_time_utc);

ALTER TABLE t_engine_run ADD COLUMN archive_sha256 TEXT CHECK (archive_sha256 ~ '^[0-9a-f]{64}$');
CREATE TABLE t_run_input (
    run_id              VARCHAR(64) NOT NULL REFERENCES t_engine_run (run_id),
    symbol              VARCHAR(24) NOT NULL,
    series_id           TEXT NOT NULL REFERENCES t_market_bar_series (series_id),
    input_manifest      JSONB NOT NULL CHECK (jsonb_typeof(input_manifest) = 'object'),
    instrument_snapshot JSONB NOT NULL CHECK (jsonb_typeof(instrument_snapshot) = 'object'),
    PRIMARY KEY (run_id, symbol),
    CHECK (series_id <> repeat('0', 64))
);

ALTER TABLE t_alpharsix_segment ADD COLUMN seq_no BIGINT CHECK (seq_no > 0),
    ADD CONSTRAINT segment_sequence_required CHECK (seq_no IS NOT NULL) NOT VALID,
    ADD CONSTRAINT segment_run_fk FOREIGN KEY (run_id) REFERENCES t_engine_run (run_id) NOT VALID,
    ADD CONSTRAINT segment_values CHECK (
        end_utc_ms >= start_utc_ms AND duration_sec >= 0 AND bar_count >= 0
    ) NOT VALID;
CREATE UNIQUE INDEX uq_alpharsix_segment_seq
    ON t_alpharsix_segment (run_id, symbol, timeframe, seq_no) WHERE seq_no IS NOT NULL;
ALTER TABLE t_alpharsix_event ADD COLUMN seq_no BIGINT CHECK (seq_no > 0),
    ADD CONSTRAINT event_sequence_required CHECK (seq_no IS NOT NULL) NOT VALID,
    ADD CONSTRAINT event_run_fk FOREIGN KEY (run_id) REFERENCES t_engine_run (run_id) NOT VALID,
    ADD CONSTRAINT event_confidence CHECK (confidence BETWEEN 0 AND 1) NOT VALID;
CREATE UNIQUE INDEX uq_alpharsix_event_seq
    ON t_alpharsix_event (run_id, source_id, symbol, timeframe, seq_no) WHERE seq_no IS NOT NULL;

ALTER TABLE t_eval_metric ADD COLUMN sample_count INTEGER CHECK (sample_count >= 0),
    ADD COLUMN diagnostic_only BOOLEAN,
    ADD CONSTRAINT metric_run_fk FOREIGN KEY (run_id) REFERENCES t_engine_run (run_id) NOT VALID,
    ADD CONSTRAINT metric_split CHECK (split_type IN ('IS', 'OOS')) NOT VALID,
    ADD CONSTRAINT metric_p_value CHECK (delta_tc_p_value BETWEEN 0 AND 1) NOT VALID;

ALTER TABLE t_ai_assessment
    ADD CONSTRAINT assessment_run_fk FOREIGN KEY (run_id) REFERENCES t_engine_run (run_id) NOT VALID,
    ADD CONSTRAINT assessment_values CHECK (ai_confidence BETWEEN 0 AND 1 AND latency_ms >= 0) NOT VALID;
CREATE TABLE t_ai_response (
    input_hash      VARCHAR(64) NOT NULL REFERENCES t_ai_assessment (input_hash),
    response_sha256 TEXT NOT NULL CHECK (response_sha256 ~ '^[0-9a-f]{64}$'),
    response        JSONB NOT NULL CHECK (jsonb_typeof(response) = 'object'),
    PRIMARY KEY (input_hash, response_sha256)
);
CREATE TABLE t_ai_usage (
    run_id       VARCHAR(64) NOT NULL REFERENCES t_engine_run (run_id),
    symbol       VARCHAR(24) NOT NULL,
    seq_no       BIGINT NOT NULL CHECK (seq_no > 0),
    input_hash   VARCHAR(64) NOT NULL REFERENCES t_ai_assessment (input_hash),
    response_sha256 TEXT,
    timeframe    VARCHAR(12) NOT NULL,
    utc_ts       BIGINT NOT NULL,
    provider     VARCHAR(32) NOT NULL,
    model        VARCHAR(64) NOT NULL,
    latency_ms   BIGINT NOT NULL CHECK (latency_ms >= 0),
    from_cache   BOOLEAN NOT NULL,
    PRIMARY KEY (run_id, symbol, seq_no),
    FOREIGN KEY (input_hash, response_sha256) REFERENCES t_ai_response (input_hash, response_sha256)
);

INSERT INTO t_ai_usage (run_id, symbol, seq_no, input_hash, timeframe, utc_ts, provider, model, latency_ms, from_cache)
SELECT a.run_id, a.symbol, row_number() OVER (PARTITION BY a.run_id, a.symbol ORDER BY a.utc_ts, a.input_hash),
       a.input_hash, a.timeframe, a.utc_ts, a.provider, a.model, a.latency_ms, a.from_cache
FROM t_ai_assessment a JOIN t_engine_run r ON r.run_id = a.run_id
WHERE a.latency_ms >= 0;
