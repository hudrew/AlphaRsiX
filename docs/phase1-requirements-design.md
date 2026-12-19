# 外汇与贵金属全周期行情识别、技术指标提醒与准确率评估系统 — 第一阶段技术需求与设计文档（v2.2）

> **文档层级说明**：本文件（`phase1-requirements-design.md` v2.2）是 Phase 1 的**唯一约束红线来源（SSOT）**，定义所有不可违背的工程红线、算法规格与验收标准。`docs/v3.0/01～04` 是对应约束的落地细节（产品需求、架构、数据库、实施方案），`docs/v3.0/05～08` 是工程状态跟踪与研究增量。两套文档发生冲突时，**以本文件为准**；发现不一致应先更新本文件，再同步 v3.0 子文档。
>
> **文档版本**：v2.2（在 v2.1 基础上新增 **本机 Windows MT5 策略开关控制与实时开单盈亏监控闭环** 并对齐当前全栈工程现状：① 通过 SPI 5 `StrategyRouter` 落地解耦控制服务 `Mt5StrategyControlService` 与 `config/mt5-strategies.yaml`；② 提供零 DLL `scripts/mql5/AlpharsixBridgeEA.mq5` 心跳桥接 EA 与 `AlpharsixSwitchClient.mqh` 业务 EA 开关客户端，支持 **期望态 ↔ MT5 实际态双确认**、`ON / PAUSE_NEW / OFF / AUTO_ALPHARSIX` 四档权限控制、`MICRO HALT` 自动只平不开护盾、账户/单策略日亏保护、心跳失联 Watchdog、日内净值/浮盈曲线与 JSONL 审计日志；③ 严格遵守**仅控启停权限 + 只读盈亏监控**边界，不提供网页端下单/强平且零侵入 `alpharsix-engine` 与 `alpharsix-indicator`；④ Vue 3 后台升级至 **17 大企业级模块**（含 Apple HIG 深空石墨暗黑/霜白浅色双主题切换与 `工作台与监控 → MT5 策略与实盘盈亏` 菜单及顶栏实时浮盈胶囊），并内置本地 MT5 模拟器便于无真机联调）
> **文档用途**：本规格书用于指导第一阶段（Phase 1）纯 Java 25 全周期行情识别引擎、流式技术指标与实时提醒引擎、AI 辅助研判模块、准确率评估实验室、Vue 3 后台管理系统及 Docker 容器化测试/部署环境的工程实现。
> **核心原则**：严格因果（零未来函数 + AI 脱敏防泄露）、双速解耦（Tick 热路径零网络 IO）、高精准低误报优先（Precision > Recall）、策略无关的客观评估、模块化单体与 Docker 镜像开发/测试/生产一致。

---

## 1. 项目背景与第一阶段范围

### 1.1 背景
外汇及贵金属市场在不同时间维度上同时存在微观脉冲（秒级~M5）、日内波段结构（M5/M10/M15/M30/H1）与宏观趋势背景（H4/D1）。单一微观视角容易“只见树木不见森林”，而单一宏观视角又无法捕捉入场瞬间的洗盘与点差毒性。  
本项目拟构建独立于 MT5 的 **Java 全周期行情识别控制面**，通过单条 Tick 流实时驱动 **L1 微观执行层 + L2 日内结构层 + L3 宏观背景层** 共 8 个时间级别并行识别，并输出结构化多周期矩阵供前端全景看板展示与二期实盘决策路由。

> **第一阶段解耦原则**：第一阶段专注验证**各周期行情识别引擎本身的准确性、时效性、稳定性与统计预测力**，**不耦合具体 EA1/EA2 的 MQL5 源码逻辑与参数**。策略适配与实盘下单留待第二阶段接入。

### 1.2 支持品种范围（多品种通用架构）
系统通过元数据配置 `InstrumentSpec` 解耦各品种报价精度、合约规模、点值汇率与关联新闻币种，首批内置支持以下热门品种（可零代码配置扩展）：

| 资产类别 (`AssetClass`) | 首批内置品种 | 默认波动画像 (`InstrumentProfile`) | 标准 `pipSize` | 关联新闻币种 (`affectedNewsCurrencies`) |
| :--- | :--- | :--- | :--- | :--- |
| **贵金属 (`METAL`)** | `XAUUSD`（主基准）、`XAGUSD` | `HIGH_BETA_METAL` | `0.10` / `0.01` | `USD` |
| **高波直盘/交叉盘** | `GBPUSD`、`GBPJPY`、`EURJPY` | `HIGH_BETA_CROSS` | `0.0001` / `0.01` | 基准货币 + 报价货币（如 `GBP,JPY`） |
| **高流动性平滑直盘 (`FX_MAJOR`)** | `EURUSD`、`USDJPY`、`AUDUSD`、`NZDUSD`、`USDCAD`、`USDCHF` | `LIQUID_MAJOR` | `0.0001` / `0.01` | 基准货币 + 报价货币（如 `EUR,USD`） |
| **强均值回归交叉盘 (`FX_CROSS`)** | `EURGBP` | `MEAN_REVERTING_CROSS` | `0.0001` | `EUR,GBP` |

### 1.3 全套支持行情周期矩阵（8 级多周期体系）

| 周期枚举 (`Timeframe`) | 所属层级 | K 线聚合粒度 | 识别算法族 | 评估主前瞻视界 $H$ | 最小驻留 / 防抖 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`MICRO`** | **L1 微观执行层** | Tick / S30 / M1~M5 | 微观流式引擎（Live ATR + 30s 极差 + ER + Tick Z-Score + 5s BOCPD + 点差熔断） | `180s`（3 分钟） | `60s` |
| **`M5`** | **L2 短线结构层** | 5 分钟 K 线 | K 线结构引擎（R_ATR + ER + ADX/DMI + Choppiness + 影线扫损度） | `3 根 Bar`（15 分钟） | `1 根 Bar`（5 分钟） |
| **`M10`** | **L2 短线结构层** | 10 分钟 K 线 | K 线结构引擎 | `3 根 Bar`（30 分钟） | `1 根 Bar`（10 分钟） |
| **`M15`** | **L2 日内波段层** | 15 分钟 K 线 | K 线结构引擎 | `4 根 Bar`（1 小时） | `1 根 Bar`（15 分钟） |
| **`M30`** | **L2 日内波段层** | 30 分钟 K 线 | K 线结构引擎 | `4 根 Bar`（2 小时） | `1 根 Bar`（30 分钟） |
| **`H1`** | **L2 日内主结构层** | 1 小时 K 线 | K 线结构引擎 | `4 根 Bar`（4 小时） | `1 根 Bar`（1 小时） |
| **`H4`** | **L3 宏观波段层** | 4 小时 K 线 | K 线结构引擎 | `3 根 Bar`（12 小时） | `1 根 Bar`（4 小时） |
| **`D1`** | **L3 宏观趋势层** | 日线 K 线（UTC 22:00 纽约日切，可配） | K 线结构引擎 | `3 根 Bar`（3 个交易日） | `1 根 Bar`（1 日） |

> **关键设计（`HALT` 分层隔离）**：`HALT`（扩点差 / 短时新闻黑窗 / 休市重开保护）直接抢占 **`MICRO` 执行层**状态；对于 **`M5 ~ D1` 结构层**，`HALT` 以独立的执行风险标记 `executionHaltActive = true` 叠加展示，**不抹除大周期原有的趋势/盘整结构状态**，避免一次 3 分钟的新闻扩点差把 `H1/H4/D1` 趋势洗成空白。

### 1.4 第一阶段范围（In Scope & Out of Scope）
* **In Scope**：
  1. **MT5 多品种 Tick CSV 流式回放、免费公网行情准实时同步与全周期实时 K 线聚合器**（单次 Tick 扫描同步产出 `M1/M5/M10/M15/M30/H1/H4/D1` 严格因果 K 线，支持可选导入更长历史 `H1/H4/D1` K 线预热，并提供内置 K 线多源管理与 `scripts/sync_recent_klines.py` 实现免 API Key 准实时拉取与 8 周期热刷新）。
  2. **双引擎协同识别核心（`alpharsix-engine`）**：`MicroAlpharsixDetector`（L1 微观）+ `BarAlpharsixDetector`（L2/L3 通用 7 周期 K 线结构）+ `DefaultMultiTimeframeEngine`（全周期统一聚合与多周期共振评分）。
  3. **纯 Java 25 流式技术指标与实时提醒引擎（`alpharsix-indicator`）**：全 8 周期严格因果计算 `EMA(9/21/55/200)`、`MACD(12,26,9)`、`Wilder RSI(14)`、`KDJ(9,3,3)`、`BOLL(20,2σ)`、纽约日切会话 `VWAP`、量比、滚动 `VPVR` 筹码分布（`POC/VAH/VAL`）、**智能关键点位矩阵与扫损区（`KeyLevelCalculator`：Pivot/PDH/PDL/EQH/EQL/通用 `pipSize` 心理关口聚类）** 及 **双模自适应近似订单流（`OrderFlowTracker`：Delta/日内 CVD/资金炸弹）**，联动 `MarketAlpharsix` 上下文评估 **11 类实时提醒规则**（含严格因果前置关键位突破与流动性扫损反转、`HALT` 强制静默与冷却去重）并经 `AlertNotifier` SPI 推送（站内抽屉 / 提示音 / 桌面通知 / 钉钉飞书企微 / Telegram / SMTP 邮件 Webhook），辅以自定义预警（`CustomAlertService`）与规则历史胜率评估（`AlertQualityEvaluator`）。
  4. **AI 认知辅助研判模块（`alpharsix-ai`）与宏观/三盘前瞻服务**：基于 Spring AI Alibaba 2.1.0.1 + LangChain4j 实现灰区切态复核、高周期收盘结构诊断、财经新闻语义冲击评估、前端点击 K 线按需诊断、零 OOS 泄露 IS 实证 RAG 原型构建（`EmpiricalRagBuilder`）、灰区否决归因审计（`AiAttributionAnalyzer`）以及**亚/欧/美三盘 AI 前瞻作战计划（`SessionBriefingService`）**，辅以独立 TTL 降级缓存的**跨资产宏观避险风向监控（`MacroFactorService`：DXY/US10Y/VIX/WTI）**与日历历史冲击振幅参考（`CalendarImpactBaseline`）。
  5. **分周期三维度策略无关评估实验室（`alpharsix-backtest`）**：形态分类准确率 + 前瞻微观/结构特征分离度 + 无参数标准方向信号净优势检验 + Quant vs Quant+AI A/B 对照 + 双批次 Diff / 2D 参数敏感性高原 / Walk-Forward 验证 + 跨品种相关性/货币强弱分析（`CrossSymbolAnalyticsCalculator`）+ 可选 PostgreSQL 8 表持久化。
  6. **本机 MT5 策略开关控制与只读实盘盈亏监控面（基于 SPI 5 `StrategyRouter` 解耦实现）**：通过零 DLL `scripts/mql5/AlpharsixBridgeEA.mq5` 与 `AlpharsixSwitchClient.mqh` 经本机 HTTP 心跳与 `Mt5StrategyControlService` 双向同步，仅控制按 `MagicNumber` 映射的策略启停模式（`ON / PAUSE_NEW / OFF / AUTO_ALPHARSIX`）与风控护盾（`MICRO HALT` 自动只平不开、账户/单策略日亏保护），实时只读展示账户净值、开单持仓明细、品种净敞口、今日已平仓记录、日内盈亏曲线与操作审计日志，**完全隔离于引擎内核与回测评估体系**。
  7. **Vue 3 企业级后台管理系统（`alpharsix-web/` + `alpharsix-server` REST/SSE API + 标准化 JSON 切片）**：**17 大后台模块**（支持 Apple HIG 暗黑/浅色双主题与 Quartz 2.5.0 定时同步、多源行情故障切换、SSE 实时推流、YAML 快照回滚与在线日志监控）。
* **Out of Scope（预留接口）**：在评估实验室中耦合具体 EA1/EA2 源码逻辑来评估行情准确率；网页端或后端执行远程实盘下单/强平订单；Netty TCP 全双工实盘行情与推流网关；商业多源实盘流动性直连网关；微服务拆分。

### 1.5 系统整体业务流程逻辑图

#### 1.5.1 整体端到端业务流程总览（全周期识别 + 指标提醒 + AI 认知 + 前端工作台）
```mermaid
flowchart LR
    subgraph Input["1. 多品种输入与准实时同步"]
        CSV["MT5 多品种 Tick CSV\n或 K 线数据源准实时拉取"]
        HIST["可选历史 Bar 种子 CSV\n(用于 H1/H4/D1 预热与长周期验证)"]
        CFG["YAML 配置中心\n(品种 / 引擎 / 指标提醒 / AI)"]
        NEWS["财经日历 CSV\n(按品种关联币种过滤)"]
        LOAD["流式读取 / 清洗 / 时区转UTC\n(前4月 In-Sample / 后2月 OOS)"]
    end

    subgraph Engine["2. 纯Java 25 因果识别与指标引擎"]
        AGG["MultiTimeframeBarAggregator\n单Tick流同步聚合 M1/M5/M10/M15/M30/H1/H4/D1"]
        L1["L1 微观引擎: MICRO (S30~M5)\nLive ATR / 30s极差 / ER / TickZ / Spread / BOCPD"]
        L23["L2 & L3 K线结构引擎\nM5 / M10 / M15 / M30 / H1 / H4 / D1\n(R_ATR / ER / ADX+DMI / CHOP / 影线扫损)"]
        IND["流式指标与提醒引擎 (alpharsix-indicator)\nEMA/MACD/RSI/KDJ/BOLL/VWAP/VPVR/关键位/订单流\n11类共振提醒 + HALT静默 + 多通道Webhook"]
        MTF["MultiTimeframeSnapshot\n全周期状态+方向(多/空/中性)+共振评分"]
    end

    subgraph Cognitive["3. 双速解耦 AI 认知层 (alpharsix-ai)"]
        AI["HybridAiAlpharsixAdvisor\nSpring AI Alibaba 2.1.0.1 + LangChain4j\n脱敏 + SHA-256 缓存 + 灰区复核/新闻评估"]
    end

    subgraph Eval["4. 分周期三维度独立评估 (alpharsix-backtest)"]
        D1["维度一: 形态分类准确率\n(自适应视界H + 混淆矩阵 + Lag)"]
        D2["维度二: 前瞻特征分离度\n(波动层级 + Trend/Chop分离 + HALT避险)"]
        D3["维度三: 无参数标准信号净优势\n(固定视界 / 对称ATR屏障 + 三档滑点)"]
        GATE["分层验收判定 & Quant vs Quant+AI A/B"]
    end

    subgraph Output["5. 交付产出与 Vue 3 后台工作台"]
        MD["多品种 × 全周期评估报告\n(multi_symbol_summary / evaluation_report.md)"]
        DASH["Vue 3 17模块后台管理系统\n(LIVE矩阵 / MT5策略与实时盈亏 / K线+VPVR / 指标雷达 / 红线看板)"]
        JSON["标准化 JSON 数据包 & Admin REST/SSE API\n(dashboard_data/*.json + 127.0.0.1:8089/api/*)"]
        TL["全周期稀疏事件表 & 可选 PG 8表落库\n(alpharsix_timeline.csv / sql/schema.sql)"]
    end

    CSV --> LOAD
    HIST -->|"预热注入"| AGG
    CFG --> AGG
    NEWS --> L1
    LOAD -->|"逐笔UTC Tick"| AGG

    AGG --> L1 --> MTF
    AGG --> L23 --> MTF
    AGG --> IND
    MTF -->|"状态上下文/HALT锁"| IND
    MTF -->|"低频灰区/收盘"| AI

    MTF --> D1 --> GATE
    MTF --> D2 --> GATE
    MTF --> D3 --> GATE
    AI --> GATE

    GATE --> MD
    MTF --> JSON --> DASH
    IND --> JSON
    AI --> JSON
    GATE --> DASH
    MTF --> TL
```

#### 1.5.2 双族引擎内部特征提取与 FSM 状态机流转
```mermaid
flowchart TD
    T["NormalizedTick 到达 (严格 UTC 单调递增)"] --> GAP{"与上笔间隔 > 300s ?"}
    GAP -->|"是: 经历休市"| RST["resetShortWindows()\n清空短窗/BOCPD/未闭合M1\n保留长期ATR基线与已收盘高周期Bar"]
    RST --> GUARD_ON["开启 300s 休市重开保护期"]
    GAP -->|"否"| AGG["更新 1s 栅格 & 实时聚合 8 周期 Bar"]
    GUARD_ON --> AGG

    subgraph MicroBranch["L1 微观引擎 (MICRO: S30~M5)"]
        MF["5大无量纲微观特征\nR_ATR(Live M1) / R_micro(30s) / ER(30s,5m)\nZ_tick(10s) / R_spread(60m) / BOCPD(5s)"]
        MFSM["4级优先级 FSM\n1.HALT抢占+15s退出防抖 -> 2.60s驻留锁\n3.滞回维持 -> 4.切入判定 + 方向d_t"]
        MF --> MFSM
    end

    subgraph BarBranch["L2 & L3 K线结构引擎 (M5 / M10 / M15 / M30 / H1 / H4 / D1)"]
        BF["5大无量纲K线结构特征 (每周期独立实例)\nR_ATR(5/20) / ER(10) / ADX(14)+DI方向\nChoppiness(14) / 影线扫损比"]
        BFSM["周期自适应 FSM (收盘确认 + 盘中推演)\n1.预热检查 -> 2.1根Bar最小驻留\n3.滞回维持 -> 4.切入判定 + BULL/BEAR/NEUTRAL"]
        BF --> BFSM
    end

    AGG --> MF
    AGG --> BF

    MFSM --> MERGE["汇总 MultiTimeframeSnapshot\n计算短/中/长三层共振与总一致性评分(-100~+100)\n叠加 executionHaltActive 风险徽章"]
    BFSM --> MERGE
```

#### 1.5.3 分周期评估与样本内外 Go/No-Go 验收流
```mermaid
flowchart TD
    DATA["6个月 Tick 流 (可选附加多年 H4/D1 Bar)"] --> IS["前4个月: In-Sample 样本内\n(--batch-config-dir 敏感性调优)"]
    DATA --> OOS["后2个月: Out-of-Sample 样本外\n(锁定配置严格盲测)"]

    IS -->|"锁定无量纲参数"| OOS

    OOS --> E1["维度一: 分周期形态分类\nMICRO(180s) / M5~H1(3~4 Bar) / H4~D1(3 Bar)"]
    OOS --> E2["维度二: 分周期前瞻分离度\n波动层级 + 方向延续/回归 Delta_TC + HALT避险"]
    OOS --> E3["维度三: 无参数标准方向信号\n固定视界 & 对称1.5ATR屏障 + 真实点差/三档滑点"]

    E1 --> G_CHECK{"验收判定\nHard Gate: XAUUSD + >=2直盘 + >=1交叉盘\nMICRO & M5~H1 达标 + H4/D1 方向一致"}
    E2 --> G_CHECK
    E3 --> G_CHECK

    G_CHECK -->|"PASS (Go)"| GO["输出全景前端工作台 + 评估报告 + timeline.csv\n准予进入二期实盘与策略对接"]
    G_CHECK -->|"FAIL (No-Go)"| NOGO["通过前端周期切片与盘口报告定位薄弱周期\n回退至 In-Sample 迭代优化"]
```

---

## 2. 架构选型、演进路线与 Maven 多模块结构

### 2.1 架构选型：模块化单体（Modular Monolith）与三阶段演进
针对量化行情识别**高频、低延迟、有状态（Stateful）**的内存流计算特性，明确采用 **模块化单体架构**，不采用纵向碎拆的微服务架构（避免跨进程序列化、网络抖动与分布式状态撕裂）：

* **第一阶段（当前：离线研究、准实时监控与企业级后台验证）**：纯 Java 25 六模块模块化单体（`alpharsix-common / alpharsix-engine / alpharsix-indicator / alpharsix-extensions / alpharsix-backtest / alpharsix-server`，Maven 制品统一使用 `alpharsix-` 前缀）+ Vue 3 企业级后台管理系统 `alpharsix-dashboard`，全程封装在 Docker / Docker Compose 中（开发测试与上线同构），默认零外部数据库依赖（同步预留 PostgreSQL 16 容器 profile 按需开启）。
* **第二阶段（实盘控制面 + 实时前端大屏）**：保持模块化单体内核，仅在物理部署上做 **在线/离线双进程分离**：
  * **在线实盘进程 `alpharsix-server`**（单 JAR 内嵌 `alpharsix-engine`）：行情网关 → 内存全周期实时计算 → Netty TCP 推 MT5 EA + WebSocket 推前端大屏 + 异步队列落库（IO 与核心计算线程物理隔离）。
  * **离线实验室 `alpharsix-backtest`**：独立 CLI / 定时任务按需运行，不抢占实盘资源。
* **第三阶段（超多品种 / 高并发水平扩展）**：依托按品种隔离管道，直接**按品种分片（Sharding by Symbol）**水平部署多个相同的 `alpharsix-server` 实例（金属节点 / 直盘节点 / 交叉盘节点），前置轻量路由网关，无需按功能拆微服务。

### 2.2 技术选型
* **后端引擎、指标与评估**：**Java 25 LTS** + Maven 6 模块工程（`maven.compiler.release=25`）；核心 Tick 热路径与指标滚动窗口均采用原始类型环形数组（`double[]` / `long[]`），避免热路径装箱与 GC 抖动；`alpharsix-engine` 与 `alpharsix-indicator` 均保持纯 Java 25、零 Spring/AI/网络 IO 依赖。
* **AI 识别与编排栈（仅限独立模块 `alpharsix-ai`，严禁侵入 `alpharsix-engine` / `alpharsix-indicator`）**：
  * **Spring AI Alibaba 2.1.0.1**（`com.alibaba.cloud.ai:spring-ai-alibaba-bom:2.1.0.1`、`spring-ai-alibaba-extensions-bom:2.1.0.1`、`spring-ai-alibaba-dashscope`、`spring-ai-alibaba-graph-core`）：提供 DashScope 客户端与 StateGraph 工作流。模型由 AI 配置按需创建，Mock 启动无需模型凭证。
  * **LangChain4j**（`dev.langchain4j:langchain4j-bom:1.24.1`、`langchain4j`、`langchain4j-open-ai`、`langchain4j-ollama`）：负责声明式强类型 `AiServices` Structured Output（直接映射 Java 25 `record`）、`@Tool` 特征/日历查询工具调用、轻量 RAG 相似历史形态检索，以及 DeepSeek / OpenAI / 本地 Ollama 异构模型路由。
* **核心基础依赖**：`Jackson 2.18.2`（YAML/JSON 序列化）、`SLF4J + Logback`、`JUnit 6`（`JUnit Jupiter`，由 Spring Boot 4.2 BOM 托管，用于单元测试与前缀不变性零未来函数校验）+ `JaCoCo 0.8.16`（覆盖率报告）；可选持久化扩展支持 JDBC（`PostgreSQL 42.7.5`）。
* **容器与编排**：多阶段 `alpharsix/Dockerfile`（`maven:3.9-eclipse-temurin-25` 编译测试 → `eclipse-temurin:25-jre` 轻量运行）+ `docker-compose.yml`（统一编排 `alpharsix-admin` 管理服务、`alpharsix-dashboard` Vue 3 + Nginx 后台、`alpharsix-lab` 离线回测容器与可选 `postgres` 16 容器）。
* **前端后台管理系统（`alpharsix-web/`）**：基于 **Vue 3 + TypeScript + Vite 8 + Vue Router 5 + Pinia 4 + Element Plus + ECharts 5** 构建 **17 模块企业级后台管理系统**（Apple HIG 暗黑/浅色双主题），经多阶段 `alpharsix-web/Dockerfile`（`node:24-alpine` 打包分包 → `nginx:alpine` 托管，100% 离线零 CDN 依赖），通过 Nginx `/api/` 反向代理及无缓冲 `/api/stream/events` SSE 代理对接Java 25 `alpharsix-server`（Spring Boot 4.2.0 MVC + 虚拟线程，仅绑本机 `127.0.0.1:8089`，支持可选 `ADMIN_API_TOKEN` / `MT5_BRIDGE_TOKEN` 鉴权与 Quartz 定时准实时刷新）。

* **在线控制面**由 `alpharsix-server` 启动。Spring MVC、Jackson 3、Actuator 和 OpenAPI 位于在线模块。离线 CLI 通过 `alpharsix-lab.jar` 启动，既有 AI 与 YAML 组件使用 Jackson 2。
* **Web 协议**保留既有方法、路径和业务载荷字段。管理端 JSON 使用 `{code,message,data,traceId,timestamp}`。SSE、ZIP 下载、K 线直推、Tester Agent 和自动归档沿用原协议。新版 MT5 桥接通过 `X-MT5-Control-Protocol: 2` 协商开关确认协议，旧版 JSON 心跳保留遥测。Swagger UI 与健康探活位于本机 `:8089/swagger-ui.html` 与 `:8089/actuator/health`。
* **独立 MT5 测试器实时净值与原件**：接入 `AlpharsixBacktestCurve.mqh` 的本机单次回测可选采集模拟账户余额和净值，经 `FILE_COMMON` 与 Windows Tester Agent 按任务、序号分批上送，模拟时间通过 `BrokerTimeConverter` 转 UTC。任务页按游标读取并绘制余额、净值，断线后补传。网页发起的普通、前向、优化任务保留 MT5 原始报告、实际使用的 `.set` 与已生成的图表，保存原文件名和 SHA-256。归档可同时提供采样曲线 CSV，历史存档继续使用现有导出。相关路由为 `POST /api/mt5/backtest/agent/jobs/{jobId}/curve`、`GET /api/mt5/backtest/jobs/{jobId}/curve`、`GET /api/mt5/backtest/jobs/{jobId}/files`、`GET /api/mt5/backtest/jobs/{jobId}/files/{fileId}`。
* **可选 PostgreSQL**由 `ALPHARSIX_DB_ENABLED=true` 与 `ALPHARSIX_DB_URL`、`ALPHARSIX_DB_USER`、`ALPHARSIX_DB_PASSWORD` 启用。Flyway 从打包的 `alpharsix/server/src/main/resources/db/schema.sql` 建立 8 张基线表，再执行普通库的 `db/migration/` 增量。在线探活复用 HikariCP 和 `JdbcClient`。

#### 2.2.1 本机与远程访问迁移

* Nginx 默认监听 `127.0.0.1:8088`，Java 默认监听 `127.0.0.1:8089`。仅配置域名或转发端口时，本机模式仍拒绝远程主机名与非回环来源。`GET /actuator/health` 仅返回汇总状态供探活。
* 远程访问需显式设置 `ALPHARSIX_REMOTE_ACCESS=true`，同时配置不同的 `ADMIN_API_TOKEN` 和 `VIEWER_API_TOKEN`。用单独的 HTTPS 反向代理将域名转发到宿主机 `127.0.0.1:8088`。外层代理应限定访问域名，向上游设置该固定外部 `Host`，传递 `Authorization` 和 `X-MT5-Bridge-Token` 请求头，并关闭 SSE 缓冲。两个应用监听端口保持回环绑定。外层代理访问日志应省略查询参数及鉴权头。
* 浏览器打开看板时可按登录提示使用 `viewer` 或 `admin` 及对应令牌。查看账户可读取看板数据、SSE 和只读监控，配置、运维与写入接口由管理账户访问。API 客户端继续通过 `Authorization: Bearer` 提交对应令牌。删除浏览器曾保存的 `alpharsix_admin_token`，并轮换曾用于 SSE URL 的管理令牌。
* 远程 MT5 心跳、行情上报及 Tester Agent 请求必须发送独立的 `X-MT5-Bridge-Token`。Compose 可通过 `MT5_BRIDGE_TOKEN` 为这些客户端配置桥接角色凭据。令牌与查看、管理凭据各自独立。

### 2.3 模块目录结构

AlphaRsiX 工作区包含三个并列工程，项目级文档和脚本集中在工作区根目录。参见 [目录与源码归属](v3.0/05-AlphaRsiX-工程目录与重构边界.md)。

```text
AlphaRsiX/
├── alpharsix/               Java 25 主工程（含主工程 pom.xml）
│   ├── common/              公共模型和 SPI
│   ├── engine/              行情识别
│   ├── indicator/           技术指标和提醒
│   ├── backtest/            数据适配、离线回测 CLI、MT5 领域与通知
│   ├── server/              应用服务、REST/SSE 和数据库资源
│   ├── extensions/          AI 扩展
│   ├── contracts/           接口契约和样例
│   └── test-fixtures/       隔离测试的固定配置
├── alpharsix-web/           Vue 和 Nginx
├── alpharsix-rsi-agent/     可选本机 Python α-Rsi 离线协处理器
├── docs/                    Phase 1 与 v3.0 设计文档
├── scripts/                 Windows、WSL、监控与 MT5 工具
├── config/                  运行配置
├── data/ · output/          本机行情和运行产物
└── docker-compose.yml · README.md · AGENTS.md
```

主工程 POM 位于 `alpharsix/pom.xml`，聚合六个标准 Maven 模块。运行配置与隔离测试配置分别存放于 `config/` 和 `alpharsix/test-fixtures/config/`。完整目录与边界说明见 [05 工程目录与重构边界](v3.0/05-AlphaRsiX-工程目录与重构边界.md)。

<details>
<summary>迁移前的 v2.2 目录及职责说明（仅供历史对照）</summary>

```text
market-alpharsix-web/
├── pom.xml                                  # Parent POM (Java 25 LTS + Spring AI Alibaba 2.1.0.1 & LangChain4j BOM，6 模块)
├── Dockerfile                               # 多阶段构建：Temurin 25 JDK 编译测试 -> Temurin 25 JRE 运行
├── docker-compose.yml                       # 一键编排：alpharsix-admin / alpharsix-dashboard(Vue 3+Nginx) / alpharsix-lab / 可选 postgres
├── .dockerignore
├── .env.example                             # 环境变量模板（数据目录挂载 / API Key / PostgreSQL）
├── AGENTS.md                                # 工程开发与防跑偏约束指南
├── docs/phase1-requirements-design.md       # 唯一规格说明书 (v2.2)
├── config/                                  # 9 份 YAML 配置文件（统一纳入 ConfigHistoryService 版本快照与回滚）
│   ├── instruments.yaml                     # 12 个主流外汇与贵金属 InstrumentSpec 定义
│   ├── alpharsix-engine-default.yaml           # MICRO + M5~D1 默认参数与三层继承覆写
│   ├── indicators-default.yaml              # EMA/MACD/RSI/KDJ/BOLL/VPVR/关键位/订单流参数与 11 项实时提醒开关
│   ├── ai-advisor-default.yaml              # DashScope/OpenAI/DeepSeek/Ollama 多模型档案库、路由与缓存策略
│   ├── scheduler-default.yaml               # Quartz 2.5.0 定时行情同步与三盘前瞻调度配置
│   ├── kline-datasources.yaml               # 多 K 线数据源优先级与健康故障自动切换配置
│   ├── external-sources.yaml                # 外部接口中心（宏观/日历/代理/钉钉飞书企微/Telegram/SMTP 通知通道）
│   ├── custom-alerts.yaml                   # 用户自定义价位/共振/切态/熔断解除预警规则
│   └── mt5-strategies.yaml                  # 本机 MT5 策略 MagicNumber 映射、全局/单策略开关与日亏保护配置
├── sql/                                     # 持久化表结构蓝图（PostgreSQL / Standard SQL DDL）
│   └── schema.sql                           # 8张核心结构化表定义（含 t_ai_assessment）
├── alpharsix-common/                           # 零外部依赖：数据模型、枚举、全周期与 6 大 SPI 扩展契约
│   └── src/main/java/com/quant/alpharsix/common/
│       ├── enums/                           # AssetClass, InstrumentProfile, Timeframe, MarketAlpharsix, MarketDirection, StrategyBias, HaltAction, SourceCategory, BrokerTimeZoneMode, DailyRolloverMode
│       ├── model/                           # InstrumentSpec, EngineRunMeta, NormalizedTick, Bar, CalendarEvent, AlpharsixSegment, TimeframeAlpharsixState, MultiTimeframeSnapshot, AlpharsixEvent, AiAlpharsixAssessment, AiNewsImpact, DataQualityStats, IndicatorSnapshot, AlertSignal, VolumeProfileSnapshot, VolumeProfileBin, KeyLevelItem, KeyLevelZone, KeyLevelsSnapshot, OrderFlowBarSnapshot
│       └── spi/                             # MultiTimeframeAlpharsixDetector, MarketDataFeed, AlpharsixClassifier, AlpharsixEventPublisher, AiAlpharsixAdvisor, AlertNotifier, StrategyRouter
├── alpharsix-engine/                           # 纯Java 25核心识别引擎（零Spring/零AI/零网络IO，严禁依赖 backtest/ai/indicator）
│   └── src/main/java/com/quant/alpharsix/engine/
│       ├── config/                          # AlpharsixEngineConfig, MicroAlpharsixConfig, BarAlpharsixConfig, ProfileOverride
│       ├── buffer/                          # PrimitiveTickRingBuffer, MultiTimeframeBarAggregator, SecondGridSampler, RollingMedianWindow
│       ├── feature/                         # VolatilityRatioCalc, EfficiencyRatioCalc, TickRateZScoreCalc, SpreadRatioCalc, BocpdDetector, AdxDmiCalc, ChoppinessCalc, MicroFeatureSnapshot, BarFeatureSnapshot
│       ├── fsm/                             # MicroAlpharsixStateMachine, BarAlpharsixStateMachine
│       └── detector/                        # MicroAlpharsixDetector, BarAlpharsixDetector, DefaultMultiTimeframeEngine
├── alpharsix-indicator/                        # 纯Java 25严格因果流式技术指标与实时提醒引擎（仅依赖 alpharsix-common，零IO/零Spring）
│   └── src/main/java/com/quant/alpharsix/indicator/
│       ├── config/                          # IndicatorConfig (EMA/MACD/RSI/KDJ/BOLL/VolumeProfile/KeyLevels/OrderFlow/Alerts)
│       ├── calc/                            # TimeframeIndicatorTracker (8大指标 + NY日切VWAP + 滚动VPVR), KeyLevelCalculator, OrderFlowTracker
│       ├── alert/                           # AlertRuleEvaluator (11类提醒规则 + HALT静默 + 冷却去重 + 行情状态共振过滤)
│       └── StreamingIndicatorEngine.java    # 单品种全8周期流式指标与 AlertNotifier SPI 调度总入口
├── alpharsix-ai/                               # AI认知辅助识别模块（Spring AI Alibaba 2.1.0.1 + LangChain4j，双速解耦）
│   └── src/main/java/com/quant/alpharsix/ai/
│       ├── config/                          # AiAdvisorConfig, AiSecretStore, AiTaskType, DashScopeProperties, LangChain4jModelFactory
│       ├── mask/                            # TemporalPromptMasker (去公历日期/去绝对价，防回测未来泄露)
│       ├── service/                         # AlpharsixStructuredAiService (LangChain4j AiServices), MarketFeatureTools (@Tool)
│       ├── graph/                           # AlpharsixAnalysisGraphWorkflow (Spring AI Alibaba 2.1.0.1 StateGraph 多节点研判图)
│       ├── rag/                             # HistoricalPatternMemoryStore (IS实证相似形态统计RAG)
│       ├── cache/                           # DeterministicAiResponseCache (SHA-256 缓存，回测可复现零重复Token)
│       └── advisor/                         # HybridAiAlpharsixAdvisor (实现 AiAlpharsixAdvisor SPI，含超时降级与HALT红线锁)
├── alpharsix-backtest/                         # 离线评估、独立信号检验、共享后台领域服务、JDBC 落库与前端导出
│   └── src/main/java/com/quant/alpharsix/backtest/
│       ├── admin/                           # AdminEventBus（领域事件）, Mt5StrategyControlService (实现 StrategyRouter SPI), ConfigHistoryService, CustomAlertService, ChartNotesService, RunComparisonService, SessionBriefingService, InMemoryLogBufferAppender
│       ├── datasource/                      # ExternalDataSourceHub, KlineDataSourceManager, KlineDataSourceAdapters, OutboundHttpClientFactory
│       ├── scheduler/                       # LiveMarketSyncScheduler (Quartz 2.5.0), LiveMarketSyncJob, DataSourceHealthCheckJob, SessionBriefingJob, SchedulerConfig
│       ├── loader/                          # Mt5CsvTickFeed, SyntheticTickFeed, HistoricalBarCsvReader, BrokerTimeConverter, NewsCalendarCsvReader, EconomicCalendarService, CalendarImpactBaseline, MacroFactorService, DataFileInspector, InstrumentRegistry, EngineConfigLoader, IndicatorConfigLoader, WebhookAlertNotifier, SimpleSmtpClient
│       ├── labeler/                         # CompactEvalSeries (原始类型SoA零装箱缓冲), MicroGroundTruthLabeler, BarGroundTruthLabeler
│       ├── signal/                          # ForwardSeparationAnalyzer, HaltToxicityAnalyzer, StandardHorizonSignalProbe, UnconditionalBaseline, PnlConverter
│       ├── metrics/                         # ConfusionMatrix, EpisodeLagAnalyzer, FlipRateAnalyzer, SessionSlicer, StatSignificanceCalc, AcceptanceEvaluator, AlertQualityEvaluator, CrossSymbolAnalyticsCalculator, EmpiricalRagBuilder, AiAttributionAnalyzer
│       ├── report/                          # MarkdownReportWriter, MultiSymbolSummaryWriter, DashboardDataExporter, TimelineCsvExporter, JdbcPersistenceExporter
│       ├── SymbolBacktestPipeline.java      # 单品种全8周期行情识别+指标计算+评估流式管线
│       ├── BatchExperimentRunner.java       # 批量参数网格 / 多品种并行评估入口
│       └── BacktestRunner.java              # 离线回测命令行入口（支持 --ai-mode / --db-url）
├── scripts/                                 # 运维与外部桥接脚本
│   ├── sync_recent_klines.py                # 免费公网近 2 小时 K 线与预热种子同步脚本
│   ├── restart-dev.{ps1,cmd,sh}             # 本地开发一键重启脚本
│   └── mql5/                                # 本机 Windows MT5 零 DLL 桥接脚本 (AlpharsixBridgeEA.mq5, AlpharsixSwitchClient.mqh, README.md)
├── alpharsix-server/                   # Spring Boot 4.2.0 REST/SSE、虚拟线程、Quartz 与 MT5 控制面
└── alpharsix-web/                              # Vue 3 + TypeScript + Vite 8 + Element Plus + ECharts 5 18 主路由 6 域三级后台管理系统（离线零CDN，深浅双主题）
    ├── Dockerfile                           # 多阶段构建：node:24-alpine -> nginx:alpine
    ├── nginx.conf                           # SPA history fallback + /data/ 映射 + /api/ 与无缓冲 SSE /api/stream/events 反代至 127.0.0.1:8089
    └── src/
        ├── api/                             # 统一 REST & JSON 数据客户端（含 BJT UTC+8 格式化与 MICRO->M1 展示映射）
        ├── stores/                          # Pinia 全局状态库 (alpharsixStore: SSE 实时推流、MT5 盈亏与开关状态、宏观风向缓存、LIVE 轮询、提醒中心; themeStore: 深浅主题)
        ├── router/                          # Vue Router 5 懒加载路由 (17 原有 + /research 共 18 主路由，通过 ?tab= 映射三级子视图)
        ├── layout/                          # AdminLayout (6 大域可折叠三级 el-menu / 三级动态面包屑 / TagsView 多页签 / Ctrl+K 全局搜索 / 瘦身顶栏状态胶囊与提醒·AI 双抽屉)
        ├── config/                          # adminMenu.ts (三级菜单单一真源配置、面包屑解析、Ctrl+K 索引)
        ├── composables/                     # useECharts, usePolling, useUrlTab (Tab 与 URL query 双向同步), latestRequest
        ├── components/                      # AdminPageHeader, MacroWindBar, SessionBriefingPanel, CrossSymbolRadarPanel, CustomAlertDialog, MultiTfSplitModal, chart/, external-sources/, mt5-backtest/, ai-center/, alerts/
        └── views/                           # Dashboard, Mt5Trading, Mt5Backtest, IntelBriefing, Matrix, Chart, Indicators, Calendar, Alerts, Scorecard, Research, Tasks, RunReplay, DataFiles, ExternalSources, Instruments, EngineConfig, AiCenter, System
```

</details>

---

## 3. 核心数据模型与接口契约（`alpharsix-common`）

### 3.1 品种规格元数据（`InstrumentSpec`）
```java
public record InstrumentSpec(
    String symbol,                       // 如 "XAUUSD", "EURUSD", "USDJPY", "GBPJPY"
    AssetClass assetClass,               // METAL / FX_MAJOR / FX_CROSS
    InstrumentProfile profile,           // HIGH_BETA_METAL / HIGH_BETA_CROSS / LIQUID_MAJOR / MEAN_REVERTING_CROSS
    String baseCurrency,                 // 如 "XAU", "EUR", "USD", "GBP"
    String quoteCurrency,                // 如 "USD", "JPY", "GBP"
    List<String> affectedNewsCurrencies, // 触发新闻黑窗的币种，如 XAUUSD->["USD"], GBPJPY->["GBP","JPY"]
    double pipSize,                      // 标准大点（与CSV小数位解耦！EURUSD=0.0001, USDJPY=0.01, XAUUSD=0.10）
    double contractSize,                 // 1标准手合约单位（FX=100_000, XAUUSD=100, XAGUSD=5_000）
    double quoteToUsdFallbackRate,       // 非USD报价交叉盘折算USD参考汇率
    double commissionPerLotUsd,          // 标准ECN双边手续费（默认 7.0 USD/标准手）
    double maxAbsoluteSpreadPips,        // 点差硬熔断绝对上限（如 XAUUSD=8.0 pips, EURUSD=2.5 pips, GBPJPY=4.5 pips）
    double defaultSlippageNormalPips,    // 常态单边滑点（如 XAUUSD=3.0 pips, EURUSD=0.3 pips）
    double defaultSlippageStressPips     // 恶劣单边滑点（如 XAUUSD=6.0 pips, EURUSD=0.6 pips）
) {
    public double priceEpsilon() {
        return pipSize * 0.1;
    }
}
```

### 3.2 统一标准 Tick、通用 K 线、运行批次与状态闭区间模型
```java
public record EngineRunMeta(
    String runId,              // 唯一批次ID（如 "run_20261210_195000_a1b2"）
    String mode,               // "BACKTEST" / "LIVE"
    String engineVersion,      // 引擎语义版本号，如 "1.0.0"
    String configHash,         // 配置文件 SHA-256 摘要（确保版本可对比可审计）
    String configJson,         // 完整配置快照 JSON
    long createdAtUtcMs
) {}

public record NormalizedTick(
    String sourceId,           // 行情源标识（一期固定 "MT5_CSV"，二期多源区分如 "CTRADER_LIVE"）
    String symbol,
    long utcTimestampMs,       // 严格 UTC 毫秒时间戳
    double bid,
    double ask,
    double mid,                // (bid + ask) * 0.5
    double spreadPrice,        // ask - bid
    double spreadPips,         // spreadPrice / instrumentSpec.pipSize
    double rawTickSize,        // 数据源原始最小变动单位（仅数据体检，严禁缩放阈值）
    double lastPrice,          // 预留：商业期货/加密源最新成交价，零售源填 0.0
    double tradeVolume         // 预留：商业期货真实成交量，零售源填 0.0
) {}

public record Bar(
    String sourceId,
    String symbol,
    Timeframe timeframe,       // M1 / M5 / M10 / M15 / M30 / H1 / H4 / D1
    long openTimeUtcMs,        // Bar 起始 UTC 毫秒（严格对齐周期边界）
    long closeTimeUtcMs,       // Bar 理论收盘 UTC 毫秒
    double open,
    double high,
    double low,
    double close,
    long tickCount,            // 本根 Bar 内聚合的有效 Tick 数
    boolean closed             // true=已收盘固化 Bar，false=盘中实时更新中
) {}

/** 状态连续闭区间模型：供前端直接渲染K线背景色带、评估器做片段召回与滞后统计 */
public record AlpharsixSegment(
    String runId,
    String symbol,
    Timeframe timeframe,
    MarketAlpharsix alpharsix,
    MarketDirection direction,
    long startUtcMs,
    long endUtcMs,             // 实时进行中区间填最新时间戳或 0
    long durationSec,
    int barCount,
    double entryMid,
    double exitMid,
    double mfeAtr,             // 区间内最大顺向冲程 (ATR 归一化，离线复盘回填)
    double maeAtr              // 区间内最大逆向偏移 (ATR 归一化，离线复盘回填)
) {}

/** 完整财经日历事件区间模型 */
public record CalendarEvent(
    String eventId,
    String currency,
    String country,
    String importance,         // HIGH / MEDIUM / LOW
    String eventName,
    long eventUtcMs,
    long blackoutStartUtcMs,   // eventUtcMs - blackoutBeforeSec * 1000
    long blackoutEndUtcMs,     // eventUtcMs + blackoutAfterSec * 1000
    String actual,             // 可选：实值（二期超预期冲击扩展）
    String forecast,
    String previous
) {}
```

### 3.3 核心枚举与全周期前端快照契约
1. **`Timeframe`**：`MICRO`、`M5`、`M10`、`M15`、`M30`、`H1`、`H4`、`D1`（另内置 `M1` 仅作内部聚合与图表基础周期）。
2. **`MarketAlpharsix`** 与 **`StrategyBias`**：

| `MarketAlpharsix` | 业务含义 | `StrategyBias` | 前端标准色板 |
| :--- | :--- | :--- | :--- |
| `HIGH_VOL_TREND` | 高能单边爆发 | `TREND_FOLLOWING` | 绿色（多偏翠绿 / 空偏深红绿标方向箭头） |
| `HIGH_VOL_CHOP` | 高波洗盘 / 扫损 | `MEAN_REVERSION` | 橙色 |
| `NORMAL_MOMENTUM` | 常规有序动量 | `MOMENTUM_STANDARD` | 蓝色 |
| `LOW_VOL_RANGE` | 低波窄幅盘整 | `FLAT_STANDBY` | 灰色 |
| `HALT` | 执行熔断（扩点差/新闻/冷启动/休市保护） | `HALT_NO_ENTRY` | 红色警示 |

3. **`MarketDirection`**：`BULLISH`（偏多 `▲`）、`BEARISH`（偏空 `▼`）、`NEUTRAL`（中性 `—`）。
4. **`HaltAction`**：`NONE`、`BLOCK_NEW_ENTRY`（一期默认）、`CLOSE_OPEN_POSITIONS`（二期预留）。
5. **单周期状态与全周期聚合快照（直接面向前端展示页面）**：
```java
public record TimeframeAlpharsixState(
    Timeframe timeframe,
    MarketAlpharsix alpharsix,           // 当前周期 5 状态
    MarketDirection direction,     // BULLISH / BEARISH / NEUTRAL（前端展示方向箭头）
    StrategyBias recommendedBias,
    double confidence,             // 0.0 ~ 1.0
    boolean warmupComplete,        // 该周期是否已完成冷启动预热
    boolean barConfirmed,          // true=基于收盘Bar确认，false=盘中实时推演
    long alpharsixSinceUtcMs,         // 当前状态持续起始时间（前端展示已持续时长）
    double atrRatio,               // 稳健波动率扩张比 R_ATR（抗尖峰与分母塌陷）
    double volPercentile,          // 滚动波动率百分位排名 [0, 1]（跨品种肥尾自适应标尺）
    double efficiencyRatio,        // 效率系数 ER（MICRO取ER_30s，Bar级取ER_10）
    double rangePosition,          // 当前价在参考通道中的相对位置 Pos ∈ [0, 1]（突破/回归定位）
    double adx,                    // Bar级 ADX(14)（MICRO填 NaN）
    double choppinessIndex,        // Bar级 CHOP(14)（MICRO填 NaN）
    double extraScore,             // MICRO为 BOCPD P_cp，Bar级为影线扫损比 WickRatio
    String reasonCode              // 最近一次切态原因码
) {}

public record MultiTimeframeSnapshot(
    String symbol,
    long utcTimestampMs,
    double latestMid,
    double spreadPips,
    boolean executionHaltActive,                        // 全局执行熔断徽章（新闻/扩点差/休市保护）
    String haltReason,                                  // 非熔断时为 null
    Map<Timeframe, TimeframeAlpharsixState> states,        // 全套 8 个周期状态明细
    int microAlignmentScore,                            // L1+短周期共振 (-100 ~ +100): MICRO, M5, M10
    int intradayAlignmentScore,                         // L2日内共振 (-100 ~ +100): M15, M30, H1
    int macroAlignmentScore,                            // L3宏观共振 (-100 ~ +100): H4, D1
    int overallAlignmentScore,                          // 全周期加权方向一致性 (-100 ~ +100)
    String summaryBadge                                 // 前端一句话摘要，如 "宏观偏多 · 日内震荡 · 微观向上爆发"
) {}
```

### 3.4 严格因果全周期流式接口与可插拔 SPI 契约
```java
public interface MultiTimeframeAlpharsixDetector {
    InstrumentSpec instrumentSpec();

    /** 严格因果逐笔处理 Tick，返回本笔 Tick 触发的所有周期状态变更事件（可为空列表） */
    List<AlpharsixEvent> onTick(NormalizedTick tick);

    /** 可选：预热阶段注入历史已收盘 K 线（如启动前数周的 H4/D1 历史 Bar，严格早于首笔 Tick） */
    void seedHistoricalBar(Bar historicalBar);

    /** 外部推送当前是否处于关联币种高危新闻黑窗 */
    void updateNewsBlackout(long utcTimestampMs, boolean active, String eventName);

    /** 获取当前最新全周期全景快照（前端大屏 / 定时落盘核心数据源） */
    MultiTimeframeSnapshot currentSnapshot();

    /** 获取指定周期当前状态 */
    TimeframeAlpharsixState currentState(Timeframe timeframe);

    /** 休市重开或二期切源时重置短周期窗口 */
    void resetShortWindows(long utcNowMs, String reason);
}

/** 扩展点 1：行情源适配 SPI（一期实现 Mt5CsvTickFeed，二期无缝插拔 cTrader/WS/商业源） */
public interface MarketDataFeed extends AutoCloseable {
    String sourceId();
    SourceCategory category();
    void streamTicks(java.util.function.Consumer<NormalizedTick> consumer);
}

/** 扩展点 2：分类器插件 SPI（一期实现 RuleBasedFsmClassifier，二期支持 ONNX/ML 模型同台 A/B 对比） */
public interface AlpharsixClassifier<F> {
    String classifierId();
    TimeframeAlpharsixState classify(F featureSnapshot, TimeframeAlpharsixState previousState);
}

/** 扩展点 3：结果发布 SPI（一期实现内存/CSV/JSON 导出器，二期插拔 Netty TCP / WS 大屏 / 异步写库） */
public interface AlpharsixEventPublisher extends AutoCloseable {
    void onAlpharsixEvent(AlpharsixEvent event);
    void onSegmentClosed(AlpharsixSegment segment);
    void onSnapshot(MultiTimeframeSnapshot snapshot);
}

/** 扩展点 4：AI 认知辅助研判 SPI（一期由 alpharsix-ai 基于 Spring AI Alibaba 2.1.0.1 + LangChain4j 实现；单测注入 Mock） */
public interface AiAlpharsixAdvisor {
    String advisorId();
    /** 对灰区切态或高周期收盘进行结构化二次复核（输入须先经时间/绝对价脱敏） */
    AiAlpharsixAssessment assessAlpharsix(MultiTimeframeSnapshot snapshot, Timeframe targetTimeframe, List<Bar> recentNormalizedBars);
    /** 对宏观财经新闻/预期差进行语义冲击评估 */
    AiNewsImpact evaluateNewsImpact(CalendarEvent event, InstrumentSpec instrument);
}

/** AI 结构化行情研判结果（LangChain4j AiServices Structured Output 强类型映射） */
public record AiAlpharsixAssessment(
    String symbol,
    Timeframe timeframe,
    long utcTimestampMs,
    String provider,               // "dashscope" / "openai" / "ollama" / "mock"
    String model,                  // 如 "qwen-plus", "qwen-max", "deepseek-chat"
    String inputHash,              // SHA-256 脱敏输入指纹（确定性缓存主键）
    MarketAlpharsix aiAlpharsix,
    MarketDirection aiDirection,
    double aiConfidence,           // 0.0 ~ 1.0
    boolean agreeWithQuant,        // 是否认同量化引擎当前判定
    boolean vetoRecommended,       // 灰区否决建议（仅可降级假信号，严禁解除 HALT）
    List<String> keyPatterns,      // 如 ["流动性扫损假突破", "H1/M15多周期共振"]
    String reasoningSummary,       // 面向前端展示的中文简短研判理由
    long latencyMs,
    boolean fromCache
) {}

/** AI 财经新闻语义冲击评估结果 */
public record AiNewsImpact(
    String eventId,
    String symbol,
    String severity,               // EXTREME / HIGH / MEDIUM / LOW
    int recommendedBlackoutBeforeSec,
    int recommendedBlackoutAfterSec,
    MarketDirection macroBias,     // 鹰派/鸽派偏向提示
    String impactSummary
) {}

/** 扩展点 5：下游策略消费路由 SPI（完全解耦识别引擎与具体 EA 策略；已由 Mt5StrategyControlService 实现启停门控联动，二期平滑升级 Netty 实盘路由） */
public interface StrategyRouter {
    void onMultiTimeframeUpdate(MultiTimeframeSnapshot snapshot, List<AlpharsixEvent> events);
}

/** 扩展点 6：实时技术指标提醒投递 SPI（一期内置站内 alerts_live.json 与 WebhookAlertNotifier 钉钉/飞书/自定义推送） */
public interface AlertNotifier {
    String notifierId();
    void notifyAlert(AlertSignal signal);
}

/** 严格因果技术指标单周期快照（由 alpharsix-indicator 随每根收盘 Bar 增量产出） */
public record IndicatorSnapshot(
    String symbol, Timeframe timeframe, long utcTimestampMs,
    double closePrice, double volume, double volumeRatio,
    double ema9, double ema21, double ema55, double ema200, String emaAlignment,
    double macdLine, double macdSignal, double macdHist,
    double rsi14, double kdjK, double kdjD, double kdjJ,
    double bollUpper, double bollMid, double bollLower, double bollWidthPct, boolean bollSqueeze,
    double vwap, double pocPrice, double vahPrice, double valPrice, boolean warmedUp
) {}

/** 滚动成交量分布 VPVR（POC / VAH / VAL 与价格分箱柱状分布） */
public record VolumeProfileBin(double priceLow, double priceHigh, double priceMid, double totalVolume, double buyVolume, double sellVolume) {}
public record VolumeProfileSnapshot(double pocPrice, double vahPrice, double valPrice, double totalVolume, String volumeSource, List<VolumeProfileBin> bins) {}

/** 实时技术指标提醒信号（携带并发 MarketAlpharsix 状态与顺势共振标记） */
public record AlertSignal(
    String alertId, String symbol, Timeframe timeframe, long utcTimestampMs,
    String alertType, String category, String severity, MarketDirection direction,
    double triggerPrice, MarketAlpharsix alpharsixContext, boolean alpharsixAligned,
    String title, String message
) {}
```

### 3.5 冷热分层存储与 8 张核心持久化表蓝图（`alpharsix/server/src/main/resources/db/schema.sql`）
第一阶段默认以**纯流式文件 + 标准化 JSON/CSV**运行。PostgreSQL 可选归档以以下 8 张核心表为基线。普通库 V3 记录批次输入、规格快照、K 线版本和 AI 使用，并将 IS 与 OOS 一同归档。普通库 V4 支持直接配置的 Webhook URL 加密。历史输入缺少证据时保留未知标记。

* **高频原始 Tick（冷/流式层）**：严禁写入 MySQL/PostgreSQL；一期使用压缩 CSV / Parquet，二期实盘落盘使用 **QuestDB / ClickHouse / TimescaleDB** 或按日滚动 Parquet。
* **低频结构化存储基线（PostgreSQL，8 张表）**：

| 表名 | 业务职责 | 核心主键 / 索引 |
| :--- | :--- | :--- |
| `t_instrument_spec` | 外汇与贵金属品种规格配置 | PK: `symbol` |
| `t_engine_run` | 运行批次、引擎版本、配置哈希与参数 JSON 快照 | PK: `run_id` |
| `t_market_bar` | 全周期聚合 K 线（仅存 `M1 ~ D1`，避免存 Tick） | PK: `(source_id, symbol, timeframe, open_time_utc)` |
| `t_alpharsix_segment` | 状态连续闭区间（直接服务前端背景色带与片段统计） | IDX: `(run_id, symbol, timeframe, start_utc_ms)` |
| `t_alpharsix_event` | 状态切换审计事件表（含特征 JSON 快照与 `source_id`） | IDX: `(run_id, symbol, timeframe, utc_ts)` |
| `t_eval_metric` | 分品种 × 分周期 × 样本内外准确率与红线评分表 | PK: `(run_id, symbol, timeframe, split_type)` |
| `t_calendar_event` | 财经日历与黑窗区间表 | IDX: `(currency, blackout_start_utc_ms, blackout_end_utc_ms)` |
| `t_ai_assessment` | AI 认知研判记录与 SHA-256 确定性缓存表（含模型、耗时、Token、形态标签与中文理由） | PK: `input_hash`, IDX: `(run_id, symbol, timeframe, utc_ts)` |

---

## 4. 历史数据输入、全周期 K 线聚合与数据治理规范

### 4.1 MT5 Tick CSV 解析与可选历史 Bar 预热种子
* **Tick 输入**：支持单品种（`--symbol XAUUSD --tick-csv ...`）与多品种目录批跑（`--tick-dir ...`）。
* **脏数据与乱序治理**：流式逐行读取；空 `BID/ASK` 沿用上笔有效值；丢弃 `bid<=0 / ask<=0 / ask<bid` 与时间戳倒退行；允许同毫秒多条 Tick；策略尺度与 `rawTickSize` 彻底解耦；回测输出 `DataQualityStats`。
* **经纪商时区与夏令时对齐**：通过 `BrokerTimeConverter` 将服务器时间精准转换为 `utcTimestampMs`（默认 `US_DST_EET`，支持 `EU_DST_EET` / `UTC` / `FIXED_OFFSET` / `CUSTOM_ZONE_ID`）。
* **可选长周期预热种子（`--warmup-bars-dir`）**：针对 `H1`、`H4`、`D1` 需要 20 根历史 Bar 才能结束冷启动的特点，支持在回放首笔 Tick 之前注入早于起始日期的历史 K 线 CSV（严格检查 `bar.closeTimeUtcMs <= firstTickUtcMs`，杜绝未来函数）；若未提供，则由 Tick 流自然聚合满 20 根 Bar 后自动解除对应周期的预热状态。
* **免费公网准实时行情同步（零 API Key）**。`POST /api/live/sync` 通过 `KlineDataSourceManager` 调用配置的 K 线数据源（含 Yahoo Finance），并刷新全周期状态。独立脚本 `scripts/sync_recent_klines.py` 支持 `--loop-sec` 轮询与 `--trigger-api` 自动触发 `/api/live/refresh`。同步拉取所选品种的 1m K 线（默认窗口 12 小时），合成标准 `US_DST_EET` MT5 Tick CSV，并生成严格早于首笔 Tick 的 `H1/H4/D1` 预热种子。种子带缓存周期，文件通过原子替换写入 `/data/ticks` 与 `/data/warmup`。

### 4.2 全周期严格因果 K 线聚合规则（`MultiTimeframeBarAggregator`）
* 所有 K 线统一基于 `mid` 价构建 OHLC，休市无 Tick 的空时间桶**跳过不补空 Bar**。
* **时间边界对齐**：
  * `M1 / M5 / M10 / M15 / M30 / H1 / H4`：严格按 UTC 整点向下取整对齐（如 `M10` 为 `:00/:10/:20/:30/:40/:50`，`H4` 为 `00/04/08/12/16/20 UTC`）。
  * `D1`：默认采用外汇行业标准**纽约收盘日切（UTC 22:00，美夏令 UTC 21:00，可通过 `dailyRolloverMode` 配置为固定 UTC 00:00 或 NY_CLOSE）**，确保每周恰好 5 根标准外汇日线，避免周日出现 2 小时碎 K 线污染 `D1` 指标。
* **因果闭合触发**：只有当新到 Tick 时间戳跨入下一个周期桶时，上一根 Bar 才标记 `closed = true` 并触发周期收盘固化更新；当前桶内始终维护实时 `closed = false` 的进行中 Bar 供前端与实时特征推演使用。

### 4.3 休市感知、冷启动与财经日历
* **冷启动预热（按周期独立解除）**：
  * `MICRO`：满 60 分钟且满 60 根有效 M1 Bar。
  * `M5 ~ D1`：对应周期集满 `warmupBars`（默认 **20 根**有效已收盘 Bar，满足 `ATR(20)` 与 `ADX(14)` 稳定要求）。
* **休市检测（$\Delta t > 300\text{s}$）**：触发 `resetShortWindows()`，仅清空 `MICRO` 短窗/BOCPD/未闭合 M1 并开启 300s 休市保护；**完整保留 `MICRO` 的 60m 基线以及 `M5 ~ D1` 所有历史 K 线序列**。
* **财经日历**：按 `InstrumentSpec.affectedNewsCurrencies` 自动过滤高危事件，支持 A/B 组一键对比。

---

## 5. 全周期行情识别核心算法规格（`alpharsix-engine`，v1.6 精度增强版）

系统采用**双族无量纲引擎**：`L1 微观引擎（MICRO）` 追求秒级响应、抗盘口切换假脉冲与点差防毒，`L2/L3 K 线结构引擎（M5 ~ D1）` 追求低滞后趋势确认、结构清晰与跨品种肥尾自适应。

### 5.1 L1 微观引擎（`MICRO`: S30 ~ M5）
按 1 秒等距时间栅格采样防 Tick 密集偏置，所有分母受 $\epsilon_{\text{price}} = 0.1 \times \text{pipSize}$ 保护：

1. **稳健波动率扩张比与滚动分位数（解决盘口分母塌陷 & 新闻后分母虚胖）**
   * **稳健长期基线 $\text{ATR}_{\text{base}}$**：改用过去 60 根有效 M1 TR 的**中位数** $\text{Median}_{60}(\text{TR}_{M1})$（免疫单根 CPI/NFP 巨阳线污染分母），并叠加 `H1` 长期波动缩放下限托底（消除亚盘切欧/美盘时的分母塌陷）：
     $$\text{ATR}_{\text{base}} = \max\left(\text{Median}_{60}(\text{TR}_{M1}),\ \alpha_{\text{floor}} \cdot \frac{\text{ATR}_{H1}(20)}{\sqrt{60}},\ \epsilon_{\text{price}}\right)$$
     （默认 $\alpha_{\text{floor}} = 0.50$；`H1` 尚未预热完成时退化为 $\max(\text{Median}_{60}(\text{TR}_{M1}), \epsilon_{\text{price}})$）。
   * **中观比值**：$R_{\text{ATR}} = \text{ATR}_{M1}^{\text{live}}(5) / \text{ATR}_{\text{base}}$（含当前未闭合 M1 实时 Provisional TR）。
   * **微观比值**：$R_{\text{micro}} = \text{Range}_{30s} / \max(\text{Median}_{30m}(\text{Range}_{30s}),\ 0.5 \cdot \text{ATR}_{\text{base}} / \sqrt{2},\ \epsilon_{\text{price}})$（1s 栅格 1800 桶 + 基线托底）。
   * **滚动波动率百分位 `volPercentile`**：当前 $\text{ATR}_{M1}^{\text{live}}(5)$ 在过去 **24 小时（1440 根 M1）**历史序列中的百分位排名 $\in [0, 1]$，消除不同品种肥尾差异。
2. **双尺度效率系数、极值回撤守卫与区间位置（防扫损见顶误判 + 修正 `CHOP` 方向）**
   * 1 秒栅格 $\text{ER}_{30s}$ 与 $\text{ER}_{5m}$；30 秒客观方向 $d_{30s} = \text{sign}(\text{mid}(t) - \text{mid}(t - 30\text{s}))$。
   * **极值回撤比（Pullback Guard, $\text{PB}_{30s}$）**：若 $d_{30s} > 0$，则 $\text{PB}_{30s} = (\text{High}_{30s} - \text{mid}(t)) / \max(\text{Range}_{30s}, \epsilon)$；若 $d_{30s} < 0$ 则对称取 $(\text{mid}(t) - \text{Low}_{30s}) / \max(\text{Range}_{30s}, \epsilon)$。确保切入 `TREND` 时价格紧贴极值推进，而非急拉回吐见顶。
   * **区间相对位置（Range Position, $\text{Pos}_W$）**：
     $$\text{Pos}_W = \frac{\text{mid}(t) - \text{Low}_W}{\max(\text{High}_W - \text{Low}_W,\ \epsilon_{\text{price}})} \in [0, 1]$$
     * $\text{Pos}_{15m}$ 用于 `HIGH_VOL_TREND` 的**15 分钟区间外沿突破确认**（多头 $> 0.80$ / 空头 $< 0.20$）；
     * $\text{Pos}_{3m}$ 用于 `HIGH_VOL_CHOP` 的**区间偏离回归方向**（$> 0.75$ 偏空回归、$< 0.25$ 偏多回归、$0.25\sim 0.75$ 中性）。
   * **2 分钟方向翻转率（Sign-Flip Rate, $F_{120s}$）**：统计过去 120 秒内（按 5 秒子段共 24 段）相邻子段方向翻转的次数占比 $\in [0, 1]$，用于提前识别持续性拉锯洗盘环境（而不必等单次 30 秒画门结束）。
3. **盘口自适应 Tick 频率异常度（$Z_{\text{tick}}$）**
   * 计算 10 秒滑动计数相对过去 30 分钟 180 个桶的 $Z_{\text{tick,30m}}$，同时对比过去 24 小时滚动基线 $Z_{\text{tick,24h}}$，取保守值 $Z_{\text{tick}} = \min(Z_{\text{tick,30m}}, Z_{\text{tick,24h}})$（24h 未满时按已有窗口），防止盘口刚开盘时因前 30 分钟冷清导致 $Z_{\text{tick}}$ 虚高。
4. **点差异常倍率**：$R_{\text{spread}} = \text{spreadPrice}(t) / \max(\text{Median}_{60m}(\text{spreadPrice}), \epsilon)$（1s 栅格 3600 桶）。
5. **在线变点检测（BOCPD）**：每 5 秒对 $\text{ATR}_{\text{base}}$ 归一化对数收益率运行 Normal-Inverse-Gamma 共轭更新（$\mu_0=0, \kappa_0=0.1, \alpha_0=1.0, \beta_0=0.5, \lambda=60, R_{\max}=120$），输出 15 秒累积变点概率 $P_{\text{cp}} = \sum_{r=0}^{2} P(r_t = r \mid x_{1:t})$。

**`MICRO` FSM 4 级优先级规则**：
1. **硬熔断 `HALT`**：未预热 / 休市保护 / 新闻黑窗 / $R_{\text{spread}} > 2.5$ / 超 `maxAbsoluteSpreadPips` 立即抢占；退出要求所有异常解除且 $R_{\text{spread}} < 1.8$、$\text{spreadPips} \le 0.85 \times \text{maxAbsoluteSpreadPips}$ 连续稳定 `15s`。
2. **最小驻留锁**：非 `HALT` 切态后 `60s` 内锁定。
3. **滞回维持**：
   * `TREND` 维持：$(R_{\text{ATR}}>1.20 \text{ 或 } R_{\text{micro}}>1.40 \text{ 或 } \text{volPct}>0.75) \land \text{ER}_{30s}>0.36 \land \text{PB}_{30s}<0.45$；
   * `CHOP` 维持：$(R_{\text{ATR}}>1.15 \text{ 或 } R_{\text{micro}}>1.30) \land (\text{ER}_{30s}<0.34 \text{ 或 } F_{120s}>0.50)$；
   * `RANGE` 维持：$(R_{\text{ATR}}<0.90 \text{ 或 } \text{volPct}<0.25) \land \text{ER}_{5m}<0.38$。
4. **切入顺序**：
   * **`HIGH_VOL_TREND`**：$(R_{\text{ATR}}>1.50 \text{ 或 } R_{\text{micro}}>2.00 \text{ 或 } P_{\text{cp}}>0.65 \text{ 或 } \text{volPct}>0.85)$ **且** $\text{ER}_{30s}>0.52$ **且** $\text{ER}_{5m}>0.35$ **且** $Z_{\text{tick}}>1.0$ **且** $\text{PB}_{30s}<0.25$ **且** 满足 15m 通道外沿确认（多头 $\text{Pos}_{15m}>0.80$ / 空头 $\text{Pos}_{15m}<0.20$）；方向由 $d_{30s}$ 输出。
   * **`HIGH_VOL_CHOP`**：$(R_{\text{ATR}}>1.35 \text{ 或 } R_{\text{micro}}>1.80 \text{ 或 } \text{volPct}>0.80)$ **且** $(\text{ER}_{30s}<0.24 \text{ 或 } (F_{120s}>0.58 \land \text{ER}_{5m}<0.28))$；方向按 $\text{Pos}_{3m}$ 回归偏离提示（$>0.75$ 提示偏空回归、`0.25~0.75` 中性、` <0.25` 提示偏多回归）。
   * **`LOW_VOL_RANGE`**：$(R_{\text{ATR}}<0.75 \text{ 或 } \text{volPct}<0.20) \land R_{\text{micro}}<0.85 \land \text{ER}_{5m}<0.30$；方向 `NEUTRAL`。
   * **兜底**：`NORMAL_MOMENTUM`。

---

### 5.2 L2 & L3 K 线结构引擎（`M5 / M10 / M15 / M30 / H1 / H4 / D1`）

7 个标准 K 线周期共用同一套**低滞后、跨品种自适应的无量纲 K 线结构特征**（支持收盘固化更新 + 可选盘中实时推演更新）：

#### 六大 K 线级无量纲特征
1. **稳健周期波动扩张比 $R_{\text{ATR}}(T)$ 与滚动波动分位数 `volPercentile`**：
   * $R_{\text{ATR}}(T) = \text{ATR}_T(5) / \max(\text{Median}_{20}(\text{TR}_T),\ \epsilon_{\text{price}})$（用 20 根 TR 中位数替代均值分母，防止单根消息 K 线拉废后续 20 根比值）。
   * `volPercentile`：当前 $\text{ATR}_T(5)$ 在过去 $N$ 根 Bar（`M5~H1` 取 `100` 根、`H4~D1` 取 `60` 根）中的滚动百分位排名 $\in [0, 1]$。
2. **周期考夫曼效率系数 $\text{ER}_T(10)$**：
   $$\text{ER}_T(10) = \frac{|\text{close}_n - \text{close}_{n-10}|}{\max\left(\sum_{i=n-9}^{n} |\text{close}_i - \text{close}_{i-1}|,\ \epsilon_{\text{price}}\right)} \in [0, 1]$$
3. **低滞后趋势强度与加速度（$\text{ADX}_T(14)$、$\Delta\text{ADX}$ 与 $+\text{DI}/-\text{DI}$）**：
   * 引入 **$\Delta\text{ADX} = \text{ADX}_n - \text{ADX}_{n-1}$** 与 **Donchian(10) 通道位置 $\text{Pos}_{10}$**：趋势刚启动第 1~2 根爆发 Bar 时，即使 $\text{ADX}$ 尚未爬过 25，只要 $\text{ADX} > 20 \land \Delta\text{ADX} > 0$ 且收盘突破/贴近 Donchian(10) 外沿（多头 $>0.85$ / 空头 $<0.15$），即可提前确认趋势启动，将滞后控制在 $\le 1.5$ 根 Bar。
4. **震荡指数（Choppiness Index, $\text{CHOP}_T(14)$）**：
   $$\text{CHOP}_T(14) = 100 \times \frac{\log_{10}\left(\frac{\sum_{i=n-13}^{n} \text{TR}_i}{\max(\text{Highest}_{14} - \text{Lowest}_{14},\ \epsilon_{\text{price}})}\right)}{\log_{10}(14)} \in [0, 100]$$
5. **近 3 根 Bar 影线扫损比（Wick Rejection Ratio, $W_3$）**：
   $$W_3 = \frac{1}{3}\sum_{i=n-2}^{n} \frac{(\text{high}_i - \text{low}_i) - |\text{close}_i - \text{open}_i|}{\max(\text{high}_i - \text{low}_i,\ \epsilon_{\text{price}})} \in [0, 1]$$
6. **Donchian 通道相对位置（$\text{Pos}_{10}$）**：用于趋势突破确认与 `HIGH_VOL_CHOP` 边界回归方向定位。

#### K 线级 FSM 双向滞回规则（兼容“高波爆发单边”与“稳定推土机单边”）
* **最小驻留锁**：切换非 `HALT` 状态后至少驻留 **1 根完整对应周期 Bar**。
* **切入与维持阈值**（默认参考初值，按周期与品种均可覆写）：

| 目标状态 | 切入门槛（严进，低滞后升级） | 维持门槛（宽出） | 方向输出规则 |
| :--- | :--- | :--- | :--- |
| **`HIGH_VOL_TREND`** | **波动/有序条件（二选一）**：<br>① 高波爆发：$(R_{\text{ATR}} > 1.25 \text{ 或 } \text{volPct} > 0.80) \land \text{ER}_{10} > 0.42 \land \text{CHOP}_{14} < 45$<br>② 强有序推土机单边：$R_{\text{ATR}} > 1.00 \land \text{ER}_{10} > 0.60 \land \text{CHOP}_{14} < 35$<br>**且趋势确认**：$(\text{ADX}_{14} > 28 \text{ 或 } (\text{ADX}_{14} > 20 \land \Delta\text{ADX} > 0))$ **且** Donchian(10) 外沿确认（$\text{Pos}_{10} > 0.80$ 或 $< 0.20$） | $(R_{\text{ATR}} > 0.95 \text{ 或 } \text{volPct} > 0.65) \land \text{ER}_{10} > 0.30 \land \text{ADX}_{14} > 18$ | 由 `sign(+DI - -DI)` 与通道突破方向一致决定 `BULLISH / BEARISH` |
| **`HIGH_VOL_CHOP`** | $(R_{\text{ATR}} > 1.25 \text{ 或 } \text{volPct} > 0.80)$ **且** ($\text{CHOP}_{14} > 58$ **或** ($\text{ER}_{10} < 0.25$ **且** $W_3 > 0.50$)) | $(R_{\text{ATR}} > 1.05 \text{ 或 } \text{volPct} > 0.65)$ **且** ($\text{CHOP}_{14} > 50$ **或** $\text{ER}_{10} < 0.34$) | $\text{Pos}_{10} > 0.75$ 提示偏空回归、$<0.25$ 偏多回归、中轴带 `NEUTRAL` |
| **`LOW_VOL_RANGE`** | $(R_{\text{ATR}} < 0.78 \text{ 或 } \text{volPct} < 0.20)$ **且** $\text{ADX}_{14} < 18$ **且** $\text{ER}_{10} < 0.32$ | $(R_{\text{ATR}} < 0.92 \text{ 或 } \text{volPct} < 0.30)$ **且** $\text{ADX}_{14} < 22$ | `NEUTRAL` |
| **`NORMAL_MOMENTUM`** | 以上未命中时的默认兜底态 | 直接进入新状态切入判定 | 若 $|\text{+DI} - \text{-DI}| > 4$ 输出对应方向，否则 `NEUTRAL` |

### 5.3 多周期共振评分计算（供前端大屏汇总）
* 为每个周期按其状态与方向赋予有符号权重分 $S_T \in [-100, +100]$：
  * `HIGH_VOL_TREND`（多/空）= $\pm 100$；`NORMAL_MOMENTUM`（多/空）= $\pm 50$；其余（`CHOP` / `RANGE` / `HALT` / `NEUTRAL`）= `0`。
* 分层计算：`microAlignmentScore`（`MICRO, M5, M10` 加权均值）、`intradayAlignmentScore`（`M15, M30, H1` 加权均值）、`macroAlignmentScore`（`H4, D1` 加权均值），以及全周期总分 `overallAlignmentScore`，自动生成前端一句话状态徽章 `summaryBadge`。

### 5.4 多品种适配策略与三层配置继承（防过拟合纪律）
为兼顾跨品种微观结构差异与统计泛化能力，严禁为每个品种独立硬编码或精调数十个参数；系统在 `config/alpharsix-engine-default.yaml` 中采用 **三层继承覆盖架构**：

```text
global defaults（全局默认阈值）
  └── profiles（4 类品种性格画像：HIGH_BETA_METAL / HIGH_BETA_CROSS / LIQUID_MAJOR / MEAN_REVERTING_CROSS）
        └── symbolOverrides（极少数单品种按需覆写，最多微调 1~2 个关键旋钮）
```

1. **三类适配边界**：
   * **单品种严格配置（`instruments.yaml`）**：`pipSize`、点差硬熔断上限 `maxAbsoluteSpreadPips`、关联新闻币种 `affectedNewsCurrencies`、三档滑点、合约规模。
   * **全品种 100% 共用（严禁定制）**：全部无量纲特征公式（中位数 $R_{\text{ATR}}$、`volPercentile`、$\text{ER}$、$\text{PB}_{30s}$、$\text{Pos}$、$\text{ADX}+\Delta\text{ADX}$、$\text{CHOP}$、$F_{120s}$、BOCPD）。
   * **4 类画像 Profile 轻量微调（仅开放 3~4 个灵敏度旋钮）**：
     * `HIGH_BETA_METAL`（`XAUUSD`, `XAGUSD`）：严格防扫损回撤（$\text{PB}_{30s} \le 0.25$）、强依赖 `H1` 基线托底（$\alpha_{\text{floor}} = 0.55$）与较稳点差退出防抖；
     * `HIGH_BETA_CROSS`（`GBPJPY`, `EURJPY`, `GBPUSD`）：适度提高影线扫损敏感度与宽幅洗盘识别；
     * `LIQUID_MAJOR`（`EURUSD`, `USDJPY`, `USDCHF`, `USDCAD`, `AUDUSD`, `NZDUSD`）：更倚重滚动分位数 `volPercentile` 与强有序“推土机单边”通道，防止平滑大趋势被高 $R_{\text{ATR}}$ 门槛漏判；
     * `MEAN_REVERTING_CROSS`（`EURGBP`）：略提高 `HIGH_VOL_TREND` 切入门槛抑制假突破，侧重 `LOW_VOL_RANGE` 与 `HIGH_VOL_CHOP` 识别。
2. **防过拟合三步实操验证流程**：
   * **Step 1（零覆写基线）**：所有品种先用完全相同的 `global defaults` 跑 4 个月样本内，用数据暴露真实差异；
   * **Step 2（Profile 分组微调）**：仅在 4 类 `profiles` 层针对共性差异微调 3~4 个核心旋钮；
   * **Step 3（OOS 盲测锁死）**：仅保留在后 2 个月样本外（OOS）确实提升 Precision 与 $\Delta_{\text{TC}}$ 的适配项。

### 5.5 AI 认知辅助识别架构（`alpharsix-ai`: Spring AI Alibaba 2.1.0.1 + LangChain4j）

为避免大模型推理延迟拖垮高频 Tick 计算，同时发挥大模型在**多周期结构综合、复杂形态辨识与宏观新闻语义理解**上的独特优势，系统采用 **「快慢双速融合（Fast Quant Path + Async/Event-Driven AI Path）」** 架构：

1. **双框架职责清晰分工（各取所长，拒绝重复造轮子）**：
   * **Spring AI Alibaba 2.1.0.1**（`spring-ai-alibaba-dashscope` + `spring-ai-alibaba-graph-core`）：
     * 负责 **通义千问（DashScope / Qwen-Plus / Qwen-Max）原生接入**、Spring Boot 统一配置/重试/可观测性；
     * 负责构建 **多节点 StateGraph 研判工作流（`AlpharsixAnalysisGraphWorkflow`）**：`量化多周期结构解析节点` → `相似历史形态 RAG 检索节点` → `宏观事件与风险评估节点` → `综合裁决与中文复盘生成节点`。
   * **LangChain4j**（`langchain4j` 1.24.x）：
     * 负责声明式强类型 **`AiServices` Structured Output**（直接把大模型输出强校验映射为 `AiAlpharsixAssessment` / `AiNewsImpact`，彻底杜绝自由文本 JSON 解析崩溃）；
     * 负责 **`@Tool` 工具调用**（让 AI 按需拉取指定周期近 20 根脱敏相对 K 线与特征指标）、**轻量 RAG 相似形态记忆库（`HistoricalPatternMemoryStore`）**，以及**多模型档案配置与场景路由（`ModelProfile` + `TaskRoutes`）**（支持 DashScope、DeepSeek、OpenAI、智谱 GLM、Moonshot Kimi、OpenRouter、本地 Ollama 及任意 OpenAI 兼容网关的增删改查、一键切换、三场景独立路由与备选降级；直填 API Key 独立隔离保存于 gitignored 的 `config/ai-secrets.local.yaml`，对外接口与共享 YAML 全链路脱敏）。
2. **严格限定的 4 类低频高价值触发时机（严禁在 `onTick()` 同步调用！）**：
   * **边界灰区二次复核（Gray-Zone Gate）**：量化引擎发出 `HIGH_VOL_TREND` / `HIGH_VOL_CHOP` 切态，但量化置信度落入灰区（默认 `0.45 ~ 0.72`）或与高周期方向强烈冲突时触发，用于过滤假突破与扫损陷阱；
   * **高周期收盘研判**：`M15 / M30 / H1 / H4 / D1` K 线收盘时触发（低频、Token 成本极低），产出结构形态标签与中文研判摘要；
   * **财经新闻语义冲击评估**：高危财经数据/标题到达时调用 `evaluateNewsImpact()`，动态评估关联币种冲击等级与建议黑窗时长；
   * **前端按需诊断**：用户在 `alpharsix-dashboard` 点击指定时刻/品种时触发深度复盘。
3. **量化级 AI 安全与零未来泄露铁律（Hard Guardrails）**：
   * **Prompt 时间与绝对价格脱敏（`TemporalPromptMasker`）**：离线回测喂给 LLM 的 Prompt **严禁包含真实公历日期（如 `2026-01-15`）与真实绝对价格（如 `2650.12`）**，仅传入相对步长（`T-20..T0`）、UTC 盘口标签（如 `LONDON_OPEN`）与 ATR 归一化相对序列，从根源阻断大模型利用预训练历史记忆“作弊”；
   * **确定性缓存回放（`DeterministicAiResponseCache`）**：以 `SHA-256(provider + model + promptVersion + maskedInput)` 为键将 AI 响应缓存至本地 JSONL / `t_ai_assessment` 表，二次运行回测 **0 Token 消耗且 100% 确定性复现**；支持 `--ai-mode off | mock | cache-only | live` 四种模式，CI 单测强制使用 `mock`（零外网依赖）；
   * **超时降级与 `HALT` 一票否决权**：单次推理超时（默认 `<= 2000ms`）或 API 异常时自动无缝回退纯量化判定；**AI 永远无权解除量化层触发的 `HALT` 硬熔断**（仅可否决灰区假信号或提示加严风控）。
   * **量化 A/B 验收**：评估实验室输出 **纯量化组（Quant-Only） vs 量化+AI 融合组（Quant + AI）** 三维度对比表，只有当 AI 融合组在后 2 个月 OOS 盲测中真实提升 Precision 或降低反方向误报率时，才允许开启生产级灰区否决权。

### 5.6 纯 Java 25 流式技术指标与实时提醒引擎（`alpharsix-indicator`）

为在零未来函数前提下提供专业看盘指标叠加、全品种多周期扫描雷达与自动化交易提醒，系统独立设立纯 Java 25 模块 `alpharsix-indicator`（仅依赖 `alpharsix-common`，零 Spring / 零 AI / 零网络 IO，所有参数外置至 `config/indicators-default.yaml`）：

1. **8 大严格因果流式技术指标（`TimeframeIndicatorTracker`，覆盖全部 8 周期）**：
   * **均线族 `EMA(9, 21, 55, 200)`**：同步输出多空排列状态（`BULL_ALIGNED` / `BEAR_ALIGNED` / `MIXED`）；
   * **动量柱 `MACD(12, 26, 9)`**：输出 `DIF`、`DEA` 与红绿柱 `Hist`；
   * **震荡指标 `Wilder RSI(14)`**（默认超买 `70`/超卖 `30`，极端 `80`/`20`）与 **`KDJ(9, 3, 3)`**（`K / D / J`）；
   * **波动带 `BOLL(20, 2.0σ)`**：输出上/中/下轨、带宽百分比 `bollWidthPct` 及极度收口标记 `bollSqueeze`（默认 `<= 0.35%`）；
   * **纽约日切会话 `VWAP`**（UTC 22:00 自动重置）与 **相对均量比 `volumeRatio`**（当前有效量 / 20 根均量；零售外汇无交易所真实成交量时自动结合 Tick 数与振幅能量构造 `TICK_PROXY_VOL`，贵金属标注 `EXCHANGE_VOL`）；
   * **滚动筹码分布 `VPVR`（Volume Profile Visible Range）**：基于原始类型环形窗口（默认回看 `120` 根 Bar、划分 `28` 个价格分箱、`70%` 价值区），按 K 线阳/阴 65%/35% 方向拆分量能，实时计算控制点 **`POC`** 与价值区边界 **`VAH` / `VAL`**（严格保证 `VAL <= POC <= VAH`）。
2. **8 类行情上下文联动提醒规则（`AlertRuleEvaluator`）**：
   * 支持 `EMA 金叉/死叉`、`MACD 金叉/死叉`、`RSI 超买/超卖`、`KDJ 低位金叉/高位死叉`、`BOLL 上下轨突破`、`BOLL 极度收口`、`VPVR POC 筹码突破`、`放量异动 (>= 2.0x)` 及 **`HIGH_VOL_TREND` + EMA 排列 + MACD 翻柱强共振**共 9 项独立开关；
   * **与行情状态机深度耦合**：每条 `AlertSignal` 均注入并发 `MarketAlpharsix` 与顺势共振标记 `alpharsixAligned`（自动升降级 `HIGH / MEDIUM / INFO`）；**当行情处于 `HALT` 硬熔断时强制静默全部技术指标交易提醒**，防止点差毒化或新闻黑窗误触；
   * **防刷屏与多通道分发**：内置按 `(symbol, timeframe, alertType)` 的冷却去重（默认 `300s`），并通过 `AlertNotifier` SPI 分发至站内 `alerts_live.json`、浏览器提示音/桌面通知以及可选 **`WebhookAlertNotifier`**（兼容钉钉、飞书与自定义 JSON Webhook，支持 `alertId` 跨刷新去重与 5 分钟新鲜度过滤）。

---

## 6. 分周期三维度策略无关评估体系（`alpharsix-backtest`）

所有 8 个周期均采用**统一的三维度客观方法论**独立打分，仅前瞻窗口 $H$ 随周期自适应缩放：

| 周期 | 评估主前瞻视界 $H$ | 形态滞后度量单位 | 评估样本基频 |
| :--- | :--- | :--- | :--- |
| **`MICRO`** | `180s`（附加 `60s / 300s`） | 秒（s） | 1 秒采样点 |
| **`M5 / M10`** | `3 根 Bar`（15m / 30m） | Bar 数 & 分钟 | 每根收盘 Bar |
| **`M15 / M30 / H1`** | `4 根 Bar`（1h / 2h / 4h） | Bar 数 & 分钟 | 每根收盘 Bar |
| **`H4 / D1`** | `3 根 Bar`（12h / 3d） | Bar 数 & 小时/天 | 每根收盘 Bar |

### 6.1 维度一：分周期形态分类准确率（事后客观标定）
* **`MICRO`**：沿用 180s 前瞻标定（`TREND` 净位移 $\ge 1.5\ \text{ATR}_{M1}(60)$ 且 $\text{ER}_{\text{fwd}} \ge 0.50$ 且 $\text{MAE} < 50\%$；`CHOP` 过去 21s 剧烈波动且未来盘中回吐 $\ge 70\%$；`RANGE` 振幅 $< 0.7\ \text{ATR}$；排除跨休市边界）。
* **`M5 ~ D1`（Bar 级客观标定）**：观察当前 Bar 收盘后未来 $H$ 根 Bar（跨周末休市缺口自动剔除异常跳空）：
  1. **真实 `HIGH_VOL_TREND`**：未来 $H$ 根净位移 $\ge 1.5 \times \text{ATR}_T(20)$，Bar 级前向效率系数 $\text{ER}_{\text{fwd}} \ge 0.55$，且最大不利偏移 $\text{MAE} < 50\%$ 净位移。
  2. **真实 `HIGH_VOL_CHOP`**：未来 $H$ 根总振幅 $\ge 1.8 \times \text{ATR}_T(20)$，但净位移 $< 35\%$ 总振幅（双向扫损收口），或先创新高/新低后大幅回吐 $\ge 70\%$。
  3. **真实 `LOW_VOL_RANGE`**：未来 $H$ 根总振幅 $< 0.9 \times \text{ATR}_T(20)$。
  4. **真实 `NORMAL_MOMENTUM`**：其余常规推进段。
* **各周期输出**：5×5 混淆矩阵、Precision / Recall / F1、双向反方向误报率、片段级召回率（Episode Recall）、识别滞后（Mean / P50 / P90）与翻转频率。

### 6.2 维度二：条件前瞻特征分离度检验（核心客观指标）
对每个周期独立统计引擎判定各状态后的未来 $H$ 视界统计分布：
1. **前瞻波动率层级分离**：验证 `HIGH_VOL_TREND` ≈ `HIGH_VOL_CHOP` > `NORMAL_MOMENTUM` > `LOW_VOL_RANGE`（Welch t-test p 值 & Cohen's d）。
2. **前瞻方向延续 vs 均值回归分离（$\Delta_{\text{TC}}$，修复 `CHOP` 方向口径）**：
   * 统一定义各状态的**客观评估方向基准 $d_{\text{eval}}$**（彻底消除 `CHOP` 下 30s 首尾差近似为 0 的噪声漏洞）：
     * `HIGH_VOL_TREND`：取入态趋势方向（`MICRO` 取 $d_{30s}$；`M5~D1` 取引擎输出的 `direction`），测算前瞻同向延续收益 $R_{\text{fwd}}^{\text{trend}}(H) = d_{\text{eval}} \cdot \frac{\text{mid}(t+H)-\text{mid}(t)}{\text{ATR}_{\text{base}}}$；
     * `HIGH_VOL_CHOP`：按**区间偏离度**取极端偏离方向 $d_{\text{ext}}$（`MICRO` 当 $\text{Pos}_{3m}>0.75$ 时取 `+1`、$<0.25$ 时取 `-1`；`M5~D1` 同理按 $\text{Pos}_{10}$ 取极值偏离方向，中轴带 `0.25~0.75` 不纳入方向回归统计），测算前瞻同向收益 $R_{\text{fwd}}^{\text{chop}}(H) = d_{\text{ext}} \cdot \frac{\text{mid}(t+H)-\text{mid}(t)}{\text{ATR}_{\text{base}}}$（均值回归成立时应显著 $< 0$，即反向回归收益显著 $> 0$）。
   * 由此验证：`TREND` 显著正延续（$E[R_{\text{fwd}}^{\text{trend}}] > 0$，高 $\text{MFE}/\text{MAE}$、方差比 $\text{VR} > 1$），`CHOP` 显著均值回归（$E[R_{\text{fwd}}^{\text{chop}}] < 0$、$\text{VR} < 1$），且分离度 $\Delta_{\text{TC}} = E[R_{\text{fwd}}^{\text{trend}}] - E[R_{\text{fwd}}^{\text{chop}}]$ 统计显著（$p < 0.01$）。
3. **`HALT` 毒性风险避险效率（针对 `MICRO` 执行层）**：验证 `HALT` 以低时间占比捕获绝大多数极端点差与 1 秒跳空毒性时刻。
4. **多周期共振增益检验（MTF Confluence Lift）**：专门对比“微观 `TREND` 与日内/宏观（`H1/H4`）**同向共振**” vs “逆向冲突”时的前瞻延续胜率与 $\text{MFE}/\text{MAE}$，量化多周期协同过滤的真实价值。

### 6.3 维度三：无参数标准方向信号净优势检验
对每个可交易周期（`MICRO` 及 `M5 ~ H1`）分别执行零策略参数耦合的净优势检验：
* **切入 `HIGH_VOL_TREND`**：按入态趋势方向 $+d_{\text{eval}}$ 发标准顺势信号；
* **处于 `HIGH_VOL_CHOP` 区间极端带**（$\text{Pos} > 0.75$ 做空 / $\text{Pos} < 0.25$ 做多）：按区间偏离反向 $-d_{\text{ext}}$ 发标准均值回归信号（中轴带不开仓）；
* 并行执行 **固定视界 $H$ 结算** 与 **对称 $\pm 1.5\ \text{ATR}_T$ 三重屏障结算**；
* 严格扣除真实历史 Tick 点差 + 手续费 + 三档单边不利滑点，对比 **无条件全时段基线** 与 **静态活跃盘口基线**，并按 UTC 四大盘口切片诊断。

---

## 7. 第一阶段验收红线（Go / No-Go 分层标准）

所有指标均以 **后 2 个月样本外（Out-of-Sample）盲测结果** 为验收依据：

### 7.1 L1 微观执行层（`MICRO`）硬性红线
1. **精确率与低反错**：`HIGH_VOL_TREND` 与 `HIGH_VOL_CHOP` Precision 均 $\ge 60\%$，双向相反方向误报率均 $< 15\%$。
2. **样本与覆盖率**：片段级召回率 $\ge 25\%$；样本外单品种双核心态有效片段各 $\ge 50$ 段。
3. **滞后与平稳度**：单边平均识别滞后 $\le 15\text{s}$（P90 $\le 30\text{s}$）；非 `HALT` 翻转率 $\le 6$ 次/小时。
4. **前瞻分离度**：180s 视界 $E[R_{\text{fwd}}^{\text{dir}} \mid \text{TREND}] > 0$、$E[R_{\text{fwd}}^{\text{dir}} \mid \text{CHOP}] < 0$，且 $\Delta_{\text{TC}} \ge 0.25\ \text{ATR}_{M1}(60)$（$p < 0.01$）；波动率层级严格显著分化。
5. **`HALT` 避险**：时间占比 $\le 15\%$，毒性捕获率 $\ge 70\%$。
6. **标准信号净优势**：常态滑点下综合净期望 $> 0$ 且相对无条件/静态盘口基线 PF 提升 $\ge 15\%$；恶劣滑点下净期望仍 $> 0$。

### 7.2 L2 日内结构层（`M5 / M10 / M15 / M30 / H1`）硬性红线
1. **精确率与低反错**：`HIGH_VOL_TREND` 与 `HIGH_VOL_CHOP` Precision 均 $\ge 58\%$，双向反错率 $< 15\%$。
2. **滞后与平稳度**：平均识别滞后 $\le 1.5$ 根对应周期 Bar；平均每 10 根 Bar 状态翻转 $\le 1.5$ 次。
3. **前瞻分离度**：在各自周期主视界 $H$ 下，波动率层级显著分化且方向分离度 $\Delta_{\text{TC}} \ge 0.30\ \text{ATR}_T$（$p < 0.05$）。
4. **多周期共振增益**：`MICRO` 或 `M5` 信号在顺应 `H1` 方向共振时，前瞻期望收益与胜率高于逆 `H1` 方向信号。

### 7.3 L3 宏观背景层（`H4 / D1`）验收口径
* 基于 6 个月 Tick 数据（OOS 仅 ~42 个交易日）时，输出完整三维度指标作为**宏观结构诊断报告**（要求方向一致性与波动层级排序正确，不强设大样本 p 值门槛）；
* 当通过 `--warmup-bars-dir` 提供 **2~5 年历史 H4/D1 K 线**时，自动激活与 L2 同等的统计显著性硬性红线校验。

### 7.4 多品种泛化 Hard Gate
* `XAUUSD`（主基准）+ 至少 2 个主流直盘（如 `EURUSD`、`USDJPY`）+ 1 个高波交叉盘（如 `GBPJPY`）共用同一套无量纲核心引擎，全部通过 L1 + L2 核心红线。

---

## 8. 前端展示页面规格与交付物清单

运行 `BacktestRunner` 后，在指定输出目录生成标准化报告、数据文件与开箱即用的**多品种 × 全周期前端交互工作台**：

### 8.1 前端后台管理系统（`alpharsix-web`：Vue 3 + Element Plus + ECharts 5）功能设计
基于 **Vue 3 + TypeScript + Vite 8 + Vue Router 5 + Pinia 4 + Element Plus + ECharts 5** 实现企业级量化后台管理系统（支持 Apple HIG **深空石墨暗黑 / 霜白浅色双主题**），采用 **6 大业务域可折叠三级树形侧栏（`el-menu`）+ 三级动态面包屑 + 多页签栏（TagsView）+ `Ctrl+K` 全局快捷搜索 + 精简顶栏实时状态胶囊（LIVE 数据源 / MT5 浮盈）与右侧提醒/AI 轻量收件箱抽屉** 布局，打包后零外部 CDN 依赖，经 Nginx `/api/` 与无缓冲 SSE `/api/stream/events` 联动 Java 25 `alpharsix-admin`（保留 **17 原有业务页 + `/research` 共 18 个主路由**，通过 `query.tab` 精准同步三级子视图，UI 层将 `MICRO` 直观展示为 `M1` 并统一提供北京时间 `UTC+8` 辅助读数；严格遵循 **监控与配置分离** 与 **功能单一真源去重** 原则）：

1. **指挥总览（`/dashboard`）**：
   * 高信噪比运营驾驶舱：4 项核心运营 KPI（系统与数据链路健康、MT5 实盘持仓与今日盈亏、待处理高优告警、24h 高危财经事件倒计时，均可点击下钻）、活跃品种与机会 Top-3 速览、三盘前瞻精简摘要卡、近期高危事件 Top-5、后台任务队列及高频快捷动作入口（新建引擎回测、新建 MT5 回测、同步行情、配置回滚）。不再堆叠完整三盘面板、完整相关性矩阵或静态架构宣传文案。
2. **实时监控与行情（3 组二级模块）**：
   * **行情态势**：全景状态矩阵（`/matrix?tab=matrix`，LIVE 实时含盘中未收盘预览 / 当前批次时间轴双模式）、跨品种机会与相关性（`/matrix?tab=radar`，独立三级视图，含结构机会雷达 Top-6、货币相对强弱与滚动相关性热力矩阵）、盘前瞻与宏观情报（`/intel?tab=briefing`，唯一承载 `MacroWindBar` 跨资产风向、`SessionBriefingPanel` 三盘作战计划与全品种关键点位共振带；Quartz Cron 调度已迁入配置域）；
   * **图表与指标**：全周期 K 线深度复盘终端（`/chart`，单实例多网格 ECharts 5 + VPVR + 关键位/资金炸弹 + 5 组副图 + 多周期分屏 + 复盘标注 + 按需 AI 诊断，宏观风向条改为可按需展开以最大化画布空间；`M1/MICRO` 按日期切片懒加载）、技术指标扫描雷达（`/indicators?tab=radar`，纯监控视图，剥离 YAML 参数配置）；
   * **财经日历**：财经事件日历（`/calendar?tab=calendar`）、事件前指标联动预判（`/calendar?tab=outlook`，统一承接 AI 新闻语义冲击评估）、冲击规律与事件模板（`/calendar?tab=guide`），多品种中性化展示（默认焦点 `XAUUSD`）。
3. **MT5 实盘与策略回测（2 组二级模块）**：
   * **实盘开关与盈亏监控（`/mt5-trading`）**：三级拆分策略开关与实时持仓（`?tab=control`，零 DLL 桥接双确认、全局/单策略四档开关、HALT 护盾、日亏熔断与严格只读持仓敞口）、日内净值与平仓记录（`?tab=deals`）、开关与风控审计日志（`?tab=audit`）；
   * **MT5 策略回测工作台（`/mt5-backtest`）**：独立于三维评估，三级拆分回测任务控制台（`?tab=runner`）、回测存档库（`?tab=archives`，点击存档行下钻深度复盘报告与 AI 诊断详情，不再暴露依赖上下文的空 Tab，行内低频操作收纳至「更多」菜单）、多版本 A/B 对比（`?tab=compare`）、Agent 与自动存档配置（`?tab=settings`）。
4. **提醒与预警中心（`/alerts`，2 组二级模块）**：
   * **告警处置与分析**：实时提醒消息流（`?tab=history`，默认落点，支持确认/忽略生命周期）、自定义价位/条件预警（`?tab=custom`）、规则历史胜率榜（`?tab=quality`）；
   * **提醒策略配置**：监控品种范围（`?tab=symbols`）、触发规则与免打扰（`?tab=rules`，移除旧版单 URL Webhook，链接至外部接入多通道配置；保存按钮仅在配置子视图呈现）。
5. **量化评估与数据实验室（3 组二级模块）**：
   * **引擎评估与调优**：三维评估与红线中心（`/scorecard?tab=overview`，5×5 混淆矩阵、$\Delta_{\text{TC}}$ 与 H1 共振、三档滑点 A/B、盘口切片与红线清单）、滚动 Walk-Forward 验证（`/scorecard?tab=walkforward`）、引擎任务与历史批次（`/tasks?tab=queue`，含新建引擎回测入口与只读批次回放 `/runs/:runId/replay`）、参数高原与双批次对比（`/tasks?tab=lab`，A/B Diff & 2D 参数敏感性高原热力图）；
   * **Alpha 隔离研究（`/research`）**：研究任务与审批发布（`?tab=tasks`）、研究计划与离线报告（`?tab=plan`）；
   * **行情数据管理（`/data`）**：Tick CSV 与质量体检（`?tab=tick`）、历史预热 Bar 种子（`?tab=warmup`）。
6. **系统配置与运维（4 组二级模块 + 顶栏轻量双抽屉）**：
   * **核心策略与调度配置**：品种规格管理（`/instruments`）、引擎三层参数配置（`/engine-config`，表单保存与 YAML 源码保存按上下文分离）、技术指标计算参数（`/indicators?tab=config`）、定时调度配置 Quartz（`/intel?tab=schedule`）；
   * **外部数据源与通道（`/external-sources`）**：K 线行情数据源（`?tab=kline`）、宏观与日历数据源（`?tab=macro-cal`）、Webhook 推送通道（`?tab=webhooks`，唯一真源）、全局出网代理（`?tab=proxy`）；AI 模型管理卡片点击直达 `/ai-center?tab=models`；
   * **AI 认知中心（`/ai-center`）**：模型档案与场景路由（`?tab=models`，唯一模型管理真源）、缓存与安全护栏（`?tab=guardrails`）、研判审计与灰区归因（`?tab=audit`，含全量研判审计明细、F5 灰区否决归因与 IS 实证 RAG 原型库；移除重复的三盘前瞻与孤立新闻模拟器）；
   * **系统运维监控（`/system`）**：运行环境与数据库探活（`?tab=env`）、配置版本快照与回滚（`?tab=history`）、实时系统日志流（`?tab=logs`）。

### 8.2 标准化输出文件清单与管理 REST API 概览
1. **`dashboard_data/`**：
   * Web 实时发布：Java 在未挂载给 Nginx 的临时目录完整导出和校验，把批次移入 `dashboard_data/generations/<id>/`，再严格原子替换 `active_manifest.json`。文件系统不支持原子提交时保留旧批次，不降级为覆盖发布。
   * Nginx 在原有访问控制下将 `/data/manifest.json` 解析为已提交批次；首次发布前兼容 CLI 的平铺清单。前端静态资源和后端预报在一次读取中固定同一批次。上一个批次保留，其他退役批次至少保留 10 分钟供已发起的请求读取；未改历史归档、原始 Tick 或全局配置。

   * `manifest.json`（品种清单、周期清单、可用日期切片、AI 模式、`alertCount`、`updatedAtUtcMs` 与红线汇总状态）
   * `matrix_snapshots.json`（含 `latestBySymbol` 盘中实时快照及按 5 分钟对齐前向填充的 `frames` 时间轴，上限 360 帧）
   * `indicators_radar.json`（全品种 × 8 周期最新 EMA/MACD/RSI/KDJ/BOLL/VWAP/VPVR/量比扫描雷达快照）
   * `alerts_live.json`（按时间倒序汇总的最新 250 条实时技术指标与行情共振提醒信号）
   * `<SYMBOL>/<TF>_bars_<slice>.json`（对应周期 K 线、状态区间、核心特征曲线、全套技术指标序列、滚动 `volumeProfile` 分箱与 `POC/VAH/VAL`、`M15/H1/H4` 高周期带及关联 AI 研判气泡）
   * `<SYMBOL>/ai_assessments.json`（按时间索引的 AI 结构化研判明细）
   * `<SYMBOL>/metrics_summary.json`（前端评估看板 JSON 数据源，含 Quant vs Quant+AI A/B 数据）
2. **`multi_symbol_summary.md` & `<SYMBOL>/evaluation_report.md`**：多品种汇总与单品种分周期 Markdown 深度评估报告（含 `DataQualityStats`、A/B 新闻对比与红线结论）。
3. **`<SYMBOL>/alpharsix_timeline.csv`**：全周期状态变更稀疏事件表（`symbol,timeframe,utc_ts,server_ts,alpharsix,direction,strategy_bias,halt_active,reason`），直接兼容二期实盘与 MT5 集成。
4. **`<SYMBOL>/feature_snapshots.csv`**（可选开关）与 **`batch_comparison.csv`**（批量参数网格实验输出）。
5. **`alpharsix-server` 核心 REST & SSE API（`127.0.0.1:8089/api/*`）**：
   * 系统运维与实时流：`GET /api/stream/events`（SSE 实时事件流，含 `LIVE_REFRESH` / `TASK_UPDATE` / `DATA_SOURCE_FAILOVER` / `CONFIG_CHANGED` / `MT5_PNL_UPDATE` / `MT5_SWITCH_SYNCED` / `MT5_ALERT`）、`GET /api/system/status`、`GET /api/system/schema`、`GET /api/system/logs`、`GET /api/system/config-history`、`GET /api/system/config-history/diff`、`POST /api/system/config-history/rollback`、`POST /api/system/db-probe`
   * MT5 策略开关与实时盈亏控制面：`POST /api/mt5/bridge/heartbeat`（可选 `X-MT5-Bridge-Token` 鉴权，接收账户/持仓/今日平仓/实际开关态并返回 `effectiveModes` 与 `effectiveModesCsv`）、`GET /api/mt5/overview`、`PUT /api/mt5/global`、`POST /api/mt5/strategies`、`PUT /api/mt5/strategies/{id}/mode`、`PUT/DELETE /api/mt5/strategies/{id}`、`POST /api/mt5/mock`、`GET /api/mt5/audit`、`GET /api/mt5/mql5-snippet`（持久化审计日志 `output/mt5_audit.jsonl` 与日内净值曲线 `output/mt5_equity_curve.json`）
   * 数据管理与体检：`GET /api/data/files`、`POST /api/data/upload`、`POST /api/data/inspect`
   * 配置管理：`GET/PUT /api/instruments`、`GET/PUT /api/config/engine`、`GET/PUT /api/config/ai`、`GET/PUT /api/indicators/config`、`GET/PUT /api/alerts/config`、`/api/external-sources/*`、`/api/datasources/*`、`/api/scheduler/*`
   * 指标提醒、自定义预警、日历、情报与跨品种分析：`GET /api/alerts`、`GET /api/alerts/quality`、`POST /api/alerts/ack`、`GET/POST/PUT/DELETE /api/alerts/custom`、`POST /api/alerts/test-webhook`、`GET/POST/PUT/DELETE /api/calendar/events`、`POST /api/calendar/sync`、`GET /api/calendar/outlook`、`GET/POST /api/macro/*`、`GET/POST /api/briefings*`、`GET /api/analytics/cross-symbol`、`GET/POST/DELETE /api/chart/notes`、`POST /api/live/refresh`、`POST /api/live/sync`
   * 任务、调优实验与 AI：`GET/POST /api/tasks`、`GET /api/runs`、`GET /api/runs/compare`、`POST /api/runs/{id}/activate`、`DELETE /api/runs/{id}`、`GET /api/runs/{id}/report/{target}`、`GET /api/experiments/params`、`GET/POST /api/experiments/grid`、`GET/POST /api/experiments/walk-forward`、`GET /api/ai/attribution`、`GET /api/ai/rag`、`POST /api/ai/rag/rebuild`、`POST /api/ai/models/{activate,test,discover}`、`DELETE /api/ai/cache`、`POST /api/ai/diagnose`、`POST /api/ai/news-impact`

---

## 9. 研发执行约束与自动化验证

1. **物理隔离防未来函数**：`alpharsix-engine` 与 `alpharsix-indicator` 模块在 Maven `pom.xml` 中均**严禁**依赖 `alpharsix-backtest`、`alpharsix-ai` 或任何 Spring/IO 框架，仅允许依赖 `alpharsix-common`，从编译期杜绝任何前瞻数据泄露。
2. **全周期与指标引擎前缀不变性自动化测试（Prefix Invariance Test，强制 CI 必过）**：
   * 行情引擎单测（`PrefixInvarianceTest`）必须截取任意连续 Tick 序列分别运行 `[0..T]` 与 `[0..T+N]`（$N \ge 5000$），逐条断言 `[0..T]` 内产出的 `MultiTimeframeSnapshot`（覆盖全部 8 个周期）与每个 `AlpharsixEvent` **bit-for-bit 完全一致**；
   * 指标引擎单测（`StreamingIndicatorEngineTest`）必须验证 Bar 流前缀不变性、`VAL <= POC <= VAH` 边界不变量以及 **`HALT` 状态下交易提醒强制静默**与冷却去重逻辑。
3. **确定性可复现**：相同输入数据与配置多次运行（含多线程多品种批跑）的结果必须 100% 确定性一致。
4. **性能与内存红线**：
   * 单品种 6 个月 Tick（1500 万 ~ 3000 万条）同步驱动全部 8 个周期流式识别，单核总耗时控制在 **2~4 分钟以内**，JVM 堆内存稳定在 **1GB 以内**（高频计算集中在 `MICRO`，`M5~D1` 仅在 K 线推进/收盘时增量更新，额外 CPU 开销 < 10%）。
   * 多品种批跑支持 `--threads` 并行调度，各品种独立流式管道无跨品种内存积压。

---

## 10. WSL2 + Docker 一体化测试与部署环境规范

为确保**本地 WSL2 测试与后续生产上线环境 100% 一致**，项目所有构建、测试、回测运行、前端看板预览及可选数据库均集成在 **Docker / Docker Compose** 中（宿主机无需安装 Java 25 或数据库）。

### 10.1 已验证本机 WSL2 容器基础
* **OS**：WSL2 `Ubuntu-24.04`（Linux x86_64）
* **容器引擎**：Docker `29.10.0` + Docker Compose `v5.8.0`（daemon 已就绪）
* **容器内运行时**：**Java 25 LTS**（`eclipse-temurin:25-jdk` 编译构建 / `eclipse-temurin:25-jre` 生产运行）

### 10.2 Docker 多阶段构建与 Compose 编排设计
1. **多阶段 `alpharsix/Dockerfile`（开发/测试/上线单镜像复用）**：
   * **`builder` 阶段**：基于 `maven:3.9-eclipse-temurin-25` 编译多模块代码、执行全套 JUnit 6（JUnit Jupiter）单测与 JaCoCo 覆盖率统计（含全周期前缀不变性测试）并打包可执行 JAR。
   * **`runtime` 阶段**：基于 `eclipse-temurin:25-jre` 精简运行时镜像，以非 root 用户运行，内置强制环境变量 `TZ=UTC` 与 `JAVA_OPTS="-Xms512m -Xmx1g -XX:+UseG1GC -Dfile.encoding=UTF-8 -Duser.timezone=UTC"`。二期上线实盘服务时复用同一基础镜像，仅切换入口启动参数即可。
2. **`docker-compose.yml` 编排服务**：
   * **`alpharsix-admin`**（常驻后台管理 API，通过 `/app/alpharsix-server.jar` 启动，复用 `market-alpharsix-web:1.0.0` 镜像，`network_mode: host` 仅绑 `127.0.0.1:8089`，支持透传 `HTTP_PROXY`/`HTTPS_PROXY` 供外部行情数据源访问公网）提供 `/api/*` 任务提交、原子批次切换、品种/引擎/AI/指标配置 CRUD、数据扫描、`/api/live/sync` 准实时行情同步刷新、`/api/alerts/*` 提醒与 Webhook 测试以及按需 AI 诊断/新闻冲击接口。
   * **`alpharsix-dashboard`**（常驻服务，多阶段构建 `node:24-alpine` → `nginx:alpine`，`network_mode: host` 暴露 `http://localhost:8088`）：托管离线 Vue 3 + Element Plus + ECharts 5 **17 模块**后台管理系统，映射 `./output/dashboard_data` 至 `/data` 并通过 `/api/` 及无缓冲 `/api/stream/events` SSE 反向代理至 `127.0.0.1:8089`。
   * **`alpharsix-lab`**（`profiles: ["backtest"]`）：执行离线多品种全周期 CLI 回测与批量参数网格实验，单次或多品种批次通过 `--db-url` 归档到已完成普通库 Flyway 迁移的 PostgreSQL。
   * **`postgres`**（`profiles: ["db"]`，`postgres:16-alpine`）：按需启用，首次启动自动加载 `alpharsix/server/src/main/resources/db/schema.sql` 初始化 8 张核心表（含 `t_ai_assessment`）。

### 10.3 WSL2 挂载与性能规范
1. **大文件 Tick CSV 挂载位置**：GB 级历史 Tick 数据卷建议放在 WSL 原生 ext4 路径（如 `~/quant-data/ticks`，通过 `.env` 的 `TICKS_DIR` 注入 `docker-compose.yml`），避免经 Windows `/mnt/c/` 9P 协议拖慢千万级 CSV 顺序读取速度。
2. **统一时区隔离**：所有容器统一 `TZ=UTC` 且 JVM 强制 `-Duser.timezone=UTC`，彻底隔离宿主机 `Asia/Shanghai` 本地时区影响（前端看板内部统一以 UTC 时间戳流转，展示层按需换算为北京时间 `UTC+8`）。
3. **常用一键命令**：
   * 构建镜像并运行全套单测：`docker compose build`
   * 运行离线回测评估：`docker compose --profile backtest run --rm alpharsix-lab --tick-dir /data/ticks --output /data/output`
   * 启动前后端一体化后台管理系统：`docker compose up -d alpharsix-admin alpharsix-dashboard`（浏览器访问 `http://localhost:8088`）
   * 可选：启动免费行情连续轮询同步脚本：`python3 scripts/sync_recent_klines.py --loop-sec 60 --trigger-api http://127.0.0.1:8089/api/live/refresh`
   * 按需拉起持久化数据库：`docker compose --profile db up -d postgres`

<a id="alpha-p0"></a>

## 11. AlphaRsiX 研究增量与兼容范围（2026-12-19 已精简归档）

> **现状同步（2026-12-19 / 2026-12-20）**：本节原记录的独立盈利因子研究链路（`alpharsix-research/`、`backtest/research/` 下的 `AlphaSampler`/结算器、控制面 `/research` 与 `/api/research` 路由及 `resources/research/` 迁移）已于 `b645107` 退场移除。当前离线策略研究与归因由 `/alpha-rsi` 工作台及可选本机 `alpharsix-rsi-agent` 协处理器承接（见 [18–21 α-Rsi 规格文档](v3.0/18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)），原有评分、在线行情、通知、AI、MT5 协议与零自动交易红线不变。以下段落仅作历史记录保留。

2026-12-13 曾按 [v3.0 实施方案](v3.0/04-AlphaRsiX-项目实施与验收方案.md) 开展 P0 隔离实施。本文原有评分、在线行情、通知、AI、MT5 协议和交易权限不变。既有脚本及默认启动不要求 Python、研究数据库或外网。

* 研究回放采用 `TradingSession.NY_17_V2`，以美国纽约当地 17 点为日切，已收盘 Bar 按收盘前最后一毫秒归属。旧指标构造器保留 `LEGACY_INDICATOR_V1`。旧 D1 聚合器仍按原配置运行。研究专用输入以场所、来源、代码、类型、合约和规格生效区间确定版本。
* `AlphaSampler` 仅在同一 Tick 各周期提交后生成特征，记录实际可见时刻与判定序号。独立结算器读取固定样本，按 [研究文件契约](v3.0/03-AlphaRsiX-数据库与表字段设计说明书.md#ah-files) 分离特征、标签和金额。研究使用 USD、线性产品及逐笔双边报价。缺证明、不可交易或证据不足时禁止宣称通过。
* XAUUSD 短线扫损收回的离线研究按突破时固定的参考位与方向识别首次收回，并从信号可见后回放报价。开发验证使用同事件、同点差门槛与同退出规则的主对照，报告延迟成交、缺失结算、覆盖率和交易日配对净收益差。真实执行成本核验与独立盲测是正式盈利结论的前置证据。[短线研究口径](v3.0/11-AlphaRsiX-XAUUSD短线与超短线原生策略挖掘方案.md#4-扫损收回原型与开发验证)
* 研究管理经双开关显式启用，在隔离 PostgreSQL 的 ah 下新增研究注册、任务、租约、消耗、审计和本地投影表。禁止将实验结论用于开仓。保护既有八表和 V1 迁移。现阶段只验收合成开发流程，真实盲测和兼容切换的剩余条件见 [验收记录](alpha-p0-acceptance.md)。
