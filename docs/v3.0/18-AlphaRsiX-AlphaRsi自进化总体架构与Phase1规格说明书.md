# AlphaRsiX α-Rsi 策略自进化总体架构与 Phase 1 规格说明书

> 文档编号：`docs/v3.0/18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md`\
> 状态：**Phase 1 代码闭环已补齐（含 V8 快照扩展字段、财经日历自动关联、MFE/MAE 出场效率与 Filter Value-Add 诊断、实盘-回测逐单 Reconcile），独立盲测与真实 MT5 Tester 验收待完成** · 日期：2026-12-22\
> 关联文档：
> - [AGENTS.md（开发与验收红线）](../../AGENTS.md)
> - [09 受控自进化研究与自适应策略方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md)
> - [19 Python AI Harness 工程架构设计说明书](19-AlphaRsiX-Python-AI-Harness工程架构设计说明书.md)
> - [20 α-Rsi 前端页面设计说明书](20-AlphaRsiX-AlphaRsi前端页面设计说明书.md)
> - [21 α-Rsi 数据库表与字段补充设计说明书](21-AlphaRsiX-AlphaRsi数据库表与字段补充设计说明书.md)

---

## 1. 建设目标与定位

当前工作台可记录离线试验与门禁计算。手填指标无法证明 Tester 已完成，不能进入候选池。候选页面仅支持查看和退役历史记录。在独立 Tester 证据、一次性 HOLDOUT 消耗及制品签发核验接通前，晋升接口拒绝推进。

`α-Rsi` 是挂接在 AlphaRsiX 前端菜单 **MT5 交易** 下方的受控策略自进化工作台，面向用户自有 `.mq5` 源码的 MT5 EA 策略，解决三个核心痛点：

1. **实盘与回测归因可视化**：打通 MT5 实盘平仓明细、MT5 Strategy Tester 回测报告与**开仓瞬间特征快照（Feature Snapshot）**，按相对/无量纲因子（时段、ATR 分位、5 秒波动/ATR 比值、点差比、行情五态等）发现真实盈利规律与实盘滑点损耗。
2. **基于 LangChain/LangGraph + AI Harness 的受控自进化（RSI）**：由 AI Agent 调用确定性统计工具分析归因、提出可证伪假设、在受限安全边界内生成新的 `.set` 参数或插槽化 `.mq5` 策略代码，通过自动化 MT5 Headless 编译与真实 Tick 回测拿到客观评估结果，沉淀进化记忆并持续迭代。
3. **防过拟合与人工晋升闸门**：通过四层 AI Harness 工程与严格统计学门禁（`TRAIN → VALID → 独立 HOLDOUT` 隔离、WFA 滚动验证、滑点压力测试、参数高原检验、不可擦除试错账本），杜绝“越进化、回测越美、实盘越亏”。

> **与 09 号文档的边界关系**：`09` 号文档原规划策略无关的独立盈利因子研究引擎（`alpharsix-research`，已于 `b645107` 退场归档）与在线行情路由；本文档聚焦 **MT5 交易域内、针对用户自有 `.mq5` EA 的参数优化、归因挖掘与策略自进化工作台（`α-Rsi`）**，是当前仓库离线自进化能力的唯一工程实现入口，严格遵循 `AGENTS.md` 的全部安全红线，互不污染 `common` / `engine` / `indicator` 核心模块。

---

## 2. 已确认的核心红线与架构决议（对齐 AGENTS.md）

### 2.1 已拍板决议（2026-12-20）
- **自进化终点（人工审批上线）**：已确认离线自进化闭环止步于“自动生成 → 自动回测 → 自动再优化 → 产出冠军候选”，最终由人工审核后再加载至实盘，严禁自动直推或热改实盘。
- **零 DLL 约束**：已确认现有 `.mq5` EA 不依赖外部 `.dll`，特征快照与插槽逻辑全部基于 MQL5 原生能力实现。
- **独立 Python 协处理工程**：已确认新增 `alpharsix-rsi-agent` 作为独立 Python 离线研究/AI 协处理服务（Java 核心仍维持模块化单体不拆微服务），后续在正式开工前同步修订 `AGENTS.md` 中“不拆微服务”的边界说明。
- **具体 EA 源码隔离**：具体业务 `.mq5` 源码与生成产物存放于独立工作目录（按配置路径引用），严禁耦合进 `alpharsix` Java 源码树或策略无关的行情评估实验室。

### 2.2 不可违背的 6 条安全与量化红线
1. **严禁自动直推实盘与绕过人工审批**：AI Agent 与自进化流水线只能产出“候选 `.set` / 候选 `.mq5` / 归因审计报告”，**无权调整实盘参数、无权解除 `MICRO HALT`、无权自动批准上线**。任何策略进入实盘前必须经过 `BACKTEST_PASS → OOS_PASS → DEMO_OBSERVE → 人工签发`。
2. **严禁网页/Java/Python 远程下单**：保持本机 MT5 Bridge 只控开关（`ON / PAUSE_NEW / OFF / AUTO_ALPHARSIX`）与只读盈亏监控边界，零远程下单/改单/强平。
3. **严禁接触保留区（HOLDOUT）**：AI Agent、RAG 进化记忆库、统计分析工具与参数优化器**物理隔离盲测集**；禁止将 HOLDOUT 交易明细喂给 LLM，盲测仅在人工复核冠军候选后按预登记执行一次性核验，且仅返回 Pass/Fail 摘要。
4. **严禁绝对价格等非平稳硬编码**：所有因子与规则必须使用相对/无量纲特征（如 `delta_5s / atr_m1`、`atr_percentile`、`spread / atr`、UTC/交易盘口时段），AI Harness 静态审计器将直接拦截针对具体价位（如“3600 价位”）写死的规则。
5. **原始 Tick 不入关系库**：PostgreSQL 仅存结构化任务、实验账本、交易级特征快照（单笔订单级，非 Tick 级）、归因聚合结果与晋升审计；海量 Tick 仍按既有规范留存本地文件。
6. **MT5 Tester 与实盘物理隔离、零 DLL**：自动回测必须运行在独立 Portable MT5 Tester 实例（`terminal64.exe /portable`），强制使用真实 Tick（`Model=4`），且编译生成的 `.mq5` 严禁引入任何 DLL 调用。

---

## 3. 系统总体架构与四层 AI Harness 闭环

系统在现有模块化单体（Java 25 + Vue 3 + PostgreSQL 16 + Redis 7）基础上，新增一个独立部署的 **Python AI Harness 协处理服务（`alpharsix-rsi-agent`）**，通过本机回环 REST/SSE 与 Java 后端通信，复用/扩展现有的本机 Windows MT5 Backtest Agent 执行编译与静默回测。

```mermaid
flowchart TB
    subgraph FE["前端展示与审批层 (alpharsix-web · Vue 3)"]
        UI1["归因实验室 (Factor Lab)"]
        UI2["进化竞技场 (Evolution Arena)"]
        UI3["策略基因库与晋升审批 (Registry & Gate)"]
        UI4["EA 插槽与 Harness 配置"]
    end

    subgraph JAVA["业务编排与权威数据底座 (alpharsix-server · Java 25)"]
        API["AlphaRsiController (/api/mt5/alpha-rsi/**)"]
        SVC["AlphaRsiService (任务状态机 / 数据归档 / 审批审计)"]
        MT5_EXIST["复用现有 Mt5TradingService & Mt5BacktestService"]
        PG[("PostgreSQL 16 (V7 增量表)")]
    end

    subgraph PY["AI Harness 协处理服务 (alpharsix-rsi-agent · Python 3.12 + LangGraph)"]
        H1["Layer 1: Context & Tooling Harness\n(确定性统计归因 / 特征分桶 / 记忆检索 / 盲测隔离)"]
        H2["Layer 2: Generation & Guardrail Harness\n(Hypothesis Schema / Slot 边界约束 / MQL5 静态审计)"]
        H3["Layer 4: Loop & Memory Harness\n(LangGraph 状态机 / 编译自愈内环 / 预算早停 / 进化记忆)"]
        H1 --> H2 --> H3
    end

    subgraph WIN["执行与裁判层 (Windows 本机 MT5 Harness Worker)"]
        COMP["metaeditor64.exe 静默编译"]
        TEST["terminal64.exe 真实 Tick 静默回测 (IS/WFA)"]
        EVAL["Layer 3: Verification & Eval Harness\n(显著性门 / 滑点压力测试 / 参数高原 / Fitness 评分)"]
        COMP --> TEST --> EVAL
    end

    FE <-->|"REST + SSE"| API
    API --> SVC
    SVC <--> PG
    SVC <--> MT5_EXIST
    SVC <-->|"本机回环 REST / SSE"| PY
    PY <-->|"编译与回测作业调度"| SVC
    SVC <-->|"复用/扩展 MT5 Agent 协议"| WIN
```

### 3.1 职责边界矩阵

| 组件 | 核心职责 | 严禁越界的行为 |
| :--- | :--- | :--- |
| **`alpharsix-web` (Vue 3)** | 归因热力图、代际进化树、代码/参数 Diff 审阅、人工审批晋升、任务启停与预算控制 | 不直连 Python 服务（统一经 Java 鉴权与审计代理） |
| **`alpharsix-server` (Java 25)** | 唯一业务真源：鉴权、PostgreSQL 持久化、MT5 实盘/回测数据聚合、特征快照入库、MT5 Worker 作业下发、审批状态机与审计日志 | 不在 Java 里硬编码 Prompt/LangGraph 编排；不向 `engine`/`indicator` 渗透依赖 |
| **`alpharsix-rsi-agent` (Python)** | 统计分析工具（pandas/scipy/optuna）、LangGraph 多 Agent 编排、MQL5 静态审计、AI Harness 裁判评分、进化记忆库（RAG/结构化教训） | 不直连实盘 MT5；不直接写 Java 核心业务表（统一通过回调/契约提交）；严禁访问 HOLDOUT 目录 |
| **Windows MT5 Worker** | 在隔离目录拉起 `metaeditor64.exe` 与 `terminal64.exe /portable`，解析原始报告、`.set` 与特征快照 CSV，回传哈希可验制品 | 严禁与实盘 MT5 共享数据目录；严禁自动覆盖实盘 `.ex5` / `.set` |

---

## 4. 自有 `.mq5` 源码改造规范（双模快照 + 插槽化架构）

由于你完全掌握当前 EA 的 `.mq5` 源码，Phase 1 起即建立**“底座只读 + 插槽可进化 + 双模同源埋点”**的标准化工程结构，为后续 L1→L2→L3 自进化铺平道路。

### 4.1 源码目录拆分（Slot-Based Architecture）

```text
MQL5/Experts/AlphaRsi/
├── Core/                           # [IMMUTABLE - AI 禁止修改，SHA-256 锁定]
│   ├── AlphaRsiMain.mq5            # 入口、订单执行、滑点/重报价处理
│   ├── RiskHardGuard.mqh           # 硬止损、单日最大回撤熔断、最大持仓手数上限
│   ├── FeatureExtractor.mqh        # 实时计算无量纲特征（ATR分位、5s波动/ATR、点差比等）
│   └── FeatureSnapshotLogger.mqh   # 双模特征快照埋点（实盘 + Tester 同源输出）
└── Slots/                          # [EVOLVABLE - AI Harness 受控进化区]
    ├── AlphaParams.mqh             # 输入参数声明（对应 .set 参数集，L1 进化目标）
    ├── AlphaEntryFilter.mqh        # 入场过滤插槽：bool AllowEntry(const MarketFeatures &f)（L2/L3）
    └── AlphaExitRule.mqh           # 动态出场/追踪插槽：ExitDecision EvalExit(...)（L2/L3）
```

### 4.2 开仓/信号特征快照规范（Feature Snapshot v1）

无论是**实盘运行**还是 **MT5 Strategy Tester 回测**，每次 EA 触发入场信号（含 `EXECUTED` 成交与 `FILTERED` 被拦截信号）及平仓结算时，`FeatureSnapshotLogger.mqh` 追加写入一条标准 CSV/JSONL 记录（按 `deal_ticket` 或 `signal_uid` 关联）：

| 字段名 | 类型 | 说明（全部使用无量纲/相对特征） |
| :--- | :--- | :--- |
| `schema_version` | string | 固定 `"v1"` |
| `run_mode` | enum | `LIVE` / `DEMO` / `BACKTEST` |
| `source_ref_id` | string | 实盘为 `account_id`，回测为 `archive_id` / `trial_id` |
| `signal_uid` | string | 唯一信号 ID（用于关联开仓、平仓与被拦截信号） |
| `deal_ticket` | long | MT5 成交单号（被过滤拦截时为 `0`） |
| `magic_number` | long | 策略 Magic 槽位 |
| `symbol` | string | 品种（如 `XAUUSD`） |
| `direction` | enum | `BUY` / `SELL` |
| `signal_action` | enum | `EXECUTED` / `FILTERED_BY_SLOT` / `BLOCKED_BY_RISK` |
| `open_time_utc_ms` | long | 开仓/信号 UTC 毫秒时间戳 |
| `session_bucket` | enum | `ASIA` / `LONDON_OPEN` / `LONDON_CORE` / `NY_OVERLAP` / `NY_LATE` / `ROLLOVER` |
| `hour_utc` | int | `0..23`（UTC 小时，用于时段热力图） |
| `weekday_utc` | int | `1..5` |
| `atr_m1_pips` | double | M1 ATR（按 `pipSize` 归一化） |
| `atr_m5_pips` | double | M5 ATR（按 `pipSize` 归一化） |
| `atr_pct_rank_60m` | double | 当前 ATR 在过去 60 分钟内的分位数 `[0, 1]` |
| `move_5s_atr_ratio` | double | 过去 5 秒价格位移 / 当前 M1 ATR（替代绝对价格波动） |
| `move_30s_atr_ratio` | double | 过去 30 秒价格位移 / 当前 M1 ATR |
| `spread_atr_ratio` | double | 当前点差 / 当前 M1 ATR |
| `spread_pips` | double | 当前绝对点差（pips） |
| `dist_ema20_atr` | double | `(price - EMA20_M5) / ATR_M5`（相对均线偏离度） |
| `tick_rate_zscore_30s` | double | 30 秒 Tick 频率 Z-Score |
| `regime_state` | string | 若接入 AlphaRsiX 五态则为五态值，否则 `"UNKNOWN"` |
| `expected_slippage_pips` | double | 下单价与成交价之差（仅实盘/成交单有效） |
| `net_profit_usd` | double | 含佣金与库存费的净盈亏（平仓后回填） |
| `r_multiple` | double | 盈亏 R 倍数（`net_profit / initial_risk_usd`，跨仓位可比） |
| `mfe_atr` | double | 持仓期间最大有利波动（ATR 倍数） |
| `mae_atr` | double | 持仓期间最大不利波动（ATR 倍数） |
| `hold_duration_sec` | long | 持仓时长（秒） |
| `mins_to_high_impact_event` | int | 距下一次高影响宏观事件（CPI/NFP/FOMC 等）分钟数（入库时由财经日历自动关联） |
| `mins_since_high_impact_event` | int | 距上一次高影响宏观事件分钟数（入库时由财经日历自动关联） |
| `shadow_r_multiple` | double | 反事实影子 R 倍数（针对 `FILTERED_BY_SLOT` 信号按历史 Tick/M1 与标准屏障自动回填） |
| `shadow_mfe_atr` | double | 反事实影子 MFE（ATR 倍数，仅被过滤信号回填） |
| `shadow_mae_atr` | double | 反事实影子 MAE（ATR 倍数，仅被过滤信号回填） |
| `extra_features_json` | json | 策略自定义扩展因子（键值对，供后续演进） |

> **关键设计说明**：记录 `FILTERED_BY_SLOT` 并自动回填 `shadow_r_multiple / shadow_mfe_atr / shadow_mae_atr`，结合成交单的 `mfe_atr / mae_atr` 与高影响事件距离，能直接量化“过滤器净救回收益（Filter Value-Add）”、最优止损/止盈效率及宏观事件冷却窗收益。

---

## 5. Java ↔ Python ↔ 前端核心 API 契约（Phase 1–3 统一规划）

所有前端请求统一走 Java 后端 `/api/mt5/alpha-rsi/**`（复用现有鉴权、统一 API 包络、`@AuditLog` 与 `SseEventGateway`），Java 后端作为网关调用本机回环 Python 服务（`127.0.0.1:8095`，路径前缀 `/internal/rsi/**`）。

### 5.1 Phase 1 核心接口（归因实验室与快照底座）

| 方法与路径 | 用途 | 关键参数 / 返回 |
| :--- | :--- | :--- |
| `POST /api/mt5/alpha-rsi/snapshots/import` | 导入 MT5 实盘或回测特征快照 CSV/JSONL（支持与既有 `archiveId` 绑定） | `runMode`, `sourceRefId`, `file` → 返回入库条数、校验告警、关联率 |
| `GET /api/mt5/alpha-rsi/attribution/summary` | 获取归因总览 KPI（净期望、PF、胜率、R 倍数、实盘 vs 回测滑点偏差） | `symbol`, `magicNumber`, `runMode`, `fromUtcMs`, `toUtcMs` |
| `POST /api/mt5/alpha-rsi/attribution/heatmap` | 多维因子分桶热力图（如 `hour_utc × atr_pct_rank_60m`、`move_5s_atr_ratio × spread_atr_ratio`） | `xFactor`, `yFactor`, `bins`, `metric(expectancy/pf/winRate/count)` |
| `POST /api/mt5/alpha-rsi/attribution/exit-diagnostics` | MFE/MAE 出场效率诊断、过滤器影子净增价值及高影响事件窗口盈亏分布 | `datasetQuery` → 返回 MAE/MFE 分位曲线、事件冷却窗收益与 Filter Value-Add |
| `POST /api/mt5/alpha-rsi/attribution/reconcile` | 实盘 vs 回测逐单时间窗对齐（`±5s` 同方向匹配） | `liveSourceRefId`, `backtestSourceRefId` → 返回信号对齐率、漏单/幽灵单及入出场滑点分位 |
| `POST /api/mt5/alpha-rsi/attribution/ai-diagnose` | 触发 Python Quant Analyst Agent 对当前筛选数据集生成结构化归因结论与改进假设草案（只读，不改代码） | `datasetQuery` → 返回 `diagnosisId` + SSE 进度流 |

### 5.2 Phase 2–4 核心接口（自进化战役与策略晋升）

| 方法与路径 | 用途 | 权限与红线 |
| :--- | :--- | :--- |
| `POST /api/mt5/alpha-rsi/campaigns` | 创建受控自进化战役（指定基础 EA、允许进化的层级 `L1/L2/L3`、IS/WFA 时间边界、最大代数与预算上限） | `ADMIN`；后端强制校验不可包含 HOLDOUT 区间 |
| `POST /api/mt5/alpha-rsi/campaigns/{id}/start` / `stop` | 启动/中止自进化循环 | `ADMIN`；写入审计日志 |
| `GET /api/mt5/alpha-rsi/campaigns/{id}/stream` | SSE 实时推送每代 Agent 思考步骤、编译状态、回测进度与 Harness 裁判结果 | `VIEWER` / `ADMIN` |
| `GET /api/mt5/alpha-rsi/campaigns/{id}/trials` | 查询不可擦除试错账本（代际树、参数/代码 Diff、IS/WFA 指标、拒绝原因） | `VIEWER` / `ADMIN` |
| `POST /api/mt5/alpha-rsi/candidates/{id}/promote` | 人工审批晋升候选策略（`BACKTEST_PASS → OOS_REQUESTED → DEMO_OBSERVE → APPROVED_FOR_LIVE_EXPORT`） | `ADMIN`；仅导出已签名 `.set`/`.ex5` 制品包，**不自动热改实盘** |

---

## 6. 分期实施路线与验收标准

| 阶段 | 目标与范围 | 关键交付物 | 退出验收门槛（Exit Gate） |
| :--- | :--- | :--- | :--- |
| **Phase 1：数据底座与归因实验室** | 跑通“自有 EA 埋点 → 快照入库（含财经日历关联与被过滤信号影子回填）→ 多维热力图 & MFE/MAE 诊断 → AI 只读归因诊断” | `V7`/`V8` 增量迁移（含 `embargo_sec` 与 `t_rsi_holdout_slot`）；EA `FeatureSnapshotLogger.mqh`；Java 归因 API；Python 统计分析服务 + Analyst Agent；Vue 3 `α-Rsi` 菜单与归因页 | 导入真实实盘 + 回测快照；准确生成时段/ATR/5s波动热力图、MFE/MAE 出场效率图与 Filter Value-Add；AI 归因结论数字 100% 来自确定性工具输出 |
| **Phase 2：MT5 Headless Harness + L1 参数自进化** | 跑通自动回测、漏斗式分层裁判门（含去极值期望门、跨战役累计 N 惩罚与 Top-K 参数高原）、逐单实盘-回测对齐与蒙特卡洛 DD95/DD99 体检 | Windows MT5 Worker 静默编译与真实 Tick 回测扩展；Harness Layer 3 漏斗裁判与蒙特卡洛引擎；进化竞技场页面 | 单轮回测全自动闭环；恶意注入未来函数/样本不足/黑天鹅离群单/参数孤峰 100% 被裁判门拦截 |
| **Phase 3：LangGraph 多 Agent + L2 插槽模板自进化** | 跑通“归因 → 假设单 → 分五态/事件冷却 DSL 规则生成 → 多行 AST 审计 + 动态因果扰动自检 → 编译自愈 → 进化记忆沉淀”完整 RSI 闭环 | LangGraph 状态机（Analyst / Strategist / Critic / Memory）；多行词法/AST 审计器（拦截 `shift=0`）；策略去相关惩罚与策略基因库 Diff 视图 | 连续跑 20 代进化无死循环；编译失败自动修复成功率达标；分五态子策略与现役策略相关性受控且无因果泄露 |
| **Phase 4：L3 受限源码进化 + 模拟盘晋升与漂移雷达闭环** | 放开受限 `.mq5` 插槽函数生成，接入 Demo/实盘在线漂移雷达（PSI + CUSUM）与衰退告警 | 受限代码生成与 AST/动态因果审计；Demo/实盘漂移雷达看板；人工审批签发包导出（含一次性 HOLDOUT 锁核验） | 全链路零自动实盘改动；衰退告警仅触发离线重训排队；从候选生成到 Demo 跟踪全流程哈希可复现 |

---

## 7. 待沟通与变更确认清单（Open Questions）

在进入编码实施前，建议我们逐项确认以下 6 个边界问题：

1. **菜单归属层级**：你希望 `α-Rsi` 放在 `adminMenu.ts` 中 **`MT5 交易` 领域下的第三个子分组**（与“实盘终端”“策略回测”并列），还是作为**紧跟在 `MT5 交易` 下方的一级顶级领域菜单**？
2. **MT5 实盘与回测当前数据现状**：现有 `Mt5BacktestView` 里的本机 MT5 Backtest Agent 是否已经能在本机 Windows 上静默跑通 `terminal64.exe`？以及你手头 `.mq5` EA 当前大概有多少个可调输入参数、属于哪类交易逻辑（趋势突破 / 网格 / 马丁 / 剥头皮）？
3. **特征快照采集方式**：Phase 1 是否优先修改你的 `.mq5` 源码嵌入 `FeatureSnapshotLogger.mqh`（精度最高，可精确拿到开仓瞬间 5 秒波动率）？如果短期不想动实盘 EA，也可以先做一个“仅靠历史回测报告 + 本地 M1/Tick 数据事后反推”的降级方案。
4. **LLM 模型选型与成本预算**：`docker-compose.yml` 里已配置了 DashScope、DeepSeek、OpenAI、OpenRouter、Ollama 等环境变量。`α-Rsi` 的 Analyst/Strategist/Critic 节点你倾向于主力用哪家模型，以及单次进化战役希望设置的默认最大代数（如 20 代）与单次预算上限？
5. **Python 服务部署形态**：你希望 `alpharsix-rsi-agent` 以 Docker 容器形式加入现有 `docker-compose.yml`（通过 `profile: ["rsi"]` 按需启停），还是在 Windows 本机用 `uv` 原生运行（方便与本机 MT5 文件目录零延迟共享）？
6. **Phase 1 最小交付范围**：Phase 1 是否先聚焦 **XAUUSD 单品种 + L1 参数/归因分析 + AI 只读诊断报告**，确认数据口径与热力图好用后再开启 Phase 2 的自动回测与循环进化？
