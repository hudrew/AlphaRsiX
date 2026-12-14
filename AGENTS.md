# AGENTS.md — 工程开发与防跑偏约束指南

> 本文件为所有参与 AlphaRsiX 开发的 AI Agent 与工程师的**强制行为准绳**。  
> 任何架构设计、代码实现、测试验收均必须严格以 [docs/phase1-requirements-design.md](docs/phase1-requirements-design.md)（v2.2）为唯一事实来源（Single Source of Truth）。

---

## 1. 项目定位与阶段边界（严禁跑偏）

* **当前阶段**：第一阶段（Phase 1）—— **外汇与贵金属全周期行情识别引擎 + 纯 Java 25 流式技术指标与实时提醒引擎 + 策略无关三维度准确率评估实验室 + 本机 MT5 策略开关控制、只读实盘盈亏监控与独立 MT5 策略回测/存档/AI 诊断工作台 + Vue 3 17 模块企业级后台工作台**。
* **支持品种**：多品种通用架构，原生覆盖 `XAUUSD`、`XAGUSD`、`EURUSD`、`GBPUSD`、`USDJPY`、`AUDUSD`、`USDCAD`、`USDCHF`、`NZDUSD`、`EURJPY`、`GBPJPY`、`EURGBP`，所有品种参数从 `config/instruments.yaml`（`InstrumentSpec`）驱动，**严禁写死单一黄金逻辑或 `spreadUsd` 硬编码**。
* **支持周期**：全套 8 级周期必须完整实现并对齐输出——
  * L1 微观执行层：`MICRO`（S30 ~ M5）
  * L2 日内结构层：`M5`、`M10`、`M15`、`M30`、`H1`
  * L3 宏观背景层：`H4`、`D1`
* **第一阶段严禁引入（Out of Scope，仅保留 SPI 接口）**：
  * **禁止**在第一阶段接入或复刻具体 `EA1/EA2` 或 `v3.15` 的 MQL5 策略入场/移盈/固定时间表代码来评估准确率（评估必须严格使用策略无关的三维度客观指标与无参数标准方向信号）。
  * **禁止**拆分为微服务架构（坚持**模块化单体**）。
  * **禁止**在网页端或 Java 后端执行远程真实下单、改单或强平持仓逻辑，且禁止在第一阶段实现实盘 Netty TCP 服务端或多源商业实盘行情网关接入（本机 MT5 桥接严格限定为「策略启停开关控制 + 只读实时盈亏监控」）。

---

## 2. 不可违背的工程红线（Hard Guardrails）

### 2.1 零未来函数与严格因果（最高优先级）
1. **编译期物理隔离**：`alpharsix-engine` 与 `alpharsix-indicator` 模块的 `pom.xml` 仅允许依赖 `alpharsix-common`，**严禁**依赖 `alpharsix-backtest`、`alpharsix-ai` 或 Spring/IO 框架，从依赖树彻底杜绝任何前瞻标定代码泄露到引擎与指标计算层。
2. **强制前缀不变性单测（Prefix Invariance Test）**：每次修改特征计算、K 线聚合、FSM 状态机或流式技术指标，都必须通过自动化前缀不变性测试——行情引擎（`PrefixInvarianceTest`）对任意连续 Tick 序列分别运行 `[0..T]` 与 `[0..T+N]`（`N >= 5000`），断言 `[0..T]` 内产出的每个 `MultiTimeframeSnapshot`（覆盖全部 8 周期）和 `AlpharsixEvent` **bit-for-bit 完全一致**；指标引擎（`StreamingIndicatorEngineTest`）必须验证 Bar 流前缀不变性、`VAL <= POC <= VAH` 边界不变量及 `HALT` 状态静默提醒。
3. **历史 Bar 预热校验**：`seedHistoricalBar(Bar)` 必须严格断言 `bar.closeTimeUtcMs <= firstTickUtcMs`，且指标预热阶段严禁触发历史提醒。

### 2.2 架构与扩展边界（模块化单体 + 双速 AI 解耦 + 6 大 SPI）
* 模块依赖方向单向锁死：
  `alpharsix-common` ← `alpharsix-engine`（纯微秒级量化内核） / `alpharsix-indicator`（纯 Java 25 流式指标与提醒内核） / `alpharsix-ai`（Spring AI Alibaba 2.1.0.1 + LangChain4j 认知层） ← `alpharsix-backtest`（离线评估）← `alpharsix-server`（在线 Spring Boot 4.2 控制面）。
* **`alpharsix-engine` 与 `alpharsix-indicator` 严禁依赖 `alpharsix-ai`、`alpharsix-backtest`、Spring、LangChain4j 或任何数据库/网络 IO**，保持纯 **Java 25**，确保微秒级直传与二期实盘复用。
* 必须维护 `alpharsix-common` 中定义的 **6 个可插拔 SPI 扩展契约**，禁止把具体实现写死在主流程里：
  1. `MarketDataFeed`（数据源适配）
  2. `AlpharsixClassifier<F>`（分类器插件：规则 FSM / 未来 ONNX 模型）
  3. `AlpharsixEventPublisher`（结果发布：离线导出 / 未来 Netty / WS / 异步写库）
  4. `AiAlpharsixAdvisor`（AI 认知研判插件：Spring AI Alibaba 2.1.0.1 + LangChain4j / Mock）
  5. `StrategyRouter`（下游策略门控路由：已由 `Mt5StrategyControlService` 实现本机 MT5 策略开关与行情护盾联动，二期可扩展 Netty 实盘路由）
  6. `AlertNotifier`（实时技术指标提醒分发插件：站内 `alerts_live.json` / `WebhookAlertNotifier` 钉钉飞书等）

### 2.3 数据精度、时区与热路径性能纪律
1. **报价小数位与业务尺度解耦**：CSV 推断的 `rawTickSize` 仅记入 `DataQualityStats`，**严禁**用于缩放点差上限、滑点或触发阈值；所有价格尺度统一绑定 `InstrumentSpec.pipSize`，所有分母防除零统一使用 `priceEpsilon = pipSize * 0.1`。
2. **强制 UTC 基准**：MT5 服务器时间必须经 `BrokerTimeConverter`（默认 `US_DST_EET`）显式转换为 `utcTimestampMs`；所有容器与 JVM 启动参数必须携带 `TZ=UTC` 与 `-Duser.timezone=UTC`。
3. **热路径零装箱 & 流式读取**：
   * Tick CSV 必须使用 `BufferedReader` 流式逐行读取，禁止全量读入内存；
   * 特征滚动窗口使用原始类型环形数组（`double[]` / `long[]`）与 1 秒等距时间栅格（`SecondGridSampler`）；评估缓冲使用零装箱原始类型 SoA 结构（`CompactEvalSeries`）并对 `M1` K 线按交易日滚动限流；
   * 性能目标：单品种 6 个月（1500万~3000万 Tick）全 8 周期回放 2~4 分钟内完成，堆内存稳定 `<= 1GB`。
4. **休市与冷启动纪律**：
   * 休市空分钟/空周期**跳过不补平盘空 Bar**（严禁补 TR=0 拉低 ATR）；
   * `D1` 默认按外汇纽约收盘日切（UTC 22:00 / 可配置）；
   * 相邻 Tick 间隔 `> 300s` 触发 `resetShortWindows()`，仅重置 `MICRO` 短窗/BOCPD/未闭合 M1 并开启 300s 保护，**完整保留 `MICRO` 60m 基线及 `M5~D1` 历史 K 线**；
   * `HALT` 直接抢占 `MICRO` 执行层；在 `M5~D1` 结构层仅以独立徽章 `executionHaltActive = true` 叠加，**严禁抹除大周期结构状态**。

### 2.4 核心量化精度与多品种适配纪律（v1.6 ~ v1.7）
1. **稳健波动基线与下限托底**：长期波动分母必须使用**中位数 TR**（`Median_60(TR_M1)` / `Median_20(TR_T)`）而非易受单根消息尖峰污染的均值 ATR；`MICRO` 基线须叠加 `ATR_H1(20) / sqrt(60)` 缩放下限托底，`Z_tick` 须取 `min(Z_30m, Z_24h)`，消除盘口切换时的分母塌陷。
2. **防扫损守卫与突破确认**：`MICRO` 切入 `HIGH_VOL_TREND` 必须通过 `PB_30s < 0.25` 极值回撤守卫与 `15m` 区间外沿确认（`Pos_15m > 0.80` 或 `< 0.20`），避免急拉见顶误判。
3. **`CHOP` 回归方向口径锁死**：禁止在 `HIGH_VOL_CHOP` 下使用近似为 0 的 30 秒首尾差符号做回归方向评估或信号方向；必须统一使用区间相对位置 `Pos`（`> 0.75` 偏空回归、`< 0.25` 偏多回归、中轴带中性不发信号），并结合 2 分钟方向翻转率 $F_{120s}$ 提前捕捉洗盘。
4. **Bar 级低滞后与跨品种肥尾自适应**：`M5~D1` 趋势确认必须使用 `ADX > 28` 或 `(ADX > 20 && ΔADX > 0)` 配合 Donchian(10) 外沿确认（兼顾强有序推土机单边），并同步计算滚动波动分位数 `volPercentile ∈ [0, 1]` 适配黄金与主流直盘的肥尾差异。
5. **三层品种适配与防过拟合纪律**：核心无量纲公式全品种 100% 共用，禁止给单个品种写特化分支逻辑；灵敏度参数严格遵循 `global defaults → 4 类品种性格画像（InstrumentProfile）→ 极少 symbolOverrides` 三层继承，所有调优须先跑零覆写基线再经后 2 个月 OOS 盲测确认。

### 2.5 AI 认知辅助识别纪律（`alpharsix-ai`: Spring AI Alibaba 2.1.0.1 + LangChain4j）
1. **严禁在 `onTick()` 热路径同步调用大模型**：AI 仅限在低频高价值节点（灰区切态二次复核、`M15~D1` K 线收盘、高危财经新闻到达、前端按需诊断）异步/事件驱动触发。
2. **双框架职责分工**：**Spring AI Alibaba 2.1.0.1**（`spring-ai-alibaba-dashscope` + `spring-ai-alibaba-graph-core`）负责通义千问 DashScope 接入与多节点 StateGraph 工作流编排；**LangChain4j 1.24.x** 负责强类型 `AiServices` Structured Output、`@Tool` 特征/日历查询、RAG 历史相似形态检索与 OpenAI/DeepSeek/Ollama 多模型路由。
3. **回测零未来泄露脱敏（Prompt Temporal Masking）**：离线回测 Prompt **严禁暴露真实公历日期（如 `2026-01-15`）与真实绝对价格（如 `2650.12`）**，仅传入相对步长（`T-20..T0`）、UTC 盘口标签与 ATR 归一化相对序列，防止大模型凭历史训练记忆作弊。
4. **确定性缓存、线程隔离、IS 实证 RAG 与安全降级**：必须通过 `SHA-256` 缓存 AI 响应实现回测零重复 Token 与确定性复现；`EmpiricalRagBuilder` 提取历史实证形态原型（`output/rag_archetypes_is.json`）**严禁使用任何 OOS 区间数据**（前瞻视界结束时间必须严格 `< oosStartUtcMs`）；`AiAttributionAnalyzer` 独立审计灰区否决精准度（`True Veto` vs `False Veto`）；多品种并行调用 `@Tool` 时必须使用 `ThreadLocal` 上下文隔离防止跨品种串数据；CI 单测强制注入 `Mock` 模式（零外网依赖）；AI 超时（`> 2s`）或异常自动回退纯量化判定，且 **AI 永远无权解除 `HALT` 硬熔断**。

### 2.6 流式技术指标与实时提醒纪律（`alpharsix-indicator` + 准实时同步）
1. **全 8 周期严格因果计算**：`StreamingIndicatorEngine` / `TimeframeIndicatorTracker` / `KeyLevelCalculator` / `OrderFlowTracker` 使用原始类型环形窗口增量计算 `EMA(9/21/55/200)`、`MACD(12,26,9)`、`Wilder RSI(14)`、`KDJ(9,3,3)`、`BOLL(20,2σ)`、纽约日切（UTC 22:00）`VWAP`、量比、滚动 `VPVR`（`POC/VAH/VAL`）、**智能关键点位共振带与止损扫损区（Pivot/PDH/PDL/EQH/EQL/心理整数关口）** 以及 **双模自适应近似订单流（Bar Delta/日内 CVD/资金炸弹）**，所有阈值与规则开关统一外置到 `config/indicators-default.yaml`。
2. **`HALT` 强制静默、防刷屏与多通道分发**：`AlertRuleEvaluator` 覆盖 11 类规则（含严格因果前置关键位突破 `KEY_LEVEL_BREAK_UP/DOWN` 与流动性扫损反转 `LIQUIDITY_SWEEP_*`，均使用收盘前 `prevKeyLevels` 防未来泄露）；当并发 `MarketAlpharsix == HALT` 时必须强制静默交易提醒；支持用户自定义价位/共振/状态预警（`config/custom-alerts.yaml`）、提醒生命周期确认/忽略与回测胜率评估（`AlertQualityEvaluator`）；外部推送（`WebhookAlertNotifier` + `SimpleSmtpClient`）支持钉钉、飞书、企微、Telegram、SMTP 邮件与通用 Webhook，按 `channelId|alertId` 独立去重并遵循 BJT 静音免打扰时段，且任何推送异常均不得中断指标流计算。
3. **准实时同步、SSE 推送与运维可观测性**：内置多源行情故障切换（`KlineDataSourceManager`）与 Quartz 定时调度支持输入指纹防重复重算；`AdminEventBus` 提供 `GET /api/stream/events` SSE 实时事件流推送（Nginx 无缓冲反代）；所有 YAML 配置保存前均由 `ConfigHistoryService` 自动归档至 `config/.history/` 支持 Diff 与可逆一键回滚；`InMemoryLogBufferAppender` 提供在线环形日志检索与 PostgreSQL 8 表探活；跨资产宏观风向（`MacroFactorService`）与三盘前瞻（`SessionBriefingService`）与核心引擎物理隔离。

### 2.7 数据模型与存储纪律
* 必须保留 `EngineRunMeta`（`runId` + `configHash`）、`sourceId`、`AlpharsixSegment`（状态闭区间）、完整 `CalendarEvent`（含黑窗起止时间戳）、`AiAlpharsixAssessment`（含 `inputHash` 与中文研判理由）以及 `IndicatorSnapshot` / `VolumeProfileSnapshot` / `AlertSignal` / `KeyLevelsSnapshot` / `OrderFlowBarSnapshot`。
* 持久化采用冷热分层：**严禁将千万级原始 Tick 写入 PostgreSQL/MySQL**；8 张结构化业务表定义统一维护在 `alpharsix/server/src/main/resources/db/schema.sql`（`t_instrument_spec`、`t_engine_run`、`t_market_bar`、`t_alpharsix_segment`、`t_alpharsix_event`、`t_eval_metric`、`t_calendar_event`、`t_ai_assessment`）。

### 2.8 本机 MT5 策略开关与实盘盈亏控制面纪律（`Mt5StrategyControlService` + 零 DLL MQL5 桥接）
1. **严格控制边界（只控开关、只读盈亏、零远程下单）**：`Mt5StrategyControlService` 位于 `alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/admin/`（仍编入 alpharsix-backtest） 并通过 SPI 5（`StrategyRouter`）单向消费 `MultiTimeframeSnapshot`，**严禁**向 `alpharsix-engine`、`alpharsix-indicator` 或三维度评估指标引入任何 MT5 持仓/EA 依赖，且**严禁**提供网页端下单、改单或远程平仓接口。
2. **零 DLL 心跳与双确认闭环**：本机 Windows MT5 经 `scripts/mql5/AlpharsixBridgeEA.mq5`（纯 `WebRequest`）每秒及成交时调用 `POST /api/mt5/bridge/heartbeat`（支持 `X-MT5-Bridge-Token` 鉴权）上报账户净值、实时持仓、今日平仓与 `MR_MODE_<Magic>` 实际态，并同步拉取期望有效开关写入 MT5 终端 `GlobalVariable`；业务 `.mq5` 引入 `scripts/mql5/AlpharsixSwitchClient.mqh` 读取 `AlpharsixIsStrategyEnabled(magic)` / `AlpharsixCanOpenNewTrade(magic)`；前端必须明确区分 `SYNCED / SYNCING / OFFLINE / UNBOUND` 状态。
   开仓许可须在桥接端完整校验响应后提交，使已有持仓保护独立运行。首次连接、无效响应和失联超时进入只平不开，恢复后由控制台在线重新授权。确认状态以终端回报的完整开关表为准。
3. **三层风控护盾与配置审计**：策略模式支持 `ON / PAUSE_NEW / OFF / AUTO_ALPHARSIX`，解析优先级为 `全局总开关 → MICRO HALT 自动只平不开护盾 → 账户/单策略日内亏损熔断 → 单策略期望/行情联动模式`；配置统一外置在 `config/mt5-strategies.yaml`（纳入 `ConfigHistoryService` 版本回滚），所有开关与风控触发写入 `output/mt5_audit.jsonl` 并经 `AdminEventBus` 推送 `MT5_PNL_UPDATE` / `MT5_SWITCH_SYNCED` / `MT5_ALERT` SSE 事件；单测由 `Mt5StrategyControlTest` 强制覆盖。
4. **独立 MT5 策略回测、双模式存档与 AI 诊断工作台（`Mt5BacktestService` + `Mt5BacktestAiService`）**：与行情引擎三维度评估实验室严格隔离（仅只读消费历史行情状态做五态归因，绝不反向污染 `/scorecard` 或 `/tasks`）；通过 Windows 零依赖 Python 3 代理 `scripts/mt5-tester-agent/mt5_tester_agent.py`（及可选 `scripts/mql5/AlpharsixBacktestExporter.mqh`）实现本机 `terminal64.exe` 回测/前向/优化调度与报告目录自动监听存档，支持手动上传建档、SHA-256 去重与保留策略（配置外置 `config/mt5-backtest.yaml`），并经 `AiTaskType.MT5_BACKTEST_REVIEW` 输出结构化参数/风控/行情护盾建议（支持一键回填复跑、导出 `.set`、A/B 对比与同步至 `/mt5-trading`）；单测由 `Mt5BacktestServiceTest` 覆盖。

---

## 3. 目录结构约定

* `/mt5-backtest` 的实时净值仅采集已接入 `AlpharsixBacktestCurve.mqh` 的本机单次回测，按任务隔离并经 `BrokerTimeConverter` 转 UTC。网页发起的回测原件保留文件名、字节和 SHA-256，按任务导出。采样及归档均在独立 MT5 回测链路中处理。

```text
AlphaRsiX/
├── alpharsix/               Java 25 主工程
│   ├── common/              公共模型和 SPI
│   ├── engine/              行情识别
│   ├── indicator/           技术指标和提醒
│   ├── backtest/            市场规则、数据适配、因子、结算、CLI 和集成
│   ├── server/              应用服务、REST/SSE 和数据库资源
│   ├── extensions/          AI 扩展
│   ├── contracts/           接口契约和合成样例
│   └── test-fixtures/       隔离验证的固定配置
├── alpharsix-web/           Vue 和 Nginx
├── alpharsix-research/      Python 研究及验收
├── docs/                    Phase 1 与 v3.0 设计文档
├── scripts/                 Windows、WSL 与 MT5 工具
├── config/                  运行配置
├── data/ · output/           本机行情和运行产物
└── docker-compose.yml · README.md · AGENTS.md
```

Java 源码归入六个 Maven 模块的标准源码目录。运行配置位于根 `config/`，隔离验证读取 `alpharsix/test-fixtures/config/`。Compose 和 server 打包均使用服务端的 `alpharsix/server/src/main/resources/db/schema.sql`。工程路径与职责见 [05 工程目录](docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md)。

## 4. 技术栈与 WSL2 + Docker 标准工作流

* **语言与构建**：**Java 25 LTS**（`maven.compiler.release=25`）+ Maven 多模块。
* **默认构建与测试环境**：在 WSL2（Ubuntu 24.04）中通过 **Docker / Docker Compose** 执行构建、单测、回测与看板验证，保证开发/测试/生产环境 100% 同构（宿主机默认 JDK 可能为 8 或 21，**统一以 Docker 内 Temurin 25 镜像为准**）。
* **大文件性能提示**：GB 级历史 Tick CSV 与大量产出目录应挂载 WSL 原生 ext4 路径（如 `~/quant-data/ticks`），不要放在 `/mnt/c/` 下做千万级顺序读。

### 标准命令（在 WSL2 中执行）
```bash
# 1. 构建多阶段镜像并运行全套 JUnit 6（JUnit Jupiter）+ JaCoCo 单测（含前缀不变性测试）与前端 Vitest 单测
docker compose build

# 2. 运行多品种全周期离线评估（示例）
docker compose --profile backtest run --rm alpharsix-lab \
  --config /app/config/alpharsix-engine-default.yaml \
  --instruments /app/config/instruments.yaml \
  --tick-dir /data/ticks \
  --output /data/output

# 3. 启动前后端一体化后台管理系统（alpharsix-admin:8089 + Vue 3 alpharsix-dashboard:8088）
docker compose up -d alpharsix-admin alpharsix-dashboard

# 4. 可选：启动 PostgreSQL 16 验证 8 张核心表持久化（CLI 追加 --db-url）
docker compose --profile db up -d postgres
```

---

## 5. 前端后台管理系统约束（`alpharsix-web`：Vue 3 + Element Plus + ECharts 5）

默认回环绑定看板与 Java。远程访问按设计 §2.2.1 显式启用并分离查看、管理与桥接凭据。SSE 使用同源请求鉴权。

1. **工程栈与离线零 CDN 依赖**：采用 **Vue 3 + TypeScript + Vite 8 + Vue Router 5 + Pinia 4 + Element Plus + ECharts 5**（支持 Apple HIG 深空石墨暗黑 / 霜白浅色双主题），经多阶段 `alpharsix-web/Dockerfile`（`node:24-alpine` 分包打包 → `nginx:alpine` 托管）实现 100% 离线零外部 CDN 依赖；通过 Nginx `/api/` 及无缓冲 SSE `/api/stream/events` 反向代理对接仅绑本机 `127.0.0.1:8089` 的 Java 25 `alpharsix-admin` 管理服务（支持可选 `ADMIN_API_TOKEN` / `MT5_BRIDGE_TOKEN` 鉴权与 `HTTP_PROXY`/`HTTPS_PROXY` 透传）。
2. **17 大企业级后台模块（覆盖 4 大导航分组与完整监控/风控/回测存档/配置/运维闭环）**：
   * 工作台与监控（10 页）：`工作台总览 (/dashboard)`、`MT5 策略与实盘盈亏 (/mt5-trading：全局与单策略 ON/PAUSE_NEW/OFF/AUTO_ALPHARSIX 开关双确认、MICRO HALT 护盾、日亏熔断、实时开单持仓与品种净敞口只读表、日内净值曲线、今日平仓与审计日志、内置本地模拟器及 MQL5 接入指南)`、`MT5 策略回测与存档 (/mt5-backtest：本机 MT5 Strategy Tester 调度与 .set 参数编辑、自动/手动回测存档库、深度绩效与平台五态行情归因、AI 诊断与参数/护盾一键闭环、多版本 A/B 对比)`、`盘前瞻与宏观情报 (/intel)`、`全景状态矩阵 (/matrix：LIVE 实时趋势含盘中预览 + REPLAY 历史时间轴回放)`、`全周期 K 线复盘 (/chart：EMA/BOLL/VWAP/VPVR/关键位/近似订单流/高周期带、5 组副图、双/四分屏、标注图钉与按需 AI 诊断)`、`技术指标雷达 (/indicators)`、`财经日历与大事件 (/calendar)`、`消息提醒管理 (/alerts：11 类规则与自定义预警、确认/忽略生命周期、胜率排行与多通道推送)`、`评估与红线中心 (/scorecard：5×5 混淆矩阵、Δ_TC、三档滑点、A/B 批次 Diff、2D 敏感性热力图与 Walk-Forward)`；
   * 任务与数据（2 页）：`回测任务与批次 (/tasks：tasks_history.json 持久化与原子切换活跃批次)`、`数据文件管理 (/data：CSV 扫描、上传与流式数据体检)`；
   * 引擎与策略配置（4 页）：`外部接口与数据源 (/external-sources：K 线多源故障切换、宏观/日历外源、代理与通知通道)`、`品种规格管理 (/instruments)`、`三层参数配置 (/engine-config：Profiles + symbolOverrides + YAML 源码)`、`AI 认知与审计 (/ai-center：多模型档案库、IS 实证 RAG、灰区否决归因、SHA-256 缓存与新闻冲击评估器)`；
   * 系统运维与全局交互（1 页 + 顶栏/双抽屉）：`系统运行监控 (/system：Java 25 运行态、Quartz 2.5.0 定时调度、YAML 配置历史 Diff 与一键回滚、实时日志流与 PG 8 表探活/DDL 预览)` + 顶栏 LIVE 数据源胶囊、MT5 实时浮盈胶囊、深浅主题切换、全局「实时技术指标提醒抽屉」与「AI 认知研判抽屉」。
3. **切片防卡顿与分包优化**：`M1/MICRO` 数据按日期切片懒加载（默认样本外近 10 个交易日 + Top-5 极端日）；前端采用 Vite 8 Rolldown `codeSplitting.groups` + 路由动态 `import()` 懒加载。

---

## 6. 每次提交/完成任务前的自检清单

- [ ] 是否严格符合 [docs/phase1-requirements-design.md](docs/phase1-requirements-design.md) v2.2，未在评估实验室耦合具体 EA 源码、未引入网页端下单/强平或微服务拆分？
- [ ] `alpharsix-engine` 与 `alpharsix-indicator` 是否均保持零 `alpharsix-ai` / `alpharsix-backtest` / Spring / LangChain4j / 数据库 / Web 框架 / MT5 桥接依赖？
- [ ] AI 模块是否严格遵守 Prompt 时间与绝对价脱敏、`SHA-256` 确定性缓存、`Mock` 单测、超时降级与严禁解除 `HALT` 红线？
- [ ] 指标提醒引擎是否通过了前缀不变性单测（`StreamingIndicatorEngineTest`）、`VAL <= POC <= VAH` 校验与 `HALT` 状态强制静默提醒校验？
- [ ] MT5 策略控制面是否通过 `Mt5StrategyControlTest`（双确认同步、`MICRO HALT` 护盾、`AUTO_ALPHARSIX`、日亏保护与 REST 链路）且保持只控开关、只读盈亏边界？
- [ ] 是否通过了 **8 周期前缀不变性单测**、状态机双向滞回测试、休市重置测试与时区转换测试？
- [ ] 是否使用 Java 25 LTS 在 Docker 内成功完成 `docker compose build` 与全套测试通过？
- [ ] 涉及阈值、指标参数、品种参数或时区规则时，是否全部外置到 `config/*.yaml` 而非硬编码？
- [ ] 如变更了核心架构、模型字段、指标公式或验收红线，是否已同步更新 `docs/phase1-requirements-design.md` 与本 `AGENTS.md`？

## 7. AlphaRsiX 研究增量（隔离验收）

研究与重构任务可从 [AlphaRsiX 文档索引](docs/v3.0/README.md) 定位 04 §1.3 的实施顺序与优先级、05 的工程目录对照、06 的盈利因子方案、07 的预登记模板、08 的 P0 验收差距、09 的 P1/P2 受控自进化与自适应策略提案（`R19 / E06 / AT19`）以及 10 的 XAUUSD 单品种先行与多市场扩展方案。以 v2.2 及其研究增量为生效依据，目标目录、自进化提案和待评审参数不代表已经实施或批准；单品种先行必须通过通用 `1..N` 配置与声明式规则实现，严禁在核心引擎编写黄金特化分支；后续任何受控自进化扩展均不得突破零未来泄露、保留区物理隔离、人工审批发布、禁止盘中自动改参、禁止远程下单及禁止解除 `HALT` 等核心红线。

依照 [v2.2 研究增量](docs/phase1-requirements-design.md#alpha-p0) 和 [P0 实施记录](docs/alpha-p0-acceptance.md)，保留原有 17 个页面、六模块与 8 张表。新增研究页 `/research`、离线 `AlphaReplay` 和 `alpharsix-research`。受管研究默认关闭，独立 Flyway V2～V4 只在显式启用研究的隔离库运行。禁止把保留区、研究原始分区和机器凭据放入 dashboard_data。旧实验和 MT5 控制授权均不随研究服务启动重放。研究变更需执行 `bash alpharsix-research/check_sdk.sh` 和 `bash alpharsix-research/verify.sh`。合成样本只能用于流程验收。


