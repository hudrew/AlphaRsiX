CREATE TABLE t_news_source (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    kind TEXT NOT NULL,
    endpoint TEXT NOT NULL DEFAULT '',
    account TEXT NOT NULL DEFAULT '',
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    interval_seconds INTEGER NOT NULL CHECK (interval_seconds BETWEEN 60 AND 86400),
    include_keywords TEXT NOT NULL DEFAULT '',
    exclude_keywords TEXT NOT NULL DEFAULT '',
    daily_limit INTEGER NOT NULL DEFAULT 0 CHECK (daily_limit BETWEEN 0 AND 100000),
    monthly_limit INTEGER NOT NULL DEFAULT 0 CHECK (monthly_limit BETWEEN 0 AND 100000),
    retention_days INTEGER NOT NULL CHECK (retention_days BETWEEN 1 AND 30),
    authorization_ref TEXT NOT NULL DEFAULT '',
    credential_ref TEXT NOT NULL DEFAULT '',
    telegram_identity TEXT UNIQUE,
    version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
    authorized_since TIMESTAMPTZ NOT NULL DEFAULT now(),
    cursor_value TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'NOT_CHECKED',
    last_success_at TIMESTAMPTZ,
    last_attempt_at TIMESTAMPTZ,
    blocked_until TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_id TEXT,
    lease_until TIMESTAMPTZ,
    CHECK (kind IN ('FED_RSS','BLS_RSS','CN_NBS_RSS','RSS','X','TELEGRAM','POLYMARKET','KALSHI','JIN10','PAID','LINK','PREDICTION_LINK')),
    CHECK (kind NOT IN ('JIN10','PAID','LINK','PREDICTION_LINK') OR NOT enabled),
    CHECK (kind NOT IN ('X','TELEGRAM','POLYMARKET','KALSHI') OR retention_days = 1)
);
CREATE INDEX ix_news_source_due ON t_news_source (next_attempt_at) WHERE enabled;

CREATE TABLE t_news_item (
    source_id TEXT NOT NULL REFERENCES t_news_source(id) ON DELETE CASCADE,
    external_key TEXT NOT NULL,
    url_key TEXT NOT NULL,
    title TEXT NOT NULL,
    original_url TEXT NOT NULL,
    published_at TIMESTAMPTZ,
    received_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    category TEXT NOT NULL,
    language TEXT NOT NULL,
    market_up DOUBLE PRECISION CHECK (market_up BETWEEN 0 AND 1),
    market_down DOUBLE PRECISION CHECK (market_down BETWEEN 0 AND 1),
    market_deadline TIMESTAMPTZ,
    market_updated_at TIMESTAMPTZ,
    market_state TEXT CHECK (market_state IN ('OPEN','CLOSED','STALE','UNKNOWN')),
    market_label_a TEXT,
    market_label_b TEXT,
    market_quote_type TEXT,
    CHECK (market_state IS NULL OR
        (market_label_a='Up' AND market_label_b='Down' AND market_quote_type='OUTCOME_PRICE')
        OR (market_label_a='Yes' AND market_label_b='No' AND market_quote_type='BID_ASK_MIDPOINT')),
    PRIMARY KEY (source_id, external_key),
    UNIQUE (source_id, url_key)
);
CREATE INDEX ix_news_item_recency ON t_news_item ((COALESCE(published_at,received_at)) DESC);
CREATE INDEX ix_news_item_expiration ON t_news_item (expires_at);

-- Reservations are made and committed BEFORE provider calls, including failed calls and probes.
CREATE TABLE t_news_request_budget (
    identity TEXT PRIMARY KEY,
    usage_day DATE NOT NULL,
    day_count INTEGER NOT NULL CHECK (day_count >= 0),
    usage_month DATE NOT NULL,
    month_count INTEGER NOT NULL CHECK (month_count >= 0)
);

CREATE TABLE t_news_audit (
    audit_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    source_id TEXT NOT NULL,
    action TEXT NOT NULL,
    config_version BIGINT,
    outcome TEXT NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_news_audit_age ON t_news_audit (recorded_at);

INSERT INTO t_news_source
    (id, name, kind, endpoint, interval_seconds, retention_days, include_keywords)
VALUES
    ('fed', '美联储货币政策', 'FED_RSS', '', 180, 30, ''),
    ('bls', '美国劳工统计局·非农', 'BLS_RSS', '', 180, 30, ''),
    ('bls-cpi', '美国劳工统计局·CPI', 'BLS_RSS', 'https://www.bls.gov/feed/cpi.rss', 180, 30, ''),
    ('cn-nbs', '国家统计局·最新发布', 'CN_NBS_RSS', '', 180, 30, ''),
    ('cn-nbs-context', '国家统计局·数据解读', 'CN_NBS_RSS', 'https://www.stats.gov.cn/sj/sjjd/rss.xml', 300, 30, ''),
    ('cn-sge', '上海黄金交易所·公告', 'LINK', 'https://www.sge.com.cn/jjsnotice', 300, 30, ''),
    ('cn-pbc', '中国人民银行·新闻', 'LINK', 'https://www.pbc.gov.cn/goutongjiaoliu/113456/113469/index.html', 300, 30, ''),
    ('wgc', '世界黄金协会研究', 'LINK', 'https://www.gold.org/goldhub/research/investment-commentary', 300, 30, ''),
    ('jin10', '金十快讯', 'JIN10', 'https://flash.jin10.com/', 300, 30, ''),
    ('cme-fedwatch', 'CME FedWatch · 利率预期', 'PREDICTION_LINK', 'https://www.cmegroup.com/markets/interest-rates/cme-fedwatch-tool', 300, 30, ''),
    ('metaculus', 'Metaculus · 社区预测', 'PREDICTION_LINK', 'https://www.metaculus.com/questions/', 300, 30, ''),
    ('manifold', 'Manifold · 社区预测', 'PREDICTION_LINK', 'https://manifold.markets/', 300, 30, '');
