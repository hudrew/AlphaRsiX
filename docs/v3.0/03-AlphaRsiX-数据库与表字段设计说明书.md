# AlphaRsiX 数据库与表字段设计说明书

[AlphaRsiX 文档索引](README.md) · [07 数据准入与实验预登记](07-AlphaRsiX-数据准入与实验预登记.md) · [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md)

[产品需求规格说明书](01-AlphaRsiX-产品需求规格说明书.md) · [技术架构设计说明书](02-AlphaRsiX-技术架构设计说明书.md) · **数据库与表字段设计说明书** · [项目实施与验收方案](04-AlphaRsiX-项目实施与验收方案.md)

> v3.0 设计草案 · 2026-12-12（2026-12-20 同步现状） · 基础文档 3 / 4
>
> 当前实施依据为 [第一阶段 v2.2](../phase1-requirements-design.md) 与 [工程约束](../../AGENTS.md)。以下目标按阶段评审、实施和验收，提出的接口、表和性能预算均需以对应验收记录为准。
>
> **现状同步**：原隔离因子研究迁移目录（`server/src/main/resources/research/` V2～V10）已随旧因子研究链路于 `b645107` 移除。当前普通库迁移统一位于 `alpharsix/server/src/main/resources/db/migration/`（V2～V7），其中 V7（`V7__alpha_rsi_evolution.sql`）用于 α-Rsi 离线策略自进化，详见 [21 α-Rsi 数据库补充设计](21-AlphaRsiX-AlphaRsi数据库表与字段补充设计说明书.md)。

[现有八表](#ah-legacy) · [目标模型](#ah-target) · [公共规则](#ah-rules) · [文件契约](#ah-files) · [事务与锁](#ah-sql) · [迁移与恢复](#ah-migration)

[身份与权限](#ah-access) · [市场与日历](#ah-market) · [数据与血缘](#ah-dataset) · [配置与运行](#ah-results) · [研究与盲测](#ah-factors) · [任务与产物](#ah-tasks) · [事件与提醒](#ah-messages) · [AI](#ah-ai) · [MT5](#ah-mt5) · [审计发布](#ah-audit)

## 1. 存储决策与阅读方式

本文件第 2 节记录普通库 V1 八表基线和归档迁移，第 3 节保留 v3.0 目标模型参考，第 4 节定义大文件契约，第 5～6 节说明事务和迁移。当前已落地的普通库增量迁移位于 `alpharsix/server/src/main/resources/db/migration/`（V2～V7，其中 α-Rsi 表见 [21 补充设计](21-AlphaRsiX-AlphaRsi数据库表与字段补充设计说明书.md)）；原隔离研究迁移 `resources/research/` 已退场。

| 数据 | 权威存储 | 不可混淆的边界 |
|---|---|---|
| 现有品种、批次、Bar、状态、评估、日历、AI | [schema.sql](../../alpharsix/server/src/main/resources/db/schema.sql) 的 8 张表、配置和批次文件 | 旧库可选。查表为空不能推断没有历史文件 |
| 受管任务、权限、版本、清单、审核和汇总 | PostgreSQL 16 独立 ah schema | 业务元数据强约束，受管写只有应用服务一个入口 |
| 大规模 Tick、宽特征、标签、逐笔结算 | 只读原始档案及分区 Parquet，DuckDB 按分区查询 | 禁止逐 Tick 写关系库。数据库只存路径标识、摘要、时间范围与授权 |
| 现有本地配置及 MT5 开关 | YAML、历史目录与本机回执 | 受管配置切换前 YAML 仍是来源。历史授权不具备重新生效能力 |
| 展示缓存与消息 | Caffeine、可选 Redis、可选消息代理 | 均可重建。不得以缓存命中、消息确认或文件存在替代业务提交 |

<a id="ah-legacy"></a>

## 2. 现有八表逐字段字典

依据 [建表脚本](../../alpharsix/server/src/main/resources/db/schema.sql)、[JDBC 导出器](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/report/JdbcPersistenceExporter.java) 和 [Flyway 注册](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/framework/config/PostgresConfig.java)。这里列出脚本定义，未从运行库反向推断。空值栏“否”包括主键隐含的非空。破折号表示没有显式默认值。旧表间主要通过业务字段关联，脚本未声明外键。

### 2.1 t_instrument_spec · 品种规格

主键 `(symbol)`。仅 symbol 唯一，无法区分场所和有效期。导出器按 symbol 更新；旧值需从当时的配置归档找回。

| 字段 | PostgreSQL 类型 | 可空 | 默认 | 含义与单位 |
|---|---|---|---|---|
| `symbol` | VARCHAR(24) | 否 | — | 交易代码 |
| `asset_class` | VARCHAR(24) | 否 | — | 资产类别 |
| `profile` | VARCHAR(32) | 否 | — | 参数画像 |
| `base_currency` | VARCHAR(12) | 否 | — | 基础币种 |
| `quote_currency` | VARCHAR(12) | 否 | — | 计价币种 |
| `affected_news_currencies` | VARCHAR(64) | 否 | — | 受影响新闻币种清单 |
| `pip_size` | DOUBLE PRECISION | 否 | — | 业务点值尺度，价格单位 |
| `contract_size` | DOUBLE PRECISION | 否 | — | 每手合约单位数 |
| `quote_to_usd_fallback_rate` | DOUBLE PRECISION | 否 | — | 计价币转美元兜底率，不作历史报价 |
| `commission_per_lot_usd` | DOUBLE PRECISION | 否 | — | 每手美元佣金，单边或双边沿用原配置 |
| `max_absolute_spread_pips` | DOUBLE PRECISION | 否 | — | 绝对点差上限，pip |
| `default_slippage_normal_pips` | DOUBLE PRECISION | 否 | — | 常态滑点，pip |
| `default_slippage_stress_pips` | DOUBLE PRECISION | 否 | — | 压力滑点，pip |
| `updated_at_utc_ms` | BIGINT | 否 | — | 最近更新，UTC 毫秒 |

### 2.2 t_engine_run · 引擎批次

主键 `(run_id)`。相同 run_id 冲突跳过。导入时需比较配置内容与哈希，不凭批次名认定可复现。

| 字段 | PostgreSQL 类型 | 可空 | 默认 | 含义与单位 |
|---|---|---|---|---|
| `run_id` | VARCHAR(64) | 否 | — | 旧运行 ID |
| `mode` | VARCHAR(16) | 否 | — | 运行模式 |
| `engine_version` | VARCHAR(32) | 否 | — | 引擎版本 |
| `config_hash` | VARCHAR(64) | 否 | — | 配置摘要 |
| `config_json` | TEXT | 否 | — | 原配置文本，限制访问，导入先脱敏 |
| `created_at_utc_ms` | BIGINT | 否 | — | 创建时刻，UTC 毫秒 |

### 2.3 t_market_bar · K 线

主键 `(source_id, symbol, timeframe, open_time_utc)`。复合主键同时支持按来源、品种、周期、开盘时间范围扫描。未含修订版；旧导出器遇冲突跳过。

| 字段 | PostgreSQL 类型 | 可空 | 默认 | 含义与单位 |
|---|---|---|---|---|
| `source_id` | VARCHAR(32) | 否 | — | 来源 ID |
| `symbol` | VARCHAR(24) | 否 | — | 来源品种代码 |
| `timeframe` | VARCHAR(12) | 否 | — | 周期 |
| `open_time_utc` | BIGINT | 否 | — | 开盘，UTC 毫秒 |
| `close_time_utc` | BIGINT | 否 | — | 闭合边界，UTC 毫秒 |
| `open_price` | DOUBLE PRECISION | 否 | — | 开盘价 |
| `high_price` | DOUBLE PRECISION | 否 | — | 最高价 |
| `low_price` | DOUBLE PRECISION | 否 | — | 最低价 |
| `close_price` | DOUBLE PRECISION | 否 | — | 收盘价 |
| `tick_count` | BIGINT | 否 | — | 组成记录数，不等同交易所成交量 |
| `closed` | BOOLEAN | 否 | TRUE | 是否完成 |

### 2.4 t_alpharsix_segment · 行情区间

主键 `(id)`。idx_alpharsix_segment_lookup(run_id, symbol, timeframe, start_utc_ms)。起止是闭区间。自增键不能阻止重放重复行。

| 字段 | PostgreSQL 类型 | 可空 | 默认 | 含义与单位 |
|---|---|---|---|---|
| `id` | BIGSERIAL | 否 | 序列 | 代理行号 |
| `run_id` | VARCHAR(64) | 否 | — | 所属批次 |
| `symbol` | VARCHAR(24) | 否 | — | 品种代码 |
| `timeframe` | VARCHAR(12) | 否 | — | 周期 |
| `alpharsix` | VARCHAR(24) | 否 | — | 状态 |
| `direction` | VARCHAR(16) | 否 | — | 方向 |
| `start_utc_ms` | BIGINT | 否 | — | 区间起点，UTC 毫秒 |
| `end_utc_ms` | BIGINT | 否 | — | 区间终点，UTC 毫秒 |
| `duration_sec` | BIGINT | 否 | — | 持续秒数 |
| `bar_count` | INTEGER | 否 | — | 覆盖 Bar 数 |
| `entry_mid` | DOUBLE PRECISION | 否 | — | 起始中价 |
| `exit_mid` | DOUBLE PRECISION | 否 | — | 终止中价 |
| `mfe_atr` | DOUBLE PRECISION | 是 | — | 最大有利偏移，ATR 倍数 |
| `mae_atr` | DOUBLE PRECISION | 是 | — | 最大不利偏移，ATR 倍数 |

### 2.5 t_alpharsix_event · 状态变更

主键 `(id)`。idx_alpharsix_event_lookup(run_id, symbol, timeframe, utc_ts)。同毫秒可合法多事件，不按毫秒直接去重。

| 字段 | PostgreSQL 类型 | 可空 | 默认 | 含义与单位 |
|---|---|---|---|---|
| `id` | BIGSERIAL | 否 | 序列 | 代理行号 |
| `run_id` | VARCHAR(64) | 否 | — | 所属批次 |
| `source_id` | VARCHAR(32) | 否 | — | 来源 ID |
| `symbol` | VARCHAR(24) | 否 | — | 品种代码 |
| `timeframe` | VARCHAR(12) | 否 | — | 周期 |
| `utc_ts` | BIGINT | 否 | — | 触发时刻，UTC 毫秒 |
| `previous_alpharsix` | VARCHAR(24) | 否 | — | 前一状态 |
| `new_alpharsix` | VARCHAR(24) | 否 | — | 后一状态 |
| `direction` | VARCHAR(16) | 否 | — | 方向 |
| `strategy_bias` | VARCHAR(24) | 否 | — | 策略偏向标签 |
| `halt_action` | VARCHAR(24) | 否 | — | 暂停动作标签 |
| `confidence` | DOUBLE PRECISION | 否 | — | 置信度 |
| `reason_code` | VARCHAR(64) | 否 | — | 原因码 |
| `feature_json` | TEXT | 是 | — | 特征快照文本 |

### 2.6 t_eval_metric · 评估摘要

主键 `(run_id, symbol, timeframe, split_type)`。按批次、品种、周期、分区唯一。现有 JDBC 导出取 OOS 结果和固定视界量化探针。原 gate_passed 不能替代独立研究判断。

| 字段 | PostgreSQL 类型 | 可空 | 默认 | 含义与单位 |
|---|---|---|---|---|
| `run_id` | VARCHAR(64) | 否 | — | 所属批次 |
| `symbol` | VARCHAR(24) | 否 | — | 品种代码 |
| `timeframe` | VARCHAR(12) | 否 | — | 周期 |
| `split_type` | VARCHAR(16) | 否 | — | 样本切分 |
| `trend_precision` | DOUBLE PRECISION | 是 | — | 趋势精确率 |
| `chop_precision` | DOUBLE PRECISION | 是 | — | 震荡精确率 |
| `trend_opp_false_rate` | DOUBLE PRECISION | 是 | — | 趋势反向误报率 |
| `chop_opp_false_rate` | DOUBLE PRECISION | 是 | — | 震荡反向误报率 |
| `delta_tc_atr` | DOUBLE PRECISION | 是 | — | 延续度差，ATR 倍数 |
| `delta_tc_p_value` | DOUBLE PRECISION | 是 | — | 延续度差 p 值 |
| `mean_lag` | DOUBLE PRECISION | 是 | — | 趋势平均滞后，按周期用秒或根 |
| `flip_rate` | DOUBLE PRECISION | 是 | — | 翻转率，按周期用每小时或每十根 |
| `net_expectancy_normal` | DOUBLE PRECISION | 是 | — | 常态净期望，美元 |
| `net_expectancy_stress` | DOUBLE PRECISION | 是 | — | 压力净期望，美元 |
| `gate_passed` | BOOLEAN | 否 | FALSE | 原评价门槛是否通过 |
| `metrics_json` | TEXT | 是 | — | 扩展指标文本，可能未导出 |

### 2.7 t_calendar_event · 财经日历

主键 `(event_id)`。idx_calendar_event_blackout(currency, blackout_start_utc_ms, blackout_end_utc_ms)。当前表无首次可见时间或修订链，不从终值回填历史。

| 字段 | PostgreSQL 类型 | 可空 | 默认 | 含义与单位 |
|---|---|---|---|---|
| `event_id` | VARCHAR(64) | 否 | — | 日历事件 ID |
| `currency` | VARCHAR(12) | 否 | — | 关联币种 |
| `country` | VARCHAR(32) | 是 | — | 国家或地区 |
| `importance` | VARCHAR(16) | 否 | — | 重要性 |
| `event_name` | VARCHAR(256) | 否 | — | 事件名称 |
| `event_utc_ms` | BIGINT | 否 | — | 事件时刻，UTC 毫秒 |
| `blackout_start_utc_ms` | BIGINT | 否 | — | 黑窗开始，UTC 毫秒 |
| `blackout_end_utc_ms` | BIGINT | 否 | — | 黑窗结束，UTC 毫秒 |
| `actual_val` | VARCHAR(64) | 是 | — | 实际值原文 |
| `forecast_val` | VARCHAR(64) | 是 | — | 预测值原文 |
| `previous_val` | VARCHAR(64) | 是 | — | 前值原文 |

### 2.8 t_ai_assessment · AI 判断

主键 `(input_hash)`。idx_ai_assessment_lookup(run_id, symbol, timeframe, utc_ts)。输入摘要作主键，缓存复用可能只留下首次运行关系，缺失历史关联不可推断。

| 字段 | PostgreSQL 类型 | 可空 | 默认 | 含义与单位 |
|---|---|---|---|---|
| `input_hash` | VARCHAR(64) | 否 | — | 输入摘要 |
| `run_id` | VARCHAR(64) | 否 | — | 首次关联批次 |
| `symbol` | VARCHAR(24) | 否 | — | 品种代码 |
| `timeframe` | VARCHAR(12) | 否 | — | 周期 |
| `utc_ts` | BIGINT | 否 | — | 判断时刻，UTC 毫秒 |
| `provider` | VARCHAR(32) | 否 | — | 模型供应方 |
| `model` | VARCHAR(64) | 否 | — | 模型标识 |
| `ai_alpharsix` | VARCHAR(24) | 否 | — | 建议状态 |
| `ai_direction` | VARCHAR(16) | 否 | — | 建议方向 |
| `ai_confidence` | DOUBLE PRECISION | 否 | — | 置信度 |
| `agree_with_quant` | BOOLEAN | 否 | — | 是否认同量化状态 |
| `veto_recommended` | BOOLEAN | 否 | — | 是否建议否决 |
| `key_patterns_json` | TEXT | 是 | — | 形态清单文本 |
| `reasoning_summary` | TEXT | 是 | — | 中文研判摘要 |
| `latency_ms` | BIGINT | 否 | — | 耗时，毫秒 |
| `from_cache` | BOOLEAN | 否 | FALSE | 是否命中缓存 |

<a id="ah-target"></a>

<a id="phase1-archive"></a>

### 2.9 普通库归档增量

- [普通库 V3](../../alpharsix/server/src/main/resources/db/migration/V3__version_backtest_archive.sql) 新增 `t_market_bar_series`、`t_run_input`、`t_ai_response`、`t_ai_usage`。CSV 摘要覆盖实际读取的原始字节，预热与日历摘要覆盖归一化后交给回测的记录。合成行情以版本化生成器参数标识。输入清单含读取范围，完整品种规格随批次快照保存。`t_market_bar.series_id` 将报价与聚合版本纳入主键，全零值标识历史来源未核实的行。
- 新批次在单事务中提交。并发重试按 `run_id` 和输入清单摘要识别，已提交的相同批次直接复用。历史事件和区间序号保留空值。AI 历史使用只回填可关联到原批次的记录，新记录按输入和响应摘要保存实际响应。评估同时写入 IS 与 OOS，`sample_count` 统计有效标定样本，`metrics_json` 另存切片总量、单位、门槛及缺失原因。
- [普通库 V4](../../alpharsix/server/src/main/resources/db/migration/V4__encrypt_webhook_url.sql) 新增 `url_ciphertext`。控制面启动加载旧 Webhook 时在事务中校验加密结果并清空对应明文列。直接配置的 URL 需要已有的 `ALPHARSIX_CONFIG_SECRET_KEY` 或持久化的 `.notification-master.key`。使用 `url_env` 时只保存引用。升级前备份数据库及通知密钥，旧版程序读取加密后的 URL 需要恢复匹配的旧库快照。
- 应用归档前先运行普通库 Flyway。V3 会替换 K 线主键并建立按序列、周期、时间读取的索引，升级前安排停写窗口，并根据实际表规模演练备份和恢复。`NOT VALID` 约束先保护新写入。历史孤儿、缺失序号和非法值经原件核对及处理后，才可对相应约束执行 `VALIDATE CONSTRAINT`。

## 3. 目标模型

> **实现状态：目标模型。** 本节描述 v3.0 的 43 张目标表。普通库以 §2 的 V1 基线和普通库增量为准，受管研究的实际表与字段由隔离库 V2～V8 定义。

<a id="ah-rules"></a>

### 3.0 规则与关系

以下按十个业务域列出 43 张拟建表。文件演示阶段不依赖这些表。受管模式按实施工作包逐项启用，优先身份、数据、任务和研究记录，兼容模块在切换存储前继续沿用原入口。表头给出阶段、用途、唯一约束与索引。`U` 为唯一索引，`I` 为普通索引。二者在空间表中均默认前置 workspace_id，除非注明全局。字段表已展开公共列。默认值为空白横线时，由调用方显式提供必填值。JSONB 仅存受版本化 Schema 校验的变长参数或清单，禁止塞入逐 Tick 序列、任意可执行代码和明文密钥。

- 全局表主键为 id。除 workspace、principal 外，主键统一使用 (workspace_id, id)，workspace_id 外键指向 workspace.id。所有空间内引用使用同空间复合外键，禁止级联删除证据。actor_id、owner_id、worker_id、approved_by 等身份字段指向全局 principal.id，写入时再校验空间成员或机器绑定。弱引用类型与 ID 组合由应用在同事务内核验并记录快照。
- UUID 由服务端生成，数据库时钟写操作时间。TIMESTAMPTZ 以 UTC 输出，市场事件 BIGINT 为 Unix 毫秒。研究切分采用左闭右开区间，AlpharsixSegment 仍保留原闭区间。有效区间要验证起点早于终点。业务有效时间与信息首次可用时间分开保存。
- 所有摘要字段以小写十六进制 SHA-256 写入 CHAR(64)，校验合法格式。文件摘要基于原始字节，配置摘要基于有版本的规范化 UTF-8 JSON。禁止将哈希当作来源授权或匿名证明。金额、价格、费率、数量使用 NUMERIC(38,18)，按产品规格检查域和精度，禁止静默截断；统计 DOUBLE PRECISION 禁止非有限数，无定义时为空并给出原因。
- P0 启用单人或机器身份的最小子集。P1 开放团队权限及市场特定表，P2 增加模型记录。表属拟建逻辑，按功能分批迁移。状态使用文本配合 CHECK 和服务端状态机。所有可并发编辑记录提供修订号或受行锁保护。关联删除默认 RESTRICT。

```mermaid
erDiagram
    workspace ||--o{ membership : contains
    principal ||--o{ membership : joins
    venue ||--o{ instrument : lists
    instrument ||--o{ instrument_spec : versions
    data_source ||--o{ source_symbol : maps
    instrument ||--o{ source_symbol : resolves
    dataset ||--o{ dataset_version : freezes
    dataset_version ||--o{ data_partition : contains
    dataset_version ||--o{ experiment : supplies
    experiment ||--o{ experiment_factor : includes
    factor_version ||--o{ experiment_factor : selects
    experiment ||--o{ holdout_use : reserves
    experiment o|--o{ task : requests
    task ||--o{ task_attempt : retries
    task ||--o{ artifact : produces
    task ||--o| run : publishes
    run ||--o{ metric : reports
    run ||--o{ ai_usage : records
```

<a id="ah-access"></a>

### 3.1 身份、空间与授权

#### 3.1.1 ah.workspace · P0

空间边界。全局 U(code)。停用阻止新会话与任务，保留历史。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `code` | TEXT | 否 | — | 空间代码，统一小写 |
| `name` | TEXT | 否 | — | 显示名称 |
| `state` | TEXT | 否 | — | ACTIVE 或 DISABLED |
| `revision` | BIGINT | 否 | 1 | 乐观锁版本 |

#### 3.1.2 ah.principal · P0

人员和机器主体。全局 U(issuer,subject)。外部身份与本地服务账户分开。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `issuer` | TEXT | 否 | — | 身份来源 |
| `subject` | TEXT | 否 | — | 来源内稳定标识，不用显示名匹配 |
| `kind` | TEXT | 否 | — | USER、JAVA、PYTHON、VALIDATOR、BRIDGE、TESTER |
| `state` | TEXT | 否 | — | ACTIVE 或 REVOKED |
| `auth_epoch` | BIGINT | 否 | 1 | 撤销时增加，失效会话和订阅 |

#### 3.1.3 ah.membership · P0

空间内固定角色，团队管理在 P1 启用。U(principal_id,role_code)，全局 I(principal_id,workspace_id)。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `principal_id` | UUID | 否 | — | 主体 |
| `role_code` | TEXT | 否 | — | DATA_ADMIN、RESEARCHER、REVIEWER、OPS、RISK、VIEWER、AUDITOR 或机器角色 |
| `valid_until` | TIMESTAMPTZ | 是 | — | 到期时刻，空表示不限期 |
| `revoked_at` | TIMESTAMPTZ | 是 | — | 撤销时刻，恢复需新审计 |
| `revision` | BIGINT | 否 | 1 | 变更版本 |

#### 3.1.4 ah.resource_grant · P0

在角色上限内按资源收窄权限。U(membership_id,resource_kind,resource_id,action)。对受限资源无命中即拒绝。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `membership_id` | UUID | 否 | — | 成员角色 |
| `resource_kind` | TEXT | 否 | — | DATASET、ACCOUNT、QUEUE、REPORT、ARTIFACT |
| `resource_id` | UUID | 否 | — | 目标资源或受控队列 ID |
| `action` | TEXT | 否 | — | READ、RUN、APPROVE、CONTROL 或 CLAIM |
| `valid_until` | TIMESTAMPTZ | 是 | — | 限定有效期 |
| `revoked_at` | TIMESTAMPTZ | 是 | — | 撤权时间 |
| `actor_id` | UUID | 否 | — | 授权人 |

#### 3.1.5 ah.credential · P0

专用机器令牌。全局 U(public_id)。只保存高熵令牌的带密钥摘要，验证密钥库外托管。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `principal_id` | UUID | 否 | — | 机器主体 |
| `public_id` | TEXT | 否 | — | 公开检索前缀 |
| `verifier` | CHAR(64) | 否 | — | 令牌 HMAC-SHA256 |
| `key_version` | TEXT | 否 | — | 验证密钥版本 |
| `scope` | JSONB | 否 | — | API 白名单及绑定范围，不得超出主体权限 |
| `expires_at` | TIMESTAMPTZ | 否 | — | 失效时间 |
| `revoked_at` | TIMESTAMPTZ | 是 | — | 主动撤回时间 |

<a id="ah-market"></a>

### 3.2 市场、合约与规则

#### 3.2.1 ah.venue · P0

场所或券商环境。U(code)。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `code` | TEXT | 否 | — | 稳定场所代码，区分券商服务器 |
| `name` | TEXT | 否 | — | 展示名 |
| `timezone` | TEXT | 否 | — | IANA 时区名 |
| `market_kind` | TEXT | 否 | — | OTC、EXCHANGE 等 |

#### 3.2.2 ah.instrument · P0

固定金融工具身份。U(venue_id,asset_class,contract_code)。期货月份和现货分别建档。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `venue_id` | UUID | 否 | — | 场所 |
| `asset_class` | TEXT | 否 | — | FX、METAL、CRYPTO_SPOT、FUTURE、EQUITY、ETF、PERPETUAL 等 |
| `contract_code` | TEXT | 否 | — | 场所内稳定合约代码，含月份或必要的历史标识 |
| `base_asset` | TEXT | 否 | — | 基础资产或标的 |
| `quote_asset` | TEXT | 否 | — | 计价币 |
| `settle_asset` | TEXT | 否 | — | 结算币 |
| `expiry_ms` | BIGINT | 是 | — | 到期时间，无到期日为空 |
| `listed_ms` | BIGINT | 是 | — | 上市时间 |
| `delisted_ms` | BIGINT | 是 | — | 最后有效边界 |

#### 3.2.3 ah.rule_version · P0

会话、费用、滑点、保证金、复权、换月、汇率和结算规则各自版本化。U(kind,code,version_no)。同一版本冻结后不得修改。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `kind` | TEXT | 否 | — | 规则类别 |
| `code` | TEXT | 否 | — | 规则族 |
| `version_no` | INTEGER | 否 | — | 版本号，正数 |
| `known_ms` | BIGINT | 否 | — | 首次可见时间 |
| `valid_from_ms` | BIGINT | 否 | — | 生效时间 |
| `valid_to_ms` | BIGINT | 是 | — | 失效边界 |
| `source_ref` | TEXT | 否 | — | 来源及存档引用 |
| `body` | JSONB | 否 | — | 模型、单位、舍入顺序、参数、缺失策略及 Schema 版本 |
| `digest` | CHAR(64) | 否 | — | 规范化内容摘要 |

#### 3.2.4 ah.instrument_spec · P0

历史规格。U(instrument_id,version_no)，I(instrument_id,valid_from_ms)。同一冻结视图不得重叠。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `instrument_id` | UUID | 否 | — | 工具 |
| `version_no` | INTEGER | 否 | — | 规格版本 |
| `known_ms` | BIGINT | 否 | — | 发布或首次可见时刻 |
| `valid_from_ms` | BIGINT | 否 | — | 生效时间 |
| `valid_to_ms` | BIGINT | 是 | — | 失效边界 |
| `tick_size` | NUMERIC(38,18) | 否 | — | 最小价格增量，正数；分档时由规则补充 |
| `pip_size` | NUMERIC(38,18) | 否 | — | 业务尺度，正数 |
| `lot_step` | NUMERIC(38,18) | 否 | — | 最小数量步长，正数 |
| `multiplier` | NUMERIC(38,18) | 否 | — | 单位乘数，正数 |
| `profile` | TEXT | 否 | — | 参数画像 |
| `calendar_id` | UUID | 否 | — | 日历类 rule_version |
| `settlement_id` | UUID | 否 | — | 结算类 rule_version |
| `settings` | JSONB | 否 | — | 新闻币种、点差上限、画像覆盖、报价精度及相关规则 ID |
| `digest` | CHAR(64) | 否 | — | 规格总摘要 |

#### 3.2.5 ah.trading_session · P0

按有效日历版本展开的时段。U(calendar_id,trading_date,session_no)，I(calendar_id,open_ms)。同一日历下可交易区间不重叠。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `calendar_id` | UUID | 否 | — | 日历规则版本 |
| `trading_date` | DATE | 否 | — | 交易日，可能跨自然日 |
| `session_no` | INTEGER | 否 | — | 日内顺序 |
| `kind` | TEXT | 否 | — | CONTINUOUS、AUCTION、BREAK、HALT 或 CLOSED |
| `open_ms` | BIGINT | 否 | — | 时段起点 |
| `close_ms` | BIGINT | 否 | — | 时段终点 |
| `known_ms` | BIGINT | 否 | — | 时段信息可用时间 |
| `anchor_ms` | BIGINT | 否 | — | Bar 对齐原点 |
| `partial_policy` | TEXT | 否 | — | 保留短 Bar 或弃用并说明原因 |

#### 3.2.6 ah.market_event · P0

财经日历及修订。P1 增加公司行动、成分变化与换月，P2 增加资金费。U(source_id,event_key,revision_no)，I(instrument_id,effective_ms,known_ms)。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `source_id` | UUID | 否 | — | data_source |
| `event_key` | TEXT | 否 | — | 来源事件键 |
| `revision_no` | INTEGER | 否 | — | 修订号 |
| `instrument_id` | UUID | 是 | — | 特定标的，全局宏观事件可空 |
| `kind` | TEXT | 否 | — | 事件类别 |
| `effective_ms` | BIGINT | 否 | — | 事件实际发生或生效时间 |
| `known_ms` | BIGINT | 否 | — | 本修订首次可用时间 |
| `blackout_start_ms` | BIGINT | 是 | — | 黑窗起点，必须与终点成对 |
| `blackout_end_ms` | BIGINT | 是 | — | 黑窗结束 |
| `details` | JSONB | 否 | — | 事件名、币种、重要性、前值、预期、实际值及类型特有字段 |

<a id="ah-dataset"></a>

### 3.3 来源、数据版本与血缘

#### 3.3.1 ah.data_source · P0

数据源。U(code)。不保存密钥及含令牌 URL。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `code` | TEXT | 否 | — | 来源标识 |
| `name` | TEXT | 否 | — | 来源名称 |
| `capabilities` | JSONB | 否 | — | 报价、成交量、深度、时间精度、排序可靠性 |
| `timezone_policy` | TEXT | 否 | — | 券商时间转换策略及版本 |
| `license_ref` | TEXT | 否 | — | 使用许可及来源证明存档号 |
| `redistributable` | BOOLEAN | 否 | false | 是否允许随开源样例再分发 |

#### 3.3.2 ah.source_symbol · P0

来源代码与产品映射。U(source_id,symbol,valid_from_ms)，I(instrument_id,source_id)。写入时对同来源代码加锁并验证区间不重叠。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `source_id` | UUID | 否 | — | 数据源 |
| `symbol` | TEXT | 否 | — | 来源原始代码 |
| `instrument_id` | UUID | 否 | — | 实际标的 |
| `valid_from_ms` | BIGINT | 否 | — | 有效起点 |
| `valid_to_ms` | BIGINT | 是 | — | 有效终点 |
| `known_ms` | BIGINT | 否 | — | 映射首次可用时间 |

#### 3.3.3 ah.dataset · P0

逻辑数据集。U(code)，I(family_id)。家族标识跨修订和镜像保持不变。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `code` | TEXT | 否 | — | 数据集代码 |
| `family_id` | UUID | 否 | — | 规范数据家族，由来源链解析 |
| `owner_id` | UUID | 否 | — | 管理人 |
| `classification` | TEXT | 否 | — | PUBLIC、PRIVATE 或 RESTRICTED |

#### 3.3.4 ah.dataset_version · P0

冻结清单。U(dataset_id,manifest_hash)，I(dataset_id,created_at,id)。校验通过后仅允许撤销可用性。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `dataset_id` | UUID | 否 | — | 逻辑集 |
| `manifest_hash` | CHAR(64) | 否 | — | 覆盖文件、许可、映射、转换、日历、规格和质量报告 |
| `manifest_key` | TEXT | 否 | — | 只读清单对象键 |
| `provenance` | TEXT | 否 | — | RAW、RECONSTRUCTED、SYNTHETIC、UNKNOWN 或 MIXED |
| `schema_version` | TEXT | 否 | — | 文件契约版本 |
| `start_ms` | BIGINT | 否 | — | 起点 |
| `end_ms` | BIGINT | 否 | — | 终点 |
| `state` | TEXT | 否 | — | DRAFT、QUARANTINED、FROZEN、REVOKED |
| `frozen_at` | TIMESTAMPTZ | 是 | — | 冻结时刻 |
| `frozen_by` | UUID | 是 | — | 冻结主体 |

#### 3.3.5 ah.dataset_parent · P0

多输入血缘。U(child_id,parent_id,relation)。禁止自环和间接环，追溯全部原始输入。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `child_id` | UUID | 否 | — | 派生 dataset_version |
| `parent_id` | UUID | 否 | — | 来源 dataset_version |
| `relation` | TEXT | 否 | — | CONVERT、MERGE、REPAIR、FEATURE、LABEL 等 |
| `transform_hash` | CHAR(64) | 否 | — | 代码、规则与参数摘要 |

#### 3.3.6 ah.data_partition · P0

文件和授权最小单元。U(version_id,part_key)，I(version_id,instrument_id,kind,start_ms)。跨保护边界必须物理切开。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `version_id` | UUID | 否 | — | dataset_version |
| `part_key` | TEXT | 否 | — | 版本内稳定分区键 |
| `source_id` | UUID | 否 | — | 数据源 |
| `instrument_id` | UUID | 否 | — | 标的 |
| `spec_id` | UUID | 否 | — | 生效规格，换版拆分 |
| `kind` | TEXT | 否 | — | QUOTE、TRADE、BAR、FEATURE、LABEL、LEDGER 等 |
| `visibility` | TEXT | 否 | — | TRAIN、VALIDATION、HOLDOUT 或 PUBLIC_DEMO |
| `start_ms` | BIGINT | 否 | — | 覆盖起点 |
| `end_ms` | BIGINT | 否 | — | 覆盖终点 |
| `row_count` | BIGINT | 否 | — | 行数，非负 |
| `byte_count` | BIGINT | 否 | — | 字节数，非负 |
| `object_key` | TEXT | 否 | — | 受控相对对象键 |
| `sha256` | CHAR(64) | 否 | — | 文件字节摘要 |

#### 3.3.7 ah.quality_check · P0

质量检查。U(partition_id,rule_code,rule_version)，I(status,created_at)。坏行原文只留受限隔离区。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `partition_id` | UUID | 否 | — | 分区 |
| `rule_code` | TEXT | 否 | — | 重复、乱序、缺口、时区、双边价、许可等检查代码 |
| `rule_version` | TEXT | 否 | — | 检查实现版本 |
| `status` | TEXT | 否 | — | PASS、WARN、FAIL 或 UNKNOWN |
| `checked_rows` | BIGINT | 否 | — | 被检行数 |
| `affected_rows` | BIGINT | 否 | — | 受影响行数 |
| `detail` | JSONB | 否 | — | 阈值、统计、样本位置、隔离清单号及原因 |

<a id="ah-results"></a>

### 3.4 配置、运行与行情结果

#### 3.4.1 ah.config_version · P0

脱敏配置版本。U(kind,code,revision)，同一配置仅一个 ACTIVE 的部分唯一索引。回滚生成新修订。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `kind` | TEXT | 否 | — | ENGINE、INDICATOR、ALERT、AI、SCHEDULE 或 MT5 等 |
| `code` | TEXT | 否 | — | 配置名 |
| `revision` | BIGINT | 否 | — | 修订号 |
| `digest` | CHAR(64) | 否 | — | 脱敏正文及密钥引用版本的摘要 |
| `object_key` | TEXT | 否 | — | 加密存储的配置对象 |
| `state` | TEXT | 否 | — | DRAFT、ACTIVE、ARCHIVED |
| `parent_id` | UUID | 是 | — | 前一配置版本 |
| `actor_id` | UUID | 否 | — | 发布者 |

#### 3.4.2 ah.run · P0

可复现的一次已完成计算。U(task_id)，U(run_key)，I(dataset_version_id,created_at,id)。原批次号按来源限定。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `task_id` | UUID | 否 | — | 唯一关联成功任务 |
| `run_key` | TEXT | 否 | — | 新运行号或带来源前缀的旧 run_id |
| `dataset_version_id` | UUID | 否 | — | 冻结输入 |
| `config_id` | UUID | 否 | — | 主配置版本 |
| `config_hash` | CHAR(64) | 否 | — | 合并配置摘要 |
| `engine_version` | TEXT | 否 | — | Java 核心版本 |
| `code_manifest` | JSONB | 否 | — | Java、Python、契约、依赖锁、镜像和环境摘要 |
| `started_at` | TIMESTAMPTZ | 否 | — | 开始时间 |
| `ended_at` | TIMESTAMPTZ | 否 | — | 结束时间 |
| `result_hash` | CHAR(64) | 否 | — | 规范化结果哈希，剔除耗时及随机运行 ID |
| `evidence_level` | TEXT | 否 | — | DEMO、DIAGNOSTIC、VALIDATED、INVALID 等证据级别 |

#### 3.4.3 ah.alpharsix_result · P0

按需索引区间与切态，用于分页和归因。U(run_id,instrument_id,source_id,timeframe,kind,seq_no)，I(run_id,instrument_id,timeframe,start_ms,id)。逐 Tick 快照留在文件。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `run_id` | UUID | 否 | — | 运行 |
| `instrument_id` | UUID | 否 | — | 标的 |
| `source_id` | UUID | 否 | — | 来源 |
| `timeframe` | TEXT | 否 | — | 八周期之一 |
| `kind` | TEXT | 否 | — | EVENT 或 SEGMENT |
| `seq_no` | BIGINT | 否 | — | 确定性输出序号 |
| `start_ms` | BIGINT | 否 | — | 事件时间或区间起点 |
| `end_ms` | BIGINT | 是 | — | 区间闭合终点，事件为空 |
| `alpharsix` | TEXT | 否 | — | 当前状态 |
| `direction` | TEXT | 否 | — | 方向 |
| `payload` | JSONB | 否 | — | 事件含旧态、原因、置信度、偏向、HALT 动作和特征；区间含秒数、根数、中价、MFE 与 MAE |

#### 3.4.4 ah.metric · P0

评估与因子统计长表。U(run_id,dimension_hash,metric_code)，I(run_id,metric_code,split)。维度哈希须覆盖完整分组键。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `run_id` | UUID | 否 | — | 运行 |
| `metric_code` | TEXT | 否 | — | PRECISION、DELTA_TC、NET_EXPECTANCY、RANK_IC、B_MINUS_C 等 |
| `split` | TEXT | 否 | — | IS、VALIDATION、OOS |
| `dimensions` | JSONB | 否 | — | 标的、因子版本、周期、折、分组、视界、成本档、基线和结算方式 |
| `dimension_hash` | CHAR(64) | 否 | — | 含 split 的规范化维度摘要 |
| `unit` | TEXT | 否 | — | USD、ATR、RATIO、BPS、SECONDS、BARS 等 |
| `sample_count` | BIGINT | 否 | — | 有效样本数 |
| `estimate` | DOUBLE PRECISION | 是 | — | 点估计 |
| `ci_low` | DOUBLE PRECISION | 是 | — | 区间下界 |
| `ci_high` | DOUBLE PRECISION | 是 | — | 区间上界 |
| `p_value` | DOUBLE PRECISION | 是 | — | 原始 p 值 |
| `p_adjusted` | DOUBLE PRECISION | 是 | — | 校正 p 值 |
| `status` | TEXT | 否 | — | PASS、FAIL、INSUFFICIENT、INVALID 或 DESCRIPTIVE |
| `reason` | TEXT | 是 | — | 缺失或未通过原因 |
| `details` | JSONB | 否 | — | 分子分母、组样本量、有效块数、校正族及排除计数 |

<a id="ah-factors"></a>

### 3.5 因子、预登记与保留样本

#### 3.5.1 ah.factor_version · P0

因子代码与定义。U(factor_code,version_no)，I(state,factor_code)。旧版本保留。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `factor_code` | TEXT | 否 | — | 因子编号 |
| `version_no` | INTEGER | 否 | — | 正整数版本号 |
| `kind` | TEXT | 否 | — | CONTINUOUS、EVENT 或 VOLATILITY |
| `formula` | TEXT | 否 | — | 人可读公式 |
| `input_schema` | JSONB | 否 | — | 输入列、可见时点、频率和单位 |
| `params` | JSONB | 否 | — | 窗口、方向、预热、缺值与归一化规则 |
| `code_hash` | CHAR(64) | 否 | — | 源码和依赖摘要 |
| `state` | TEXT | 否 | — | DRAFT、FROZEN、SUSPENDED、ARCHIVED |
| `owner_id` | UUID | 否 | — | 研究员 |

#### 3.5.2 ah.experiment · P0

预登记规格。U(plan_hash)，I(owner_id,state,created_at)。冻结和揭盲后禁止原位编辑。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `code` | TEXT | 否 | — | ALPHA-001 等业务编号 |
| `owner_id` | UUID | 否 | — | 提议人 |
| `dataset_version_id` | UUID | 否 | — | 冻结输入 |
| `cost_rule_id` | UUID | 否 | — | 费用与滑点组合规则版本 |
| `benchmark` | JSONB | 否 | — | 基线、信号口径、标签、视界、可执行价格和延迟 |
| `split_spec` | JSONB | 否 | — | UTC 训练验证窗口、隔离带及标签截止条件 |
| `holdout_start_ms` | BIGINT | 否 | — | 最终保留区起点 |
| `holdout_end_ms` | BIGINT | 否 | — | 最终保留区终点 |
| `inference` | JSONB | 否 | — | 检验族、最小差异、覆盖率、块长、次数、功效及阈值 |
| `seed` | BIGINT | 否 | — | 随机种子 |
| `plan_hash` | CHAR(64) | 否 | — | 输入、因子集、代码、参数、规则、切分的整体摘要 |
| `state` | TEXT | 否 | — | DRAFT、FROZEN、APPROVED、REVEALED、ARCHIVED |
| `frozen_at` | TIMESTAMPTZ | 是 | — | 方案冻结时间 |

#### 3.5.3 ah.experiment_factor · P0

多因子关联。U(experiment_id,factor_version_id)，U(experiment_id,ordinal)。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `experiment_id` | UUID | 否 | — | 实验 |
| `factor_version_id` | UUID | 否 | — | 冻结版本 |
| `ordinal` | INTEGER | 否 | — | 输入列顺序 |
| `role` | TEXT | 否 | — | PRIMARY、CONTROL 或 EXPLORATORY |
| `transform` | JSONB | 否 | — | 仅训练集拟合的变换和符号策略 |

#### 3.5.4 ah.holdout_use · P0

当前家族和时间范围的审批与消耗。U(experiment_id,family_id)，全局 I(family_id,start_ms,end_ms)。跨空间通过受限登记服务防止重复揭盲。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `experiment_id` | UUID | 否 | — | 实验 |
| `family_id` | UUID | 否 | — | 原始数据家族，每个祖先家族分别登记 |
| `start_ms` | BIGINT | 否 | — | 保留区起点 |
| `end_ms` | BIGINT | 否 | — | 保留区终点 |
| `plan_hash` | CHAR(64) | 否 | — | 批准时的方案摘要 |
| `approved_by` | UUID | 否 | — | 验证员 |
| `approved_at` | TIMESTAMPTZ | 否 | — | 批准时刻 |
| `self_review` | BOOLEAN | 否 | false | 个人模式自审标记 |
| `task_id` | UUID | 是 | — | 唯一获准执行任务 |
| `consumed_at` | TIMESTAMPTZ | 是 | — | 授予首次读取能力前写入，之后不可清空 |
| `state` | TEXT | 否 | — | RESERVED、CONSUMED、RELEASED，仅未读可释放 |

#### 3.5.5 ah.model_version · P2

冻结模型。U(code,version_no)。仅存研究模型，与运行授权无关联。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `code` | TEXT | 否 | — | 模型名称 |
| `version_no` | INTEGER | 否 | — | 版本 |
| `experiment_id` | UUID | 否 | — | 训练方案 |
| `artifact_id` | UUID | 否 | — | 只读模型文件 |
| `input_schema` | JSONB | 否 | — | 特征顺序、类型、归一化及缺失策略 |
| `runtime_hash` | CHAR(64) | 否 | — | 推理环境摘要 |
| `train_end_ms` | BIGINT | 否 | — | 训练标签最晚可用边界 |
| `status` | TEXT | 否 | — | CANDIDATE、REVIEWED、RETIRED |

#### 3.5.6 受控自进化与自适应路由扩展 · P1/P2（设计提案，未建库）

个人研究阶段先采用 Lite 文件模式（`experiments/evolution/<campaign_id>/`）；进入受管平台期按 [09 受控自进化方案 §5](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) 增量新增四张 `ah.*` 规划表，均携带 `workspace_id` 与不可变审计字段：

| 规划表 | 阶段 | 核心职责与强约束 |
|---|---|---|
| `ah.evolution_campaign` | P1/P2 | 离线进化战役配置与预算上限；仅允许关联 `TRAIN/VALIDATION` 分区，严禁引用 `BLIND` 保留区 |
| `ah.evolution_trial` | P1/P2 | 不可擦除全量试错账本（含失败、泄露拦截、父代链路、多重检验调整 p 值与去相关指标），用于惩罚选择偏差 |
| `ah.factor_decay_monitor` | P2 | 滚动样本外 IC/净期望衰减监控记录，仅输出 `HEALTHY / WARN / RETIRE_SUGGESTED` 告警，无权直接改参 |
| `ah.alpharsix_strategy_profile` | P1/P2 | 绑定 `mt5_account_id` 的版本化分状态多 Magic 槽位路由表，变更与回滚须人工确认并记录审批人 |

<a id="ah-tasks"></a>

### 3.6 执行队列与产物

#### 3.6.1 ah.queue · P0

逻辑队列。U(code)。跨实例领用先锁队列行检查计数，按固定次序取得其他锁。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `code` | TEXT | 否 | — | 队列代码 |
| `worker_kind` | TEXT | 否 | — | JAVA、PYTHON、VALIDATOR 或 TESTER |
| `max_running` | INTEGER | 否 | — | 并行上限，正数 |
| `enabled` | BOOLEAN | 否 | true | 是否允许领取 |

#### 3.6.2 ah.task · P0

持久任务。U(kind,input_hash,rerun_no)。QUEUED 部分 I(queue_id,ready_at,priority DESC,id)，RUNNING 和 CANCELLING 部分 I(lease_until)，I(created_at,id)。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `queue_id` | UUID | 否 | — | 队列 |
| `owner_id` | UUID | 否 | — | 发起主体 |
| `experiment_id` | UUID | 是 | — | 研究任务必填 |
| `parent_id` | UUID | 是 | — | 上次任务或父任务 |
| `kind` | TEXT | 否 | — | 任务种类 |
| `input_hash` | CHAR(64) | 否 | — | 规范化输入含阶段、身份可见范围、环境与冻结版本 |
| `input_ref` | JSONB | 否 | — | 输入清单 ID、阶段、规范参数及资源预算 |
| `rerun_no` | INTEGER | 否 | 0 | 主动复跑号，非负 |
| `priority` | INTEGER | 否 | 0 | 同一就绪时间的优先级 |
| `state` | TEXT | 否 | QUEUED | 见架构 §5 状态图 |
| `ready_at` | TIMESTAMPTZ | 否 | now() | 可领取时间 |
| `worker_id` | UUID | 是 | — | 当前执行主体 |
| `lease_epoch` | BIGINT | 否 | 0 | 领取序号，单调增长 |
| `lease_until` | TIMESTAMPTZ | 是 | — | 到期时刻，非运行态释放 |
| `max_attempts` | INTEGER | 否 | 3 | 总尝试预算，有副作用任务设为 1 |
| `progress` | DOUBLE PRECISION | 否 | 0 | 进度比例，范围 0 到 1 |
| `result_manifest_id` | UUID | 是 | — | 成功时指向同任务的 artifact |
| `error_code` | TEXT | 是 | — | 最近错误 |
| `finished_at` | TIMESTAMPTZ | 是 | — | 终态时间 |
| `revision` | BIGINT | 否 | 1 | 状态版本 |

#### 3.6.3 ah.task_attempt · P0

每次领取一行。U(task_id,lease_epoch)，I(worker_id,started_at)。与任务领取同事务新增。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `task_id` | UUID | 否 | — | 逻辑任务 |
| `lease_epoch` | BIGINT | 否 | — | 此次唯一租约号 |
| `worker_id` | UUID | 否 | — | 执行主体 |
| `started_at` | TIMESTAMPTZ | 否 | — | 领取时刻 |
| `last_beat_at` | TIMESTAMPTZ | 否 | — | 最近续租 |
| `ended_at` | TIMESTAMPTZ | 是 | — | 结束时刻 |
| `status` | TEXT | 否 | — | RUNNING、EXPIRED、FAILED、SUCCEEDED、CANCELLED、UNKNOWN |
| `error_code` | TEXT | 是 | — | 脱敏错误码 |
| `trace_id` | TEXT | 否 | — | 追踪 ID |
| `stats` | JSONB | 否 | — | 行数、执行区间、资源消耗及诊断摘要 |

#### 3.6.4 ah.artifact · P0

成功产物与导入原件。U(task_id,logical_key)，U(task_id,id)，I(sha256)。登记前文件必须已校验并不可修改。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `task_id` | UUID | 否 | — | 任务，导入也有独立任务 |
| `lease_epoch` | BIGINT | 否 | — | 生产尝试，与 task_id 联合引用 attempt |
| `logical_key` | TEXT | 否 | — | 同任务逻辑角色和相对分片名 |
| `kind` | TEXT | 否 | — | MANIFEST、REPORT、PARQUET、MT5_ORIGINAL、MODEL、LOG 等 |
| `original_name` | TEXT | 是 | — | 原始文件名，仅显示 |
| `object_key` | TEXT | 否 | — | 不可变存储键 |
| `sha256` | CHAR(64) | 否 | — | 原始文件摘要 |
| `byte_count` | BIGINT | 否 | — | 非负字节数 |
| `visibility` | TEXT | 否 | — | SUMMARY、RESEARCH、SEALED、ACCOUNT 或 AUDIT |
| `retention_until` | TIMESTAMPTZ | 是 | — | 最短保留期，法定保全和被引用对象不得提前清除 |

#### 3.6.5 ah.idempotency_record · P0

提交映射。U(actor_id,operation,request_key)，I(expires_at)。保留窗短于业务证据寿命时仍靠业务键去重。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `actor_id` | UUID | 否 | — | 请求主体 |
| `operation` | TEXT | 否 | — | 方法与资源范围 |
| `request_key` | TEXT | 否 | — | 客户端键，限制长度 |
| `request_hash` | CHAR(64) | 否 | — | 请求内容摘要 |
| `resource_kind` | TEXT | 否 | — | 返回的对象类别 |
| `resource_id` | UUID | 否 | — | 已提交目标 |
| `http_status` | INTEGER | 否 | — | 首次响应状态 |
| `expires_at` | TIMESTAMPTZ | 否 | — | 清理截止时间 |

<a id="ah-messages"></a>

### 3.7 事件、提醒与消息

#### 3.7.1 ah.outbox · P0

需可靠投递的事件。U(aggregate_type,aggregate_id,seq_no)，I(state,next_at)。id 即 eventId。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `aggregate_type` | TEXT | 否 | — | 业务对象类型 |
| `aggregate_id` | UUID | 否 | — | 业务对象 |
| `seq_no` | BIGINT | 否 | — | 对象内顺序号 |
| `event_type` | TEXT | 否 | — | 事件种类 |
| `schema_version` | TEXT | 否 | — | 载荷版本 |
| `occurred_at` | TIMESTAMPTZ | 否 | — | 业务发生时间 |
| `payload` | JSONB | 否 | — | 经脱敏的最小快照或资源引用 |
| `trace_id` | TEXT | 否 | — | 追踪 ID |
| `state` | TEXT | 否 | — | PENDING、SENDING、SENT、DEAD 或 UNKNOWN |
| `attempts` | INTEGER | 否 | 0 | 已尝试次数 |
| `next_at` | TIMESTAMPTZ | 否 | now() | 下次可发时间 |
| `claim_token` | UUID | 是 | — | 每次领取生成新值，回写校验 |
| `claim_until` | TIMESTAMPTZ | 是 | — | 发布者租约截止 |
| `sent_at` | TIMESTAMPTZ | 是 | — | 确认时间 |

#### 3.7.2 ah.inbox · P0

幂等消费。U(consumer,event_id)。与消费业务写同事务，跨系统事件不建远程外键。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `consumer` | TEXT | 否 | — | 逻辑消费组 |
| `event_id` | UUID | 否 | — | 外部事件 ID |
| `payload_hash` | CHAR(64) | 否 | — | 同号异体拒收 |
| `outcome` | TEXT | 否 | — | APPLIED、STALE 或 REJECTED |
| `processed_at` | TIMESTAMPTZ | 否 | — | 处理时间 |

#### 3.7.3 ah.alert · P0

提醒生命周期。U(alert_key)，I(instrument_id,trigger_ms,id)。执行层 HALT 时不生成交易提醒。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `alert_key` | CHAR(64) | 否 | — | 来源、品种、周期、规则版本、方向和事件序号摘要 |
| `instrument_id` | UUID | 否 | — | 标的 |
| `rule_id` | UUID | 否 | — | 提醒规则配置版本 |
| `timeframe` | TEXT | 否 | — | 周期 |
| `trigger_ms` | BIGINT | 否 | — | 可见触发时间 |
| `expires_ms` | BIGINT | 是 | — | 有效截止 |
| `status` | TEXT | 否 | — | ACTIVE、ACKED、IGNORED、EXPIRED |
| `actor_id` | UUID | 是 | — | 处理人 |
| `handled_at` | TIMESTAMPTZ | 是 | — | 操作时刻 |
| `details` | JSONB | 否 | — | 脱敏触发证据 |

#### 3.7.4 ah.delivery · P0

渠道去重。U(channel_id,alert_id)，I(state,next_at)。发送前检查开关、静音和时效。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `alert_id` | UUID | 否 | — | 提醒 |
| `channel_id` | TEXT | 否 | — | 稳定渠道标识，不含密钥 |
| `event_id` | UUID | 否 | — | 对应 outbox |
| `state` | TEXT | 否 | — | PENDING、SENT、FAILED、SILENCED、EXPIRED 或 UNKNOWN |
| `attempts` | INTEGER | 否 | 0 | 尝试次数 |
| `next_at` | TIMESTAMPTZ | 是 | — | 下次重试 |
| `receipt` | TEXT | 是 | — | 脱敏外部回执 |
| `error_code` | TEXT | 是 | — | 失败码 |

<a id="ah-ai"></a>

### 3.8 AI 辅助与可追溯引用

#### 3.8.1 ah.ai_response · P0

确定性缓存。U(input_hash)。模板、工具、RAG 版本、模型和生成参数都参与键计算。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `input_hash` | CHAR(64) | 否 | — | 规范输入摘要 |
| `provider` | TEXT | 否 | — | 供应方 |
| `model` | TEXT | 否 | — | 模型及版本 |
| `template_hash` | CHAR(64) | 否 | — | 模板摘要 |
| `max_rag_label_ms` | BIGINT | 是 | — | 实证库最晚标签可见时刻 |
| `result` | JSONB | 否 | — | 状态、方向、置信度、否决建议、模式、中文理由及响应版本 |
| `output_hash` | CHAR(64) | 否 | — | 规范响应摘要 |

#### 3.8.2 ah.ai_usage · P0

每次实际使用都记录关联。U(run_id,instrument_id,timeframe,seq_no)，I(response_id)。不可反向改写量化状态。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `run_id` | UUID | 否 | — | 运行 |
| `instrument_id` | UUID | 否 | — | 标的 |
| `timeframe` | TEXT | 否 | — | 周期 |
| `seq_no` | BIGINT | 否 | — | 本次判断序号 |
| `event_ms` | BIGINT | 否 | — | 对应时刻 |
| `response_id` | UUID | 是 | — | 缓存结果，超时可空 |
| `latency_ms` | BIGINT | 否 | — | 非负延迟 |
| `from_cache` | BOOLEAN | 否 | false | 是否复用 |
| `outcome` | TEXT | 否 | — | AGREE、VETO、TIMEOUT、ERROR 或 BYPASS |
| `attribution` | TEXT | 是 | — | 事后真否决或误否决，评估端单独计算 |

<a id="ah-mt5"></a>

### 3.9 MT5 账户、控制与回测档案

#### 3.9.1 ah.mt5_account · P0

本机账户绑定。U(account_ref)，I(bridge_id)。真实账号不进入公开数据。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `account_ref` | CHAR(64) | 否 | — | 券商、服务器与账号的带密钥假名摘要 |
| `bridge_id` | UUID | 否 | — | 桥接主体 |
| `display_name` | TEXT | 否 | — | 掩码名称 |
| `environment` | TEXT | 否 | — | LOCAL_SIM、DEMO 或 LIVE_READONLY |
| `last_seen_at` | TIMESTAMPTZ | 是 | — | 最近可信心跳 |
| `snapshot` | JSONB | 否 | — | 脱敏净值、持仓只读汇总、账户币种与采样时刻，金额按十进制字符串 |
| `binding_state` | TEXT | 否 | — | BOUND、UNBOUND 或 REVOKED |

#### 3.9.2 ah.mt5_control_log · P0

只追加操作与回执历史。U(account_id,control_id,seq_no)，I(account_id,created_at,id)。禁止作为开仓许可读取。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `account_id` | UUID | 否 | — | 绑定账户 |
| `control_id` | TEXT | 否 | — | 协议控制号 |
| `seq_no` | BIGINT | 否 | — | 请求、裁决、回执、过期等事件序号 |
| `config_id` | UUID | 否 | — | 模式配置版本 |
| `actor_id` | UUID | 否 | — | 操作人或机器主体 |
| `event_type` | TEXT | 否 | — | REQUEST、DECISION、ACK、EXPIRE、REVOKE |
| `magic` | TEXT | 是 | — | 策略号规范十进制文本，全局为空 |
| `desired_mode` | TEXT | 是 | — | 期望模式 |
| `effective_mode` | TEXT | 是 | — | 护盾裁决 |
| `actual_state` | JSONB | 是 | — | 完整回执摘要和开关表 |
| `sync_state` | TEXT | 否 | — | SYNCED、SYNCING、OFFLINE 或 UNBOUND |
| `reason` | TEXT | 否 | — | 原因及命中护盾 |
| `expires_at` | TIMESTAMPTZ | 是 | — | 当时有效截止，仅供核对 |

#### 3.9.3 ah.mt5_backtest · P0

独立回测档案。U(task_id,report_hash)，I(created_at,id)。相同原件可在不同任务各保留一条归属。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `task_id` | UUID | 否 | — | 测试或手动导入任务 |
| `agent_id` | UUID | 是 | — | 测试代理，手动导入可空 |
| `instrument_id` | UUID | 是 | — | 可确认的实际工具，无法匹配标记未知 |
| `mode` | TEXT | 否 | — | SINGLE、FORWARD、OPTIMIZE 或 IMPORT |
| `ea_ref` | TEXT | 否 | — | 脱敏策略标识及版本 |
| `settings` | JSONB | 否 | — | 真实测试参数、时间范围、模型、时区和费用版本，不含凭据 |
| `report_artifact_id` | UUID | 否 | — | 同一任务原件 |
| `report_hash` | CHAR(64) | 否 | — | 原件 SHA-256 |
| `curve_artifact_id` | UUID | 是 | — | 已封存曲线 |
| `curve_status` | TEXT | 否 | — | LIVE、COMPLETE、UNAVAILABLE 或 PARTIAL |
| `metrics` | JSONB | 否 | — | 解析器版本、绩效和缺失原因 |

<a id="ah-audit"></a>

### 3.10 审计与发布

#### 3.10.1 ah.audit_event · P0

追加式审计。I(actor_id,created_at,id)，I(resource_kind,resource_key,created_at)。应用角色不可更新或删除。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `actor_id` | UUID | 是 | — | 未认证拒绝可空，系统事件使用机器身份 |
| `action` | TEXT | 否 | — | 操作类型 |
| `resource_kind` | TEXT | 否 | — | 目标类型 |
| `resource_key` | TEXT | 否 | — | 受保护对象的稳定引用 |
| `before_hash` | CHAR(64) | 是 | — | 变更前摘要 |
| `after_hash` | CHAR(64) | 是 | — | 变更后摘要 |
| `outcome` | TEXT | 否 | — | SUCCESS、DENIED、FAILED 或 UNKNOWN |
| `reason_code` | TEXT | 否 | — | 原因码 |
| `trace_id` | TEXT | 否 | — | 请求或任务关联 ID |
| `context` | JSONB | 否 | — | 脱敏来源、审批依据和变更范围 |

#### 3.10.2 ah.publication · P0

活跃批次或报告指针。U(scope_kind,scope_key)。以 revision 条件更新，回滚切换至既有完整版本并记审计。

| 字段 | 类型 | 可空 | 默认 | 含义与约束 |
|---|---|---|---|---|
| `workspace_id` | UUID | 否 | — | 工作空间 |
| `id` | UUID | 否 | — | 行标识 |
| `created_at` | TIMESTAMPTZ | 否 | now() | 入库时间 |
| `scope_kind` | TEXT | 否 | — | DASHBOARD、RESEARCH_REPORT 等 |
| `scope_key` | TEXT | 否 | — | 受权发布范围 |
| `run_id` | UUID | 否 | — | 成功且可见的运行 |
| `manifest_id` | UUID | 否 | — | 对应已验证清单 |
| `revision` | BIGINT | 否 | 1 | 发布修订号 |
| `actor_id` | UUID | 否 | — | 发布人 |
| `updated_at` | TIMESTAMPTZ | 否 | now() | 最近切换 |

<a id="ah-files"></a>

## 4. 研究文件契约

### 4.1 分区和类型

建议对象布局为 `{classification}/{dataset_version}/{kind}/{venue}/{instrument}/{trading_date}/part-{seq}.parquet`，使用不可猜测内部 ID。路径不能拼接用户输入。按时间和品种裁剪，单文件目标先测 128～512 MiB，小分区按月或周合并，禁止混合授权范围。manifest 记录物理文件、行数、分区边界、列类型、单位、空值政策、许可及哈希。DuckDB 仅打开获准的文件清单，不给通配扫描根目录的权限。

| 业务类型 | Parquet / Arrow | Java / Python | 要求 |
|---|---|---|---|
| 时间、序号 | INT64 | long / int64 | UTC 毫秒和稳定排序号分别保存，禁止本地无时区时间或浮点秒 |
| 价格、数量、金额 | DECIMAL(38,18) | BigDecimal / Decimal | 输入可表达性检查，交付 JSON 用十进制字符串 |
| 连续特征 | DOUBLE | double / float64 | 不提前格式化或四舍五入，缺失使用 null 和原因码 |
| 类别、枚举、ID | UTF8 | String / str | 代码表与版本随清单发布，UUID 采用规范文本 |
| 开关、序列标志 | BOOLEAN | boolean / bool | 未知和 false 分开 |

### 4.2 各文件的最小列

列名以英文逗号分隔。同一行的同类型列共享可空约定。特征、标签、结算和逐样本解释独立存放。所有市场文件均通过 manifest 绑定来源、类型、规格、时钟和代码版本。

| 文件 | 列 | 类型及可空 | 含义与键 |
|---|---|---|---|
| 原始报价与成交 | source_id, instrument_id, event_type | UTF8 必填 | 来源、真实合约、QUOTE 或 TRADE |
| 同上 | event_ms, available_ms, receive_ms, source_seq | INT64，receive_ms 可空 | 发生、可用、接收、源内顺序。唯一键含来源、工具、事件类型、事件时间和序号。推算可用时间要注明模型 |
| 同上 | bid, ask, last, trade_qty, bid_qty, ask_qty | DECIMAL 可空 | 按类型验证必需字段，缺双边报价不得作双边结算 |
| 同上 | quality_flags, time_basis | UTF8 必填 | 补值、重建、异常、时钟依据 |
| Bar | instrument_id, source_id, timeframe, session_id, volume_mode | UTF8 必填 | 与 open_ms 及版本组成主键，volume_mode 区分报价数与实际成交 |
| Bar | open_ms, close_ms, available_ms, tick_count | INT64 必填 | 边界、真实可见时间与报价数 |
| Bar | open, high, low, close, volume | DECIMAL，volume 可空 | 原价 OHLC 和成交量 |
| Bar | closed, partial | BOOLEAN 必填 | 是否确认、是否短 Bar |
| features | sample_id, instrument_id, timeframe, alpharsix, direction, feature_set | UTF8 必填 | 样本 ID 与快照类别，状态预览另存 |
| features | bar_close_ms, signal_available_ms, decision_seq, max_input_available_ms | INT64，MICRO 的 bar_close_ms 可空 | 全部上游信息可见时间不得大于信号实际可见时点 |
| features | execution_halt, warmup_ready | BOOLEAN 必填 | 执行层保护及预热条件 |
| features | atr, pos10, ema9, ema21, vwap, adx, factor_* | DOUBLE 可空 | 逐列注册单位、算法、缺失原因和时点，不允许目标、未来极值或未来收益 |
| labels | sample_id, horizon, method, label_version | UTF8 必填 | 联合唯一，固定视界与屏障分行 |
| labels | entry_ms, exit_ms, label_available_ms | INT64 可空 | 缺报价或未完成时为空并写原因，可用时点含退出和汇率延迟 |
| labels | forward_return, mfe_atr, mae_atr | DOUBLE 可空 | 方向收益及以 ATR 倍数表示的最大有利、最大不利偏移 |
| ledger | sample_id, horizon, method, scenario, cost_version, account_ccy | UTF8 必填 | 样本、视界、结算和成本档唯一，绑定目标币种 |
| ledger | entry_px, exit_px, qty, multiplier, fx_rate | DECIMAL 可空 | 未附加滑点的实际双边报价、数量、乘数和汇率，分腿汇率另附明细 |
| ledger | gross, slippage, commission, taxes, financing, net | DECIMAL 可空 | 账户币种。净额等于毛额依次扣除各项；融资支出可负。点差内含 |
| ledger | entry_notional, net_return | DECIMAL 可空 | 入场名义金额及扣费后收益率。ALPHA-001 有效样本必须提供，名义金额为正 |
| labels / ledger | status, reason_code | UTF8，原因在有效行可空 | 过期、缺价、跨休市、双触歧义、预热不足等 |
| mt5_curve | task_id, sample_seq, utc_ms, equity, balance, currency | UTF8、INT64、INT64、DECIMAL、DECIMAL、UTF8，均必填 | 任务与序号唯一，同号异体拒收。受账户授权限制 |
| evolution (P1/P2 Lite) | campaign.yaml, trials_log.jsonl, lessons_rag.jsonl, base_features / base_labels.parquet | UTF8 / JSONL / Parquet | 离线探索宽表与不可擦除试错账本，仅限训练与滚动验证区，详见 [09 §3、§5.1](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) |

sample_id 由**原始输入版本**、来源、工具、周期、判定时刻、判定序号及采样定义版本求摘要。标签器只消费已固定的样本 ID。分组前检查每种视界和口径最多一条关联记录，核对漏配数及多对多膨胀。特征任务不挂载标签。训练任务不挂载保留期文件。历史样本如无真实可见时间，用显式延迟假设，报告注明限制。

<a id="ah-sql"></a>

## 5. 写入、锁与读取

### 5.1 任务领取和提交

以下为 PostgreSQL 16 设计示例，使用命名绑定参数。运行在服务端一个 READ COMMITTED 短事务内。先锁指定 queue 行，核对 enabled、机器角色、授权、配额和已有运行数。不同队列可并行。以数据库时间为准；获取结果后在同一事务插入 task_attempt，写审计后提交，才允许开始计算。

```sql
WITH candidate AS (
    SELECT workspace_id, id
    FROM ah.task
    WHERE workspace_id = :wid AND queue_id = :qid
      AND state = 'QUEUED' AND ready_at <= statement_timestamp()
      AND lease_epoch < max_attempts
    ORDER BY ready_at, priority DESC, id
    FOR UPDATE SKIP LOCKED
    LIMIT 1
)
UPDATE ah.task AS t
SET state = 'RUNNING', worker_id = :worker,
    lease_epoch = t.lease_epoch + 1,
    lease_until = clock_timestamp() + interval '60 seconds',
    revision = t.revision + 1
FROM candidate AS c
WHERE (t.workspace_id, t.id) = (c.workspace_id, c.id)
RETURNING t.id, t.lease_epoch, t.lease_until, t.input_ref;
```

续租、进度写和发布均须匹配 `workspace_id + id + worker_id + lease_epoch`，并在取得行锁后验证 state 及 `lease_until > clock_timestamp()`。普通成功发布示意如下。清单校验和文件固化在事务外完成。短事务锁定任务后插入 artifact 和 run，再更新任务、尝试、发布指针、审计与 outbox。若任一步未满足条件，整体回滚。数据库外已固化文件等候孤儿清理。

```sql
UPDATE ah.task
SET state = 'SUCCEEDED', result_manifest_id = :manifest,
    progress = 1, finished_at = clock_timestamp(),
    worker_id = NULL, lease_until = NULL, revision = revision + 1
WHERE workspace_id = :wid AND id = :tid AND state = 'RUNNING'
  AND worker_id = :worker AND lease_epoch = :epoch
  AND lease_until > clock_timestamp()
RETURNING id, revision;
```

建立表后再添加 `task(workspace_id,id,result_manifest_id) → artifact(workspace_id,task_id,id)` 外键。创建时清单为空，完成时指向本任务产物。引用尝试使用 `artifact(workspace_id,task_id,lease_epoch) → task_attempt(workspace_id,task_id,lease_epoch)`。报告和发布指针同样校验运行、任务及文件归属。可选外键列为空时不强制存在关联行。

### 5.2 并发冲突与复核

| 场景 | 事务保证 |
|---|---|
| 同键提交 | 先生成候选任务 ID，在同事务争用幂等键并插入任务。唯一冲突用 ON CONFLICT DO NOTHING 后分语句回读，并比较摘要及当前访问权。若业务键已存在，映射指向原任务。失败回滚，不留空映射 |
| 复跑和定时 | 复跑锁原始请求行再分配编号；定时触发以计划版本、时点、输入摘要作业务依据。重试沿用原号 |
| 盲测预留 | 对全部祖先家族 ID 排序并加事务级 advisory lock，再查所有空间 RESERVED 或 CONSUMED 的区间重叠，条件为旧起点 < 新终点且旧终点 > 新起点。未冲突才写预留。只有专用服务有全局检查权，不向他人泄露记录 |
| 盲测读取 | 锁定所有关联预留，校验批准人、计划和任务。先提交 CONSUMED 与审计再颁发短期读取能力。只有相同任务和清单允许续跑。保留历史不可擦除；恢复后若账本不完整，禁止宣称独立盲测 |
| 批次与配置 | 仅更新匹配 revision 的记录，0 行即版本冲突。回滚新建修订，敏感授权重新确认。多个活动指针按稳定顺序锁定 |
| 日历与价格 | 输入时按标的和规则版本加锁校验区间，查询同时约束有效区间和 known_ms。迟到修订创建新版本 |
| 失败路径 | 限于无外部副作用的完整短事务，死锁或序列化失败可有限次退避重试。未知提交结果先查请求键。鉴权失败、数据冲突与验证错误不盲重试 |

读侧按空间和授权范围先过滤。列表按 `(created_at,id) < (:cursor_time,:cursor_id)` 倒序取 101 条，最多返回 100 条。按页批量读取关联项，不循环单查。用 EXPLAIN (ANALYZE, BUFFERS) 在脱敏副本验证主查询、锁等待和索引体积。外键删除路径视实测补索引。仅为高频查询构建 JSONB 表达式索引。避免按每条心跳更新大 JSON，合并快照，状态变更独立审计。

<a id="ah-migration"></a>

## 6. 初始容量、迁移与恢复

### 6.1 保留与容量

按“每日压缩后字节 × 保留天数 × 副本数 + staging 峰值 + 恢复临时空间”估算文件容量，另计数据库表、索引、WAL 和备份链。例：3000 万条记录若实测压缩后每条 48 字节，单份约 1.44 GB，双份约 2.88 GB，未含特征、索引与逐笔结算。上线前须用实际来源测压缩率，分别盘点热文件、冷文件和重建耗时。

| 对象 | 建议初始政策 | 删除保护 |
|---|---|---|
| staging、孤儿文件 | 任务结束 72 小时后扫描，先出清单再延时清理 | 活动租约、归档引用、恢复快照和未决审核均阻止删除 |
| 幂等记录与 inbox | 默认至少 30 天，且长于最大客户端重试及消息重放窗口 | 业务唯一键长期保留。消费者重放不能越过已清理边界 |
| 投递与运行日志 | 成功投递可在 30 天后冷归档，未决失败保留到对账结束 | outbox 被其他表引用时先迁移关联，敏感字段在写入前脱敏 |
| 原始档案和研究结果 | 冻结版本、揭盲账本、审批和发布证据按项目及数据许可保留 | 删除受限数据后保留允许留存的摘要并标记无法复现。禁止用新版本替代旧证据 |
| 账户与测试器原件 | 单独加密、按账户访问和保留策略归档 | 不进入演示包、公开镜像、监控标签或示例数据库 |

### 6.2 八表迁移对照

| 旧表 | 目标位置 | 必做核对 |
|---|---|---|
| t_instrument_spec | venue、instrument、instrument_spec、source_symbol | 依据来源补齐场所与版本。未知单位、旧配置缺失时仅保留旧值 |
| t_engine_run | config_version、task、task_attempt、run | 导入任务独立标记 IMPORT，保留 run_id、时间、配置哈希。无法找回原输入时标 UNKNOWN |
| t_market_bar | dataset_version、data_partition、Bar 文件 | 核对主键数、起止时间、OHLC、是否闭合及冲突。禁止推断成真实报价 |
| t_alpharsix_segment | alpharsix_result 的 SEGMENT | 保留闭区间、原 ID 与来源证据。来源未知时放隔离区，不自动关联 |
| t_alpharsix_event | alpharsix_result 的 EVENT | 保留毫秒内原始顺序和旧 ID。标出重复嫌疑，由原输出或复算确认，禁止直接去重 |
| t_eval_metric | metric 加原件归档 | 按非空度量展开，保存原单位、分区和 gate。空值及缺少的成本档不补零 |
| t_calendar_event | market_event | 保留事件与黑窗，缺历史发布时间只做展示，不参加历史可见性计算 |
| t_ai_assessment | ai_response、ai_usage | 保存原输入摘要及已证实关联，缓存复用缺失记录计入差异表 |

### 6.3 分批发布

1. **M0 盘点。** 检查数据库版本、Flyway 历史、脚本摘要、现有八表结构与行数、文件和配置归档。现有 V1__CoreSchema 读取 db/schema.sql，Compose 初始化也要检查。非空无版本库先比对结构，禁止靠自动 baseline 掩盖漂移。
2. **M1 扩展。** 保留 V1 和现有八表。建议 V2 起在独立 ah 下分批增加身份与审计、市场及数据、任务与运行、实验与账本。兼容模块表在各自迁入前建，P1/P2 随功能增量迁移。显式验证 Flyway 发现路径、事务边界、权限和空库升级。禁止旧脚本兼做新库重复建表入口。
3. **M2 回填。** 先做只读快照。为每个来源建立稳定映射文件，记录旧键、新键、批次、输入摘要和差异原因。按旧主键游标分批事务提交，检查点随成功批次落盘，可重入。未知值隔离，既有控制许可和运行中任务禁止恢复执行。
4. **M3 影子读取。** 每个业务域保持单一写入口。比较记录数、时间边界、状态分布、金额、样本哈希、文件下载和权限。目录与数据库之间通过清单对账。差异分类为语义变化、来源不明或缺陷，零未解释差异才进入切换。
5. **M4 切换。** 暂停写入、等待可终止任务结束、校验末次增量、保留回退点，分域打开新读写。旧表先只读。回退前冻结新写，导出增量变更和揭盲记录；旧版本无法表达的结果保持新库只读。禁止直接覆盖旧库或自动恢复历史开关。
6. **M5 演练。** 基准备份结合 WAL 恢复到指定时刻，按 manifest 重建文件引用。校验迁移版本、行数、哈希、最新可恢复时刻、失效租约和最小权限。恢复盲测消耗与敏感审计必须额外核对独立追加归档，无法证明完整则保持禁用。记录 RPO/RTO 后才允许恢复写入。
