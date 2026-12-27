# AlphaRsiX α-Rsi 数据库表与字段补充设计说明书

> 文档编号：`docs/v3.0/21-AlphaRsiX-AlphaRsi数据库表与字段补充设计说明书.md`\
> 目标数据库：PostgreSQL 16（Flyway 增量迁移：`alpharsix/server/src/main/resources/db/migration/V7__alpha_rsi_evolution.sql` ～ `V10__alpha_rsi_gene_inheritance.sql`）\
> 状态：**V7–V10 增量迁移脚本已落地代码库（隔离 PG 迁移集成与生产验收另行执行）** · 更新日期：2026-12-27\
> 遵守规范：[AGENTS.md §2.2 数据安全与迁移红线](../../AGENTS.md) · [03 数据库与表字段设计说明书](03-AlphaRsiX-数据库与表字段设计说明书.md) · 既有迁移 `V2`–`V6`

---

## 1. 设计原则与命名约定（与既有 `schema.sql` / `V3`–`V6` 完全对齐）

1. **命名规范**：
   - 表名统一使用小写下划线 + `t_rsi_` 前缀，与现有 `t_engine_run`、`t_eval_metric`、`t_ai_assessment` 风格一致且清晰隔离；
   - 时间戳统一采用 UTC 毫秒 `BIGINT`（`*_utc_ms`）；
   - 内容完整性哈希统一采用 `TEXT CHECK (... ~ '^[0-9a-f]{64}$')`（对齐 `V3__version_backtest_archive.sql`）；
   - 半结构化扩展字段统一采用 `JSONB NOT NULL CHECK (jsonb_typeof(...) = 'object')`（或显式允许 `NULL` 的可空扩展对象）。
2. **红线约束**：
   - **原始 Tick 严禁入库**：`t_rsi_feature_snapshot` 仅存**信号/订单级**特征快照（每笔信号 1 行，万级到十万级规模），绝不存毫秒级 Tick 流；
   - **盲测隔离**：`t_rsi_campaign` 的 `dataset_role` 字段通过数据库 `CHECK` 约束**物理禁止绑定 `HOLDOUT`**；
   - **试错账本不可擦除**：`t_rsi_trial` 为追加式审计账本，业务层禁止物理删除失败记录，确保累计试错次数 $N$ 真实可验；
   - **不重写历史迁移**：所有新增表与字段严格通过前向增量迁移 `V7` → `V8` → `V9` → `V10` 演进，不动 `schema.sql` 及 `V2`–`V6`。

---

## 2. 新增表清单总览（V7 基础 7 表 + V8 护栏 2 表 = 共 9 张核心表）

| 序号 | 表名 | 引入版本 | 核心用途 |
| :--- | :--- | :--- | :--- |
| 1 | `t_rsi_ea_profile` | V7（V8 扩展） | 受管 EA 基线登记：锁定 `Core/` 只读文件哈希、`Slots/` 白名单、参数范围与跨战役累计试错数 $N$ |
| 2 | `t_rsi_feature_snapshot` | V7（V8 扩展） | 实盘/模拟/回测同源的信号与成交级无量纲特征快照（含宏观事件距离与影子反事实列） |
| 3 | `t_rsi_diagnosis_report` | V7 | AI 只读归因诊断报告与结构化假设草案（记录 `input_hash` 可复现） |
| 4 | `t_rsi_campaign` | V7（V8/V9 扩展） | 受控自进化战役定义：时间边界、Purge/Embargo、进化层级、裁判门阈值、预算、状态与挂起作业追踪 |
| 5 | `t_rsi_trial` | V7（V9/V10 扩展） | 不可擦除试错账本：每代假设、变异 Diff、结构化变异参数、完整产物与插槽路径、四道闸门明细与 Fitness |
| 6 | `t_rsi_evolution_memory` | V7 | 结构化进化经验库：沉淀每代成功/失败教训，供下一代定向检索 |
| 7 | `t_rsi_candidate_promotion` | V7（V9 扩展） | 候选策略 6 阶段晋升与人工审批流审计表（含 HOLDOUT 槽位绑定与冻结导出清单） |
| 8 | `t_rsi_holdout_slot` | V8 | HOLDOUT 盲测分区一次性消耗锁（物理杜绝同族策略重复消耗同一盲测区间） |
| 9 | `t_rsi_drift_snapshot` | V8 | 模拟盘/实盘在线漂移雷达快照（PSI、CUSUM、实盘期望 R 与滑点超标比） |

---

## 3. 逐表字段定义与增量迁移演进（`V7`–`V10`）

### 3.1 `t_rsi_ea_profile`（受管 EA 基线与插槽契约表）

用于登记参与自进化的自有 `.mq5` EA，锁死只读底座哈希，防止 AI 越权修改执行与硬风控代码。

```sql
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
```

### 3.2 `t_rsi_feature_snapshot`（信号/成交级特征快照表 · Phase 1 核心）

记录实盘、模拟盘和 MT5 回测的每笔信号/平仓无量纲特征，支撑多维分桶热力图、BH-FDR 因子挖掘与滑点归因。

```sql
CREATE TABLE t_rsi_feature_snapshot (
    id                      BIGSERIAL PRIMARY KEY,
    schema_version          VARCHAR(16) NOT NULL DEFAULT 'v1',
    run_mode                VARCHAR(16) NOT NULL
                            CHECK (run_mode IN ('LIVE', 'DEMO', 'BACKTEST')),
    dataset_role            VARCHAR(16) NOT NULL DEFAULT 'UNASSIGNED'
                            CHECK (dataset_role IN ('UNASSIGNED', 'TRAIN', 'VALID', 'LIVE_OBS')),
    source_ref_id           VARCHAR(64) NOT NULL,      -- 实盘为 account_id，回测为 archive_id 或 trial_id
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
```

### 3.3 `t_rsi_diagnosis_report`（AI 只读归因诊断报告表 · Phase 1）

保存每次在归因实验室触发的 AI 诊断结论，绑定输入统计摘要哈希，支持历史回溯与直接转为进化战役起点。

```sql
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
```

### 3.4 `t_rsi_campaign`（受控自进化战役表 · Phase 2）

定义一次自进化运行的时间窗口（强制隔离 HOLDOUT）、允许进化层级、裁判门配置与熔断预算。

```sql
CREATE TABLE t_rsi_campaign (
    campaign_id              VARCHAR(64) PRIMARY KEY,
    campaign_name            VARCHAR(128) NOT NULL,
    profile_id               VARCHAR(64) NOT NULL REFERENCES t_rsi_ea_profile (profile_id),
    seed_diagnosis_id        VARCHAR(64) REFERENCES t_rsi_diagnosis_report (diagnosis_id),
    symbol                   VARCHAR(24) NOT NULL,
    evolution_level          VARCHAR(24) NOT NULL
                             CHECK (evolution_level IN ('L1_SET', 'L2_DSL', 'L3_SLOT_CODE')),
    dataset_role             VARCHAR(16) NOT NULL DEFAULT 'TRAIN_VALID'
                             CHECK (dataset_role IN ('TRAIN_VALID')), -- 物理禁止绑定 HOLDOUT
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
```

### 3.5 `t_rsi_trial`（不可擦除试错账本表 · Phase 2–3）

记录每一代、每一次尝试的完整血缘、假设单、变异产物哈希、静态审计结果、编译重试次数、回测指标与四道裁判门裁决。

```sql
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
    mt5_job_id               VARCHAR(64),              -- 关联现有 Mt5BacktestService 作业 ID
    is_metrics_json          JSONB,                    -- 样本内指标
    oos_metrics_json         JSONB,                    -- 滚动验证区 WFA OOS 指标
    stress_metrics_json      JSONB,                    -- 滑点/点差压力测试指标
    plateau_metrics_json     JSONB,                    -- ±10% 参数高原邻域指标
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
```

### 3.6 `t_rsi_evolution_memory`（进化经验记忆表 · Phase 3）

持久化每次试错提炼出的结构化教训（如“伦敦开盘前叠加高点差过滤导致样本量不足”），支持按品种、因子标签与失败类型检索，防止 Agent 重复踩坑。

```sql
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
```

### 3.7 `t_rsi_candidate_promotion`（候选策略人工晋升审批表 · Phase 2–4）

严格落实“AI 只产候选、人工签发上线”的安全红线，完整记录从回测通过、一次性盲测、模拟盘观察到人工签发导出或回退的每一步。

```sql
CREATE TABLE t_rsi_candidate_promotion (
    promotion_id          VARCHAR(64) PRIMARY KEY,
    trial_id              VARCHAR(64) NOT NULL REFERENCES t_rsi_trial (trial_id),
    profile_id            VARCHAR(64) NOT NULL REFERENCES t_rsi_ea_profile (profile_id),
    symbol                VARCHAR(24) NOT NULL,
    stage                 VARCHAR(32) NOT NULL
                          CHECK (stage IN ('BACKTEST_PASS', 'OOS_REQUESTED', 'OOS_PASS', 'OOS_FAILED', 'DEMO_OBSERVE', 'APPROVED_EXPORT', 'RETIRED')),
    holdout_prereg_id     VARCHAR(64),                 -- 关联 07 号文档实验预登记编号
    holdout_pass          BOOLEAN,                     -- 仅存盲测布尔/摘要，不存盲测明细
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
```

### 3.8 增量量化加固迁移（`V8__alpha_rsi_quant_hardening.sql`）

遵循 `AGENTS.md` §2.2“不重写历史迁移”红线，已有 `V7__alpha_rsi_evolution.sql` 保持只读不变，以下量化防过拟合与漂移监测字段/表已通过增量迁移 `V8__alpha_rsi_quant_hardening.sql` 引入：

1. **`t_rsi_ea_profile` 增量字段（跨战役多重检验计数）**：
   - `cumulative_trials_n INTEGER NOT NULL DEFAULT 0 CHECK (cumulative_trials_n >= 0)`：同一 EA 跨战役累计试错总数，供 Deflated Penalty 计算，防止跨战役归零刷奖。
2. **`t_rsi_feature_snapshot` 增量字段（宏观事件距离与反事实影子收益）**：
   - `mins_to_high_impact_event INTEGER`、`mins_since_high_impact_event INTEGER`（入库时关联财经日历自动补齐）；
   - `shadow_r_multiple DOUBLE PRECISION`、`shadow_mfe_atr DOUBLE PRECISION`、`shadow_mae_atr DOUBLE PRECISION`（针对 `FILTERED_BY_SLOT` 信号回填）。
3. **`t_rsi_campaign` 增量字段（Purge/Embargo 隔断、数据指纹与五态专项）**：
   - `embargo_sec INTEGER NOT NULL DEFAULT 3600 CHECK (embargo_sec >= 0)`，并升级时间边界约束为 `CHECK (valid_start_utc_ms >= train_end_utc_ms + embargo_sec * 1000)`；
   - `dataset_version_sha256 TEXT CHECK (dataset_version_sha256 IS NULL OR dataset_version_sha256 ~ '^[0-9a-f]{64}$')`；
   - `regime_filter VARCHAR(32)`（可选，指定分行情五态专项进化，如 `HIGH_VOL_TREND`）。
4. **新增表 `t_rsi_holdout_slot`（HOLDOUT 盲测分区一次性消耗锁）**：
   - 主键 `holdout_slot_id`，字段含 `symbol`、`window_start_utc_ms`、`window_end_utc_ms`、`dataset_sha256`、`status ('AVAILABLE' | 'CONSUMED')`、`consumed_by_promotion_id`（关联 `t_rsi_candidate_promotion`）、`consumed_at_utc_ms`，通过唯一约束物理杜绝同族策略重复消耗同一盲测区间。
5. **新增表 `t_rsi_drift_snapshot`（模拟盘/实盘在线漂移雷达）**：
   - 主键 `drift_id`，字段含 `promotion_id`、`account_id`、`run_mode ('DEMO' | 'LIVE')`、`window_trades`、`psi_score`、`cusum_stat`、`live_expectancy_r`、`oos_baseline_expectancy_r`、`slippage_overrun_ratio`、`drift_state ('HEALTHY' | 'WARN' | 'RETIRE_SUGGESTED')`、`evaluated_at_utc_ms`。

### 3.9 闭环加固增量迁移（`V9__alpha_rsi_closure_hardening.sql`）

对应 [22 全链路整改与闭环实施方案](22-AlphaRsiX-AlphaRsi全链路整改与闭环实施方案.md) Batch 2，全为前向可空增量与幂等唯一索引：

```sql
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
```

- **`idx_rsi_trial_mt5_job`**：按 `(campaign_id, mt5_job_id)` 保障 MT5 Worker 回调幂等，防止网络重试导致重复入账与累计试错次数 $N$ 重复递增。
- **`t_rsi_candidate_promotion.holdout_slot_id` / `export_manifest_json` / `idx_rsi_promotion_trial_unique`**：固化单次 HOLDOUT 槽位绑定、防篡改规范导出清单（签发即冻结），并防同一 Trial 重复建候选。
- **`t_rsi_campaign.active_mt5_job_id`**：追踪当前挂起回测作业 ID，支撑前端进度展示与防重入检查。

### 3.10 基因遗传与完整产物持久化迁移（`V10__alpha_rsi_gene_inheritance.sql`）

支撑自进化代际基因继承（下一代继承优胜父代 `.set` 或 `Slots/*.mqh` 产物）、Optuna TPE 历史参数引导搜索以及 HOLDOUT 盲测下发真实冠军产物：

```sql
ALTER TABLE t_rsi_trial
    ADD COLUMN IF NOT EXISTS mutated_params_json JSONB
        CHECK (mutated_params_json IS NULL OR jsonb_typeof(mutated_params_json) = 'object'),
    ADD COLUMN IF NOT EXISTS artifact_content TEXT,
    ADD COLUMN IF NOT EXISTS slot_rel_path VARCHAR(255);
```

- **`mutated_params_json`**：结构化变异参数/阈值字典，直接透传给 Python 侧 Optuna TPE 采样器与历史轨迹检索。
- **`artifact_content`**：完整变异 `.set` 文本或 `Slots/*.mqh` 源码，用于代际继承与一次性 HOLDOUT 冠军回测派发（避免盲测误跑基线 `.set`）。
- **`slot_rel_path`**：目标插槽相对路径（`L1_SET` 为空，`L2_DSL` 指向 `Slots/AlphaEntryFilter.mqh`，`L3_SLOT_CODE` 指向 `Slots/AlphaExitRule.mqh`）。

### 3.11 在途派发持久化迁移（`V11__alpha_rsi_pending_dispatch.sql`）

解决无人值守战役在 Java 控制面重启或滚动升级后，内存态在途任务元数据丢失导致 MT5 回执缺失假设单、变异源码与 LLM 追踪哈希的问题：

```sql
CREATE TABLE IF NOT EXISTS t_rsi_pending_dispatch (
    mt5_job_id           VARCHAR(64) PRIMARY KEY,
    campaign_id          VARCHAR(64) NOT NULL REFERENCES t_rsi_campaign (campaign_id) ON DELETE CASCADE,
    parent_trial_id      VARCHAR(64),
    hypothesis_json      JSONB NOT NULL DEFAULT '{}'::jsonb
                         CHECK (jsonb_typeof(hypothesis_json) = 'object'),
    mutation_diff_text   TEXT NOT NULL DEFAULT '',
    mutated_params_json  JSONB NOT NULL DEFAULT '{}'::jsonb
                         CHECK (jsonb_typeof(mutated_params_json) = 'object'),
    artifact_content     TEXT NOT NULL DEFAULT '',
    slot_rel_path        VARCHAR(255) NOT NULL DEFAULT '',
    llm_trace_sha256     TEXT,
    token_usage          INTEGER NOT NULL DEFAULT 0 CHECK (token_usage >= 0),
    created_at_utc_ms    BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rsi_pending_dispatch_campaign
    ON t_rsi_pending_dispatch (campaign_id, created_at_utc_ms DESC);
```

- 派发 MT5 回测作业时写入 `t_rsi_pending_dispatch`，接收回执消费并入账 `t_rsi_trial` 后原子移除；保证进程重启前后试验血缘与完整源码产物零丢失。

---

## 4. 索引、容量与演进考量

1. **容量评估**：单策略年均信号约 5,000～30,000 条，10 次战役 × 50 轮回测产生的快照在百万行级以内，PostgreSQL 16 普通 B-Tree + GIN 索引可轻松实现亚百毫秒聚合查询；若未来快照超千万行，可无痛按 `open_time_utc_ms` 做原生声明式按月分区（Declarative Partitioning）。
2. **与 `03` / `09` 号文档的演进衔接**：当前 `t_rsi_*` 表直接服务于 `public` Schema 下的单体数据库（与 `V2`–`V6` 保持完全一致）；未来若升级至 `03` 号文档规划的多租户 `ah.*` Schema，仅需增加 `workspace_id` 字段并建立视图映射即可平滑兼容。
3. **验证与回退**：
   - Flyway 升级前使用隔离 PG 测试库（如配置 `ALPHARSIX_PG_TEST_URL` 运行 `AlphaRsiStorePgIT`）验证 `V1..V11` 顺序迁移、跨表事务回滚及 HOLDOUT 并发 CAS 防双花；
   - `V7`–`V11` 均为前向增量（零破坏既有行情与 MT5 监控表），其中 `V9`–`V11` 仅新增可空列、独立新表与唯一索引，应用代码回退至上一版本时可保持向后兼容。
