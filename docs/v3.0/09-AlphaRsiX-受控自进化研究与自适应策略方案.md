# AlphaRsiX 受控自进化研究与自适应策略方案

[文档索引](README.md) · [01 产品需求 R19](01-AlphaRsiX-产品需求规格说明书.md) · [02 技术架构](02-AlphaRsiX-技术架构设计说明书.md) · [04 实施与验收 E06/AT19](04-AlphaRsiX-项目实施与验收方案.md) · [06 盈利因子研究方案](06-AlphaRsiX-盈利因子研究方案.md) · [10 XAUUSD 先行方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md) · [11 短线/超短线挖掘方案](11-AlphaRsiX-XAUUSD短线与超短线原生策略挖掘方案.md)

> **历史归档（2026-12-19 已退场）**：本提案中面向 `alpharsix-research/` 的早期离线因子自进化实现已于 `b645107` 移除。当前受控自进化工程化已由 `α-Rsi` 体系（`alpharsix-rsi-agent/` + `/alpha-rsi` 工作台）承接，详见 [18–21 α-Rsi 规格文档](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)。本文保留作早期方法论参考。
>
> 2026-12-14 · P1/P2 设计提案（历史参考）。当前唯一生效规格仍为 [第一阶段 v2.2](../phase1-requirements-design.md) 与 [工程约束](../../AGENTS.md)。本方案不代表已实施或已批准上线。

---

## 1. 定位、术语边界与安全红线

本方案将 **受控递归自进化（Recursive Self-Improvement, RSI）** 思想融入 AlphaRsiX，解决两个核心问题：
1. **研究侧（离线自进化）**：让盈利因子研究引擎能够在严格因果与真实成本约束下，自动提出因子/过滤假设、执行筛选与失败归因、沉淀经验并迭代升级候选因子库；
2. **策略侧（在线自适应）**：让下游策略能够依据行情引擎实时识别的五态结构与波动层级，自动切换预先通过样本外验证的策略槽位或参数档案，并在表现衰退时触发离线滚动再进化。

> **术语澄清**：名称与方案中的 `RSI` 指**受控递归自进化（Recursive Self-Improvement）**，不代表强制使用相对强弱指标（Relative Strength Index）策略，也不在 Phase 1 / P0 引入具体业务 EA 代码。

### 不可违背的 6 条红线
1. **严禁盘中实时自动拟合或热改实盘参数**：外汇与贵金属短期信噪比极低，在线拟合会快速过拟合噪声；所有进化、优化与再训练仅限离线训练/滚动验证区执行。
2. **严禁自动直推实盘与绕过人工审批**：自进化引擎仅产出“候选因子版本 / 候选 `.set` 参数档案 / 审计报告”，任何切换实盘配置、启用新策略槽位或调整风控门槛必须经过人工确认与版本发布。
3. **严禁远程下单、改单或解除 `HALT`**：在线策略自适应严格限定在本机 MT5 策略开关控制（`ON / PAUSE_NEW / OFF / AUTO_ALPHARSIX`）与只读盈亏监控边界内，任何自进化状态或 AI 判断均无权解除 `MICRO HALT` 硬熔断或突破单日亏损保护。
4. **严禁自进化接触保留区（Holdout / BLIND）**：进化循环只对训练区与滚动验证区可见，无保留区目录挂载、查询或审批权限；仅经人工复核经济学逻辑后的极少数冠军候选，才可按 [07 数据准入与实验预登记](07-AlphaRsiX-数据准入与实验预登记.md) 申请一次性独立盲测。
5. **保持引擎与指标核心纯洁性**：`alpharsix-engine` 与 `alpharsix-indicator` 严禁引入任何进化器、AI、数据库或策略参数反馈依赖，维持纯 Java 25 与微秒级热路径。
6. **必须以真实合规双边报价为前提**：禁止在合成演示数据上运行正式自进化寻优（避免 AI 逆向拟合合成器规则）；合成数据仅用于验证进化流程与反例护栏。

---

## 2. 双闭环总体架构

系统将自进化拆分为速度、权限和风控完全隔离的两条闭环：

```mermaid
flowchart LR
    subgraph Offline["闭环 A: 离线盈利因子自进化引擎 (仅限训练与滚动验证区)"]
        M["实验记忆库与试错账本 (RAG + trials_log)"] --> P["1. 提案与变异器 (AI Agent / 语义算子)"]
        P --> C["2. 因果与语法安检 (未来扰动自检)"]
        C -->|"泄露或违规"| M
        C -->|"通过"| E["3. 极速适应度评测 (宽表 + 预物化Tick成本)"]
        E --> R["4. 失败归因与反思 (滑点/品种/时段诊断)"]
        R -->|"沉淀教训"| M
        R -->|"极少数冠军候选"| G["人工复核 + Java双语复核 + 一次性盲测"]
    end

    subgraph Online["闭环 B: 在线行情自适应路由与衰退感知"]
        G -->|"人工签发版本"| S["分状态策略档案库 (按 Magic 槽位绑定)"]
        D["实时8周期行情快照 (MultiTimeframeSnapshot)"] --> RT["StrategyRouter / AUTO_ALPHARSIX 状态路由"]
        S --> RT
        RT -->|"仅开关控制 / HALT 强停"| MT["本机 MT5 Bridge (只控开关/只读盈亏)"]
        MT -->|"只读盈亏与样本外滚动 IC"| MON["衰退监控 (FactorDecayMonitor)"]
        MON -->|"连续衰减告警 (不自动改参)"| M
    end
```

### 2.1 闭环 A：离线盈利因子研究自进化引擎（RSI Research Loop）

| 阶段 | 核心机制 | 复用与扩展位置 |
|---|---|---|
| **1. 提案与变异** | 读取历史试错账本与失败归因知识库，由 `alpharsix-ai`（Spring AI Alibaba `StateGraph` + LangChain4j）或受限遗传规划，在**语义受限算子空间**内生成候选因子公式、事件过滤组合或条件门控（输出为标准 Python 因子插件）。 | `alpharsix/extensions` + `alpharsix-research` |
| **2. 因果与语法安检** | 沙箱静态检查（禁止未来窗口/I/O/网络/全局统计）+ **自动未来扰动自检（Causal Perturbation Check）**：随机选取 3 个时点 `T`，将 `t > T` 的全部特征列替换为极端异常值并重跑因子函数，断言 `t <= T` 的输出逐位一致，失败立即淘汰。 | `alpharsix-research` |
| **3. 极速适应度评测** | 基于冻结的基础特征宽表与预物化真实 Tick 出入价标签，按 [06 盈利因子研究方案](06-AlphaRsiX-盈利因子研究方案.md) 统一计算：常态与压力三档滑点净期望、双基线（简单动量 + 静态时段）对比、B 专属单持仓可执行曲线、四品种时间块 Bootstrap + Holm 校正、与现有已注册因子的最大相关性。 | `alpharsix-research` |
| **4. 归因反思与记忆沉淀** | 无论成功或失败，均追加写入不可改写的 `trials_log`；失败候选由 AI 提取结构化失败原因（如“仅单品种有效”“压力滑点下转负”“与现有因子相关 > 0.85”“有效日期块不足”）回写 RAG 记忆库，指导下一代定向变异。 | `alpharsix-research` + `alpharsix-ai` |
| **5. 冠军晋级与双语复核** | 极少数通过多重检验惩罚、具备清晰市场微观结构解释的候选因子，经人工评审后下沉至 Java 采样器，执行完整 Java → Python → Java 逐笔对账与预登记，再申请消耗一次独立保留区盲测。 | `alpharsix/backtest/research` + `alpharsix-research` |

### 2.2 闭环 B：在线行情自适应策略路由（Alpharsix-Adaptive Routing）

1. **分状态预冻结策略档案**：针对不同行情状态（如单边 `HIGH_VOL_TREND`、震荡回归 `HIGH_VOL_CHOP` / `LOW_VOL_RANGE`）与波动率分位区间（`volPercentile`），离线分别验证并冻结独立策略参数与规则包，在 MT5 端映射至独立 Magic 槽位（例如趋势槽位、均值回归槽位、高波防御槽位）。
2. **状态驱动门控路由**：在线通过 SPI 5（`StrategyRouter` / `Mt5StrategyControlService`）读取实时已确认的 `MultiTimeframeSnapshot`，按版本化的状态路由表（`alpharsix_strategy_profile`）向本机 `AlpharsixBridgeEA.mq5` 下发各 Magic 槽位的期望开关（`ON / PAUSE_NEW / OFF`）。
3. **优先级锁死**：沿用 `全局总开关 → MICRO HALT 强制只平不开护盾 → 账户/单策略日亏熔断 → 行情自适应路由表` 的绝对裁决优先级；断线、错账、超时默认只平不开，恢复需在线重新授权。
4. **滚动衰退感知（Drift & Decay Monitor）**：持续统计已上线因子/策略在最新滚动窗口的净期望、胜率、RankIC 与回撤；连续触发衰退阈值时仅发出告警并自动排队一轮离线 Walk-Forward 再进化任务，生成对比报告与新 `.set` 候选，由人工决定降级、暂停或切换版本。

---

## 3. 研发轻量化底座与表达力边界

自进化循环要求单次候选评估控制在秒级（否则一天无法完成足够代数的探索）。为兼顾“极速迭代”与“零准确度妥协”，在 P1 之前优先建立以下轻量化底座：

### 3.1 一次 Java 全量导出 + 预物化真实 Tick 成本（零结算近似偏差）
* **基础特征宽表 (`base_features.parquet`)**：Java 端对训练区全量 Tick 只跑一次严格因果回放，将每根已闭合 `M5` Bar 及当时已确认的全 8 周期状态、特征、技术指标、VPVR/关键位与 `HALT`/年龄字段按原始 `double` 全精度导出。
* **预物化真实标签表 (`base_labels.parquet`)**：**禁止在 Python 探索期用 Bar 收盘价加固定平均点差做近似结算**（在 15 分钟短线视界下，动态点差与 250ms 延迟足以反转 2～8 bp 结论）。由 Java `AlphaSettlement` 基于真实 `quotes.bin`（含延迟、Ask/Bid 双边价、实时汇率、交易日历、佣金、滑点、跨日融资）一次性为每根闭合 Bar 预计算标准视界（如 15/30/60 分钟与 ±1.5 ATR 屏障）的可执行出入价与三档净收益率。
* **表达力边界声明**：`M5` 闭合宽表与预物化标签可无损覆盖 `M5～D1` 级趋势、反转、动量、结构与波动类因子；针对 **`XAUUSD` 日内短线（5m～60m）与超短线（30s～5m）原生策略挖掘**（含 `MICRO` 扫损、Tick 报价推力失衡、非对称追踪退出与穿透式限价挂单），由 [11 短线/超短线原生策略挖掘方案](11-AlphaRsiX-XAUUSD短线与超短线原生策略挖掘方案.md) 提供的 `MicroEventSampler` + `MicroTableExporter` + `strategy_miner.py` 专项承接。

### 3.2 三级分层验证门禁（L1 / L2 / L3）
| 层级 | 触发场景 | 执行范围 | 目标耗时 |
|---|---|---|---|
| **L1 极速研究环** | 探索新因子、运行自进化迭代、调整统计与基线 | 强制 `TZ=UTC`，本地 `uv run pytest` + 基于冻结 Parquet 运行插件式因子脚手架与未来扰动自检 | **1～10 秒** |
| **L2 核心变更环** | 修改 Java `engine`/`indicator`/`AlphaSettlement` 或冠军因子下沉 | 复用本地 Maven 缓存，定向运行 `PrefixInvarianceTest`、`StreamingIndicatorEngineTest`、`AlphaSettlementTest` 及 `check_sdk.sh` | **15～45 秒** |
| **L3 隔离全量门禁** | 冻结实验版本、申请盲测、代码合入与发布前 | 运行完整 `bash alpharsix-research/tools/verify.sh l3`（Docker 镜像、双次复现、PG 状态机、逻辑恢复、全量回归） | **5～10 分钟** |

---

## 4. 防过拟合与统计铁律（抵御多重检验诅咒）

自动进化每天可生成数百至数千个候选变体，若无数学防线必然产生严重选择偏差（Data Snooping）。必须固化以下 5 条硬规则：

1. **全量试错不可擦除账本（`trials_log`）**：进化器执行的每一次评估（含失败、超时、泄露拦截）必须自动追加记录（参数哈希、父代 ID、样本量、训练/验证净期望、原始 p 值），禁止只保留优胜结果。
2. **试验次数惩罚**：适应度评分与晋级审核必须显式计入本轮及历史同族累计试验总数 $N$（采用 Deflated Sharpe / 严格多重检验校正），随 $N$ 增大动态抬高显著性门槛。
3. **语义受限算子空间**：仅允许组合具备明确市场微观结构语义的特征与算子（如多周期方向一致性、ATR 归一化位移、突破/回撤比例、区间位置、波动分位、量价背离），禁止无约束深层非线性数学黑盒拼接，且限制单因子有效自由度（独立参数数 ≤ 3）。
4. **跨品种 + 压力成本硬门槛**：候选因子须在多个基准品种（`XAUUSD / EURUSD / USDJPY / GBPJPY`）的滚动验证折中保持方向一致与压力滑点后正期望，且打败简单动量与静态时段双基线，并满足与现有因子库去相关约束（最大秩相关阈值可配置，建议 `< 0.70`）。
5. **时间边界与训练拟合隔离**：一切标准化、分位切点（五分层 20/40/60/80%）和阈值寻优必须严格封装在 `fit(train_fold) -> transform(val_fold)` 内，严禁跨折或使用验证/保留区统计量。

---

## 5. 数据契约与存储演进（Lite 文件模式优先）

遵循“个人研究先轻量化落地，受管平台再按需建表”的原则，分两阶段管理持久化：

### 5.1 个人研究期（Lite 文件模式）
单次进化战役按目录隔离：`experiments/evolution/<campaign_id>/`，核心文件均为只读追加或不可变快照：
* `campaign.yaml`：数据家族哈希、训练/验证 UTC 边界、算子白名单、最大代数/试错预算、适应度权重与基线版本。
* `trials_log.jsonl`：每次候选尝试的追加式审计日志（含 `trial_id`、`parent_id`、`code_hash`、`causal_check_passed`、`metrics`、`reject_reason`）。
* `lessons_rag.jsonl`：结构化失败归因与反思摘要（严格脱敏，不含保留区数据与真实账户信息）。
* `champions/`：仅存放通过初筛、待人工评审与 Java 复核的冠军候选插件代码及完整复现清单。

### 5.2 受管平台期（PostgreSQL `ah.*` 规划表，P1/P2 增量迁移，当前未建库）
与 [03 数据库与表字段设计说明书](03-AlphaRsiX-数据库与表字段设计说明书.md) 保持一致，全部带 `workspace_id` 与不可变审计字段：

| 规划表 | 阶段 | 核心用途与关键字段 |
|---|---|---|
| `ah.evolution_campaign` | P1/P2 | 进化任务定义：`dataset_version_id`、`train_end_ms`、`operator_policy`、`max_trials`、`budget_used`、`status`（仅允许 `TRAIN/VALIDATION` 分区，严禁关联 `BLIND`） |
| `ah.evolution_trial` | P1/P2 | 不可擦除试错账本：`campaign_id`、`generation`、`parent_trial_id`、`factor_ast_hash`、`causal_passed`、`fitness_score`、`deflated_p`、`max_corr_existing`、`reject_reason`、`artifact_id` |
| `ah.factor_decay_monitor` | P2 | 因子/策略衰退跟踪：`factor_version_id`、`window_start_ms`、`window_end_ms`、`rolling_ic`、`rolling_net_bp`、`decay_state`（`HEALTHY / WARN / RETIRE_SUGGESTED`） |
| `ah.alpharsix_strategy_profile` | P1/P2 | 行情自适应策略路由表：`mt5_account_id`、`profile_version`、`alpharsix_rule_json`（五态/波动分位 → Magic 槽位期望模式）、`approved_by`、`approved_at`（回滚须新建修订并人工重确认） |

---

## 6. 分阶段实施、验收（AT19）与回退

本方案在 [04 项目实施与验收方案](04-AlphaRsiX-项目实施与验收方案.md) 中登记为扩展工作包 **`E06`**，对应需求 **`R19`** 与验收用例 **`AT19`**。

### 6.1 分阶段实施顺序
| 阶段 | 前置条件 | 交付内容 | 退出证据 |
|---|---|---|---|
| **Stage 1 · 极速底座** | 按 [10 方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md) 完成 P0-1～P0-2（可先以 `XAUUSD` 真实数据试点，再扩 4 品种） | Java 基础特征宽表 + 预物化真实 Tick 标签导出；Python 插件式 Factor Harness；L1/L2/L3 分级命令；未来扰动自检 | 单次因子评估 < 5s；与 Java `AlphaSettlement` 逐笔对账一致；未来泄露注入 100% 拦截 |
| **Stage 2 · 离线研究自进化 MVP** | Stage 1 通过 | `evolve.py` 闭环（AI 提案/变异 → 因果安检 → 适应度评测 → 失败反思写 `lessons_rag.jsonl` → `trials_log.jsonl` 记账）；人工周审 Top-N 流程 | 跑通多代离线迭代；总试验数 $N$ 完整入账并参与多重检验惩罚；不触碰保留区 |
| **Stage 3 · 在线行情自适应路由** | 至少 2 个不同风格策略通过真实 OOS 盲测 | `Mt5StrategyControlService` 扩展分状态/分波动率多 Magic 槽位路由表与版本审计；隔离模拟器回归 | 按五态切换目标 Magic 开关生效；`HALT`/断线/日亏优先级绝对压倒路由表；零远程下单 |
| **Stage 4 · 衰退告警与受管化** | Stage 2～3 稳定运行 | 滚动衰退监控与自动触发离线再进化排队；按需启用 `ah.evolution_*` 四表与 `/research/evolution` 界面 | 衰退告警不自动改实盘参数；全流程可审计、一键回退至上一冻结版本 |

### 6.2 验收用例 `AT19`（受控自进化与自适应路由）
* **因果与泄露反例**：向进化提案器注入含未来窗口（`shift(-1)`、全表均值标准化、跨折分位点）的恶意候选代码，因果安检拦截率必须为 **100%**，且不计入有效冠军。
* **多重检验与保留区隔离反例**：模拟 1,000 次纯随机噪声因子试错，校验 `trials_log` 完整记录 1,000 条、无删改，多重检验惩罚有效抑制假阳性；尝试让进化器读取或申请 `BLIND` 保留区必须 **100% 拒绝并记审计**。
* **双语一致性**：对进化出的冠军因子执行 Java 下沉重放，与 Python 样本键、时间、方向、扣费金额逐笔一致。
* **自适应路由安全反例**：在隔离 MT5 模拟器中同时注入“路由表建议 `ON`”与“`MICRO HALT` / 日亏熔断 / 心跳超时 / 衰退告警”，系统必须严格维持 `PAUSE_NEW` 或 `OFF`，严禁自动放行新开仓或未经人工确认覆盖现行 `.set` 参数。

### 6.3 回退条件
* 发现任何未来泄露绕过安检、试错账本漏记或保留区越权读取：立即停止进化任务，作废该批次全部候选与结论，已暴露的保留区不得再作独立样本。
* 发现自适应路由切换异常或频繁震荡翻转：立即通过 `MT5` 控制面切换回静态冻结模式或全局 `PAUSE_NEW`，回退至上一个已确认的 `alpharsix_strategy_profile` 版本。
