# AGENTS.md — 工程开发与防跑偏约束指南

> 本文件为所有参与 AlphaRsiX 开发的 AI Agent 与工程师的**强制行为准绳**。  
> 唯一生效规格：[docs/phase1-requirements-design.md](docs/phase1-requirements-design.md)（v2.2 及研究增量），演进导航见 [docs/v3.0/README.md](docs/v3.0/README.md)。  
> **核心工程信条**：严守因果隔离与风控红线，坚持**代码简洁可维护、消灭冗余、复用优先不重复造轮子、合理使用设计模式**。

---

## 1. 项目定位与阶段边界（严禁跑偏）

* **当前定位**：Phase 1 + 隔离态 P0 研究增量——多品种全 8 周期行情识别引擎 + 纯 Java 25 流式技术指标与提醒引擎 + 策略无关三维准确率评估实验室 + 本机 MT5 策略开关/只读实盘监控与独立回测存档 AI 诊断工作台 + Vue 3（17 原有业务页 + `/research`）后台 + 隔离研究验证底座（`alpharsix-research`）。
* **多品种与全周期**：通用 `1..N` 架构，原生覆盖 12 个外汇/贵金属品种并支持配置化单品种先行（`xauusd-pilot.yaml`）与新市场扩展；参数由 `instruments.yaml`（`InstrumentSpec`）与声明式市场规则驱动，**严禁单一黄金特化分支或 `spreadUsd` 硬编码**。全 8 周期齐备：L1 `MICRO`（S30~M5）、L2 `M5/M10/M15/M30/H1`、L3 `H4/D1`。
* **Out of Scope（严禁引入）**：禁止在评估实验室耦合具体 EA（`EA1/EA2/v3.15`）源码；禁止拆分为微服务（坚持**模块化单体**）；禁止网页端或 Java 后端执行远程下单、改单或强平，禁止接入实盘 Netty 交易服务端或多源商业实盘行情网关。

---

## 2. 不可违背的工程红线（Hard Guardrails）

### 2.1 零未来函数与严格因果（最高优先级）
1. **编译期物理隔离**：`alpharsix-common` 零非测试依赖；`alpharsix-engine` 与 `alpharsix-indicator` **仅允许依赖 `alpharsix-common`**，严禁依赖 `backtest`/`extensions`/`server`/Spring/LangChain4j/Hutool/Lombok/DB/网络 IO（`check_contracts.py` 强制校验）。
2. **采样器边界**：`AlphaSampler`、`BaseFeatureSampler` 与 `MicroEventSampler` 仅用 `common+engine+indicator` 核心 JAR 独立编译（`check_sdk.sh` 校验），严禁引用 `AlphaReplay`/`AlphaSettlement`/`BaseTableExporter`/`MicroTableExporter`/`.labeler.`/`.metrics.`。
3. **前缀不变性与预热校验**：修改特征、聚合、FSM、指标或采样器必须通过 `PrefixInvarianceTest`（`[0..T]` 与 `[0..T+N]`、`N>=5000` 全 8 周期 bit-for-bit 一致）、`StreamingIndicatorEngineTest`（Bar 前缀不变、`VAL<=POC<=VAH`、`HALT` 静默）、`BaseTableExporterTest` 与 `MicroTableExporterTest`；`seedHistoricalBar(Bar)` 必须断言 `closeTimeUtcMs <= firstTickUtcMs`，预热期禁发提醒。

### 2.2 模块依赖与可插拔 SPI
* **单向依赖锁死**：`alpharsix-common` ← `engine` / `indicator` / `extensions`（AI 认知层，`com.quant.alpharsix.ai`）← `backtest`（评估/数据适配/研究/MT5 领域）← `server`（Spring Boot 4.2.0 控制面）。
* **维护 `alpharsix-common/spi` 契约**，禁止主流程写死具体实现：6 大核心 SPI（`MarketDataFeed`、`AlpharsixClassifier<F>`、`AlpharsixEventPublisher`、`AiAlpharsixAdvisor`、`StrategyRouter`、`AlertNotifier`）+ 2 个基础 SPI（`MultiTimeframeAlpharsixDetector`、`HotStateStore`）。

### 2.3 数据精度、时区与热路径纪律
1. **尺度解耦与 UTC**：`rawTickSize` 仅记入 `DataQualityStats`，严禁用于缩放阈值；价格尺度绑定 `InstrumentSpec.pipSize`，`priceEpsilon = pipSize * 0.1`。MT5 时间须经 `BrokerTimeConverter`（默认 `US_DST_EET`）转 `utcTimestampMs`，容器/JVM/脚本统一 `TZ=UTC` 与 `-Duser.timezone=UTC`。
2. **热路径零装箱与流式处理**：Tick CSV 必须流式逐行读取；窗口使用原始类型环形数组（`PrimitiveTickRingBuffer`/`RollingMedianWindow`/`SecondGridSampler`）与零装箱 SoA（`CompactEvalSeries`），单品种 6 个月全 8 周期回放 2~4 分钟、堆 `<= 1GB`。
3. **休市与冷启动**：空周期跳过不补平盘空 Bar；`D1` 默认纽约收盘日切（UTC 22:00）；相邻 Tick 间隔 `> 300s` 触发 `resetShortWindows()` 仅重置 `MICRO` 短窗/BOCPD/未闭合 M1 并开启 300s 保护，保留 60m 基线与 `M5~D1` 历史 K 线；`HALT` 抢占 `MICRO`，在 `M5~D1` 仅叠加 `executionHaltActive = true`，严禁抹除大周期状态。

### 2.4 核心量化精度与多品种适配
* 波动分母用中位数 TR（`Median_60(TR_M1)`/`Median_20(TR_T)`），`MICRO` 叠加 `ATR_H1(20)/sqrt(60)` 托底，`Z_tick = min(Z_30m, Z_24h)`；`MICRO` 入 `HIGH_VOL_TREND` 须过 `PB_30s < 0.25` 与 `15m` 外沿（`Pos_15m > 0.80` 或 `< 0.20`）。
* `HIGH_VOL_CHOP` 禁止用 30s 首尾差判向，统一按 `Pos`（`>0.75` 偏空、`<0.25` 偏多、中轴中性）并结合 $F_{120s}$；`M5~D1` 趋势用 `ADX>28` 或 `(ADX>20 && ΔADX>0)` 配 Donchian(10) 与 `volPercentile`；灵敏度遵循 `global defaults → InstrumentProfile → 极少 symbolOverrides` 三层继承并经 OOS 盲测确认。

### 2.5 AI 认知辅助（`alpharsix-extensions`）
* **禁热路径调用**：严禁在 `onTick()` 同步调大模型，仅在灰区复核、`M15~D1` 收盘、高危新闻、按需诊断及 MT5 回测复盘异步触发。
* **双框架分工**：Spring AI Alibaba 2.1.0.1 负责 DashScope 与 `StateGraph` 编排；LangChain4j 1.24.x 负责强类型 `AiServices`、`@Tool`、RAG 与 OpenAI/DeepSeek/Ollama 路由。
* **防泄露与安全降级**：回测 Prompt 脱敏公历日期与绝对价格（仅传相对步长、UTC 盘口与 ATR 归一化序列）；`SHA-256` 缓存复现；`EmpiricalRagBuilder` 禁用 OOS；并行 `@Tool` 用 `ThreadLocal` 隔离；CI 强制 `Mock`；超时（`>2s`）或异常回退纯量化，**AI 永无权解除 `HALT`**。

### 2.6 流式指标、提醒、存储与观测
* `StreamingIndicatorEngine`/`KeyLevelCalculator`/`OrderFlowTracker` 增量计算全 8 周期指标、关键位共振带与近似订单流，参数外置 `indicators-default.yaml`；`AlertRuleEvaluator`（11 类规则，突破/扫损仅消费收盘前 `prevKeyLevels`）在 `HALT` 时强制静默，外推通知按 `channelId|alertId` 去重、遵循 BJT 免打扰且异常不中断指标流。
* 多源 K 线切换（`KlineDataSourceManager`）+ Quartz 2.5.0 防重复重算；`AdminEventBus` → `SseEventGateway` 推送实时事件；YAML 保存前由 `ConfigHistoryService` 归档 `config/.history/` 支持回滚。
* **冷热分层**：严禁将原始 Tick 写入关系库；V1 基线 8 表统一在 `alpharsix/server/src/main/resources/db/schema.sql`（禁止根目录建 `sql/`），研究增量 Flyway `V2~V8` 位于 `alpharsix/server/src/main/resources/research/` 仅在隔离研究库运行。
* 普通库增量位于 `db/migration/`。CLI 落库前须完成普通库迁移。归档批次绑定实际读取的报价摘要和品种规格快照，K 线按输入版本与聚合口径区分，存量来源未知时保留未知标记。PostgreSQL 的 Webhook URL 复用通知密钥加密，环境变量引用可直接保存。

### 2.7 本机 MT5 策略开关、实盘只读监控与独立回测工作台
1. **严格边界**：`Mt5StrategyControlService` 经 SPI `StrategyRouter` 单向消费 `MultiTimeframeSnapshot`，严禁污染 `engine`/`indicator` 或三维评估，严禁远程下单/改单/强平。
2. **零 DLL 心跳与双确认**：`scripts/mql5/AlpharsixBridgeEA.mq5` 调 `POST /api/mt5/bridge/heartbeat`（`X-MT5-Bridge-Token`）上报账户/持仓/平仓与 `MR_MODE_<Magic>` 实际态并写 `GlobalVariable`（协议 v2 保持兼容，协议 v3 原子附带只读 `MR_RISK_MULT_<Magic>` 波动率仓位乘数与 `MR_DIR_BIAS_<Magic>` 大周期方向偏置），业务 EA 经 `AlpharsixSwitchClient.mqh` 读取。开仓许可须完整校验响应后提交，首连/无效响应/超时自动进入只平不开（风险乘数归零），恢复后在线重授权；模式优先级 `全局总开关 → MICRO HALT 护盾 → 日亏熔断 → 单策略/AUTO_ALPHARSIX`，配置外置 `config/mt5-strategies.yaml`，审计写 `output/mt5_audit.jsonl`，由 `Mt5StrategyControlTest` 覆盖。
3. **独立 MT5 回测与存档**：`Mt5BacktestService` + `Mt5BacktestAiService` 隔离于三维评估；`scripts/mt5-tester-agent/mt5_tester_agent.py` 调度本机 `terminal64.exe` 与报告归档，实时净值仅采集接入 `AlpharsixBacktestCurve.mqh` 的本机单次回测（按任务隔离转 UTC），原件保留文件名/字节/SHA-256，配置外置 `config/mt5-backtest.yaml`，由 `Mt5BacktestServiceTest` 覆盖。

---

## 3. 目录结构约定

```text
AlphaRsiX/
├── alpharsix/               Java 25 六模块主工程（pom.xml）
│   ├── common/              零依赖模型、枚举、异常、响应契约与 SPI
│   ├── engine/              纯 Java 25 八周期行情识别内核（零装箱缓冲 + FSM）
│   ├── indicator/           纯 Java 25 流式指标与提醒内核
│   ├── extensions/          AI 认知扩展（Spring AI Alibaba + LangChain4j）
│   ├── backtest/            数据适配、三维评估、研究回放/宽表与 MT5 领域实现
│   ├── server/              Spring Boot 4.2 控制面、framework 共用底座、REST/SSE 与 SQL
│   ├── contracts/           OpenAPI 契约快照与合成样例
│   └── test-fixtures/       隔离验证固定配置（alpha-001.yaml / xauusd-pilot.yaml 等）
├── alpharsix-web/           Vue 3 + TypeScript + Element Plus + ECharts + Nginx
├── alpharsix-research/      Python 3.12 独立统计、因子脚手架与 L1/L2/L3 验收脚本
├── docs/                    Phase 1 v2.2 规格、P0 验收记录与 v3.0 专题文档
├── scripts/                 Windows/WSL 脚本、MQL5 桥接与 MT5 Tester 代理
├── config/                  运行实例外部 YAML 配置（纳入 ConfigHistoryService 归档）
├── data/ · output/          本机行情数据与运行产物
└── docker-compose.yml · README.md · AGENTS.md
```

Java 源码严格归入六模块标准 `src/main` 与 `src/test`（禁止自定义 `compileSourceRoot`）；详细映射见 [05 工程目录与重构边界](docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md)。

---

## 4. 代码简洁性、复用与设计模式规范（Clean & Maintainable Engineering）

> **核心目标**：代码必须**短小清晰、职责单一、零重复拷贝、易于演进**；优先复用项目现有基座与成熟依赖，杜绝复制粘贴式开发与过度封装。

### 4.1 简洁优先与可维护性铁律（KISS / SRP / YAGNI）
1. **严控函数与类粒度**：单方法原则控制在 **40~60 行内**、嵌套 **≤ 3 层**，善用**卫语句（Early Return）**扁平化分支；拒绝「上帝类 / 臃肿 Controller / 千行 Vue 页面」——Controller 只做入参校验与委派，复杂服务按内聚职责拆分为协作者（参考 `Mt5BacktestService` 已拆出 `Mt5BacktestReportParser`、`Mt5BacktestDiagnosticExtractor`、`Mt5BacktestJobFiles`）。
2. **数据驱动替代分支堆积**：阈值、品种参数、费率、数据源与告警规则一律声明式外置到 YAML 或枚举/映射表，禁止用冗长 `if-else`/`switch` 硬编码业务差异。
3. **现代语言特性去样板**：
   * **Java 25**：值对象/DTO 优先 `record`，有限变体用 `sealed interface` + `switch` 模式匹配，局部清晰类型用 `var`；`server` 合理用 Lombok（`common`/`engine`/`indicator` 坚持零外部依赖纯 Java 25）。
   * **Vue 3 / TS**：统一 `<script setup lang="ts">`，将状态、轮询、SSE、图表生命周期抽离至 `src/composables/use*.ts` 或 `src/utils/`，视图聚焦展示与交互。
   * **Python 3.12**：使用 `dataclass`/`TypedDict`/类型注解与纯函数流水线，避免全局可变状态与脚本拷贝。
4. **三次法则（防过度抽象）**：单点逻辑不强行包装空接口或多余转换层；同类逻辑出现 **≥ 2~3 处**或已有明确多实现扩展点时再提炼共用抽象。

### 4.2 消灭冗余与复用优先：动笔前必查的项目共用资产清单
新增工具方法、接口封装、异常处理、序列化、时间换算、图表或统计逻辑前，**必须先检索并复用以下已有设施，严禁重复造轮子**：

| 层级 | 现有共用资产与路径 | 强制复用规范（禁止重复手写） |
|---|---|---|
| **内核与契约**<br>`common`/`engine` | `common/model`、`common/enums`、`common/util`（`AtomicFileUtils`/`CryptoHashUtils`/`SecretMasker`/`UtcFormatters`）、`engine/buffer`（`PrimitiveTickRingBuffer`/`RollingMedianWindow`/`SecondGridSampler`/`MultiTimeframeBarAggregator`）、`BrokerTimeConverter` | 禁止在指标、采样器或回测中重写环形窗、中位数滑窗、K 线聚合、经纪商时区换算、原子写、SHA-256 或秘钥脱敏。 |
| **控制面基座**<br>`common` + `server/framework` | `ApiResponse`、`PageResult`、`ErrorCode`、`BizAssert`、`BizException`/`AuthException`/`ExternalServiceException`、`ApiResponseBodyAdvice`、`@RawResponse`、`GlobalExceptionHandler`、`@AuditLog`、`ApiAuthFilter`、`TraceIdFilter`、`SseEventGateway` | Controller 直接返回 DTO（自动包装，仅文件流/原协议加 `@RawResponse`），禁止手拼 `Map.of("code",0,...)` 或重复 `try-catch`；校验统一用 `BizAssert`。 |
| **后端工具与依赖**<br>`extensions/ai/util` + `backtest` + `server/framework/util` + `pom.xml` | `JsonYamlMappers`、`JsonYamlUtils`、`SafePathUtils`、`SecretMaskUtils`、`UtcTimeUtils`、`OutboundHttpClientFactory`、`ConfigHistoryService`、`AdminEventBus`；已引入 `Hutool`、`commons-io`、`Resilience4j`、`Caffeine`、Spring `RestClient` | 禁止各处 `new ObjectMapper()`、手写路径防穿越/原子写/SHA-256/脱敏/UTC 格式化；`server` 优先复用工具类与已有库（**严禁**反向引入零依赖内核模块）。 |
| **前端共用资产**<br>`alpharsix-web/src` | `api/client.ts`（`apiRequest`/`downloadApiFile`/`downloadTextFile`/`TFS`/`tfLabel`/`ALPHARSIX_CN`/`DIR_CN`/`DIR_ICON`）、`composables/`（`useECharts`/`usePolling`）、`utils/`（`echarts.ts`/`format.ts`/`healthStatus.ts`）、`stores/`（`alpharsixStore`/`themeStore`）、`components/`（`chart/`、`mt5-backtest/`、`external-sources/` 等） | 禁止散落裸 `fetch('/api/...')`、重复错误解包或复制中文映射；图表统一从 `utils/echarts.ts` 按需引入（禁全量 `import * as echarts from 'echarts'`）；跨页块下沉共用组件。 |
| **研究与验证**<br>`backtest/research` + `alpharsix-research` | `MarketRuleRegistry`、`AlphaSettlement`、`BaseFeatureSampler`、`BaseTableExporter`、`MicroEventSampler`、`MicroTableExporter`、`io_utils.py`、`research.py`、`statistics_alpha.py`、`power_alpha.py`、`factor_harness.py`、`strategy_miner.py`、`slippage_calibrator.py` | 规则、结算、统计与评估以共用模块为单一真源；禁止为单品种或单次实验拷贝整份回放/统计脚本，新因子按插件或配置接入。 |

### 4.3 合理使用设计模式（只解真实变化点、拒绝炫技）

| 设计模式 | 本项目典型落地点 | 适用场景与约束 |
|---|---|---|
| **策略（Strategy）+ SPI** | `MarketDataFeed`、`AlpharsixClassifier<F>`、`KlineDataSourceAdapter`、`AlertNotifier`、`StrategyRouter`、`FeeModel` | 多算法/数据源/通知渠道/费用模型分派，新增即实现并注册，禁改主流程堆 `if-else`。 |
| **工厂 / 注册表（Factory / Registry）** | `KlineDataSourceAdapters`、`OutboundHttpClientFactory`、`MarketRuleRegistry`、AI 模型路由 | 集中装配对象、校验与兜底，隔离调用方与构造细节。 |
| **模板方法 / 流水线（Template / Pipeline）** | 多周期流式聚合、离线回放与宽表导出骨架、Spring AI Alibaba `StateGraph` | 多流程共享固定骨架（预热→校验→因果步进→导出），仅覆写差异步骤。 |
| **观察者 / 发布-订阅（Observer / Pub-Sub）** | `AlpharsixEventPublisher`、`AdminEventBus` → `SseEventGateway` | 解耦状态产出与多端消费（导出/SSE/MT5 护盾/审计），防循环依赖。 |
| **装饰器 / 代理 / AOP 横切** | `ApiResponseBodyAdvice`、`GlobalExceptionHandler`、`@AuditLog`、`TieredHotStateCache`、AI 缓存与降级代理 | 剥离鉴权、响应封装、审计、缓存、超时重试与熔断，保持业务核心纯净。 |
| **状态机（State / FSM）** | `alpharsix-engine/fsm`（双向滞回 + `HALT` 抢占） | 收敛复杂状态迁移、冷却与守卫，禁止散落到外围服务。 |
| **门面（Facade）** | `ExternalDataSourceHub`、控制面聚合 Service | 对复杂子系统暴露简洁粗粒度入口，降低 Controller 与前端编排成本。 |

### 4.4 渐进重构与零死代码纪律
* **聚焦童子军原则**：改动某处时顺手清理范围内重复代码、过长函数与无用变量；**禁止在无关任务中发散式大重构**，保持 Diff 聚焦可回滚。
* **以新代旧即删旧**：抽离共用实现或替换旧逻辑后立即删除废弃副本与死代码，避免双套并存（`legacy-api-routes.txt` 锁定的 150 条兼容路由除外）。

---

## 5. 技术栈与分层验证工作流

* **环境**：Java 25 LTS（Spring Boot 4.2.0 + Virtual Threads + JUnit Jupiter + JaCoCo）、Vue 3.5 / TS 5.9 / Vite 8 / Vitest 4、Python 3.12（`uv` + `pyarrow` + `pytest`）、PostgreSQL 16 + 可选 Redis。在 WSL2（Ubuntu 24.04）优先用 Docker（Temurin 25 + Node 24）保证同构；GB 级 CSV 挂载 WSL ext4 路径，勿放 `/mnt/c/` 做顺序读。

```bash
# L1（秒级）：静态契约（6 模块/内核隔离/双采样器/17+1 页/150 路由）+ Python 单测
UV_OFFLINE=1 bash alpharsix-research/verify_l1.sh

# L2（增量 Java）：纯核心 SDK 与双采样器独立编译 + 核心与研究 JUnit
ALPHA_OFFLINE=1 bash alpharsix-research/verify_l2.sh

# L3（全量隔离验收）：全套 JUnit + Vitest + Pytest + PG 并发/租约/盲测/恢复 + Compose 校验
UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/verify.sh

# 标准镜像构建、Maven 验证与服务启动
docker compose build                                    # 构建并跑完前后端单测
mvn -f alpharsix/pom.xml verify                         # 本地/容器内 Maven 全量验证
docker compose up -d alpharsix-admin alpharsix-dashboard # 启动后台（8089 / 8088）
docker compose --profile db up -d postgres              # 可选启动 PostgreSQL 16
```

---

## 6. 前端后台约束（`alpharsix-web`）

默认回环绑定看板与 Java；远程访问按设计 §2.2.1 显式启用并分离查看、管理与桥接凭据，SSE 用同源鉴权。

* **离线零 CDN**：Vue 3 + TS + Vite 8（Rolldown 分包 + 路由懒加载）+ Pinia 4 + Element Plus + ECharts 5（深空石墨/霜白双主题），`node:24-alpine` → `nginx:alpine` 反代 `/api/` 与无缓冲 SSE `/api/stream/events` 至 `127.0.0.1:8089`。
* **6 大业务域三级后台导航（保留 17 原有业务页 + `/research` 共 18 主路由）**：通过 `config/adminMenu.ts` 统一驱动可折叠三级 `el-menu`、三级动态面包屑、多页签栏（TagsView）与 `Ctrl+K` 全局搜索；主路由保持不变并通过 `query.tab` 精准映射三级子视图（`/datasources` 重定向至 `/external-sources`）。6 大业务域为：指挥总览（`/dashboard`）、实时监控与行情（`/matrix`、`/intel`、`/chart`、`/indicators`、`/calendar`）、MT5 实盘与策略回测（`/mt5-trading`、`/mt5-backtest`）、提醒与预警中心（`/alerts`）、量化评估与数据实验室（`/scorecard`、`/tasks`、`/research`、`/data`）、系统配置与运维（`/instruments`、`/engine-config`、`/indicators?tab=config`、`/intel?tab=schedule`、`/external-sources`、`/ai-center`、`/system` + 精简顶栏实时胶囊与提醒/AI 双抽屉）。
* **行情发布一致性**：实时看板从已提交 manifest 固定同一代路径；新批次仅在导出成功并完整校验后严格原子切换，旧批次保留短期以兼容进行中的读取。禁止逐文件覆盖活跃批次或绕开 Nginx 读权限。历史回放与 CLI 平铺导出保持独立。
* **单一真源与监控/配置解耦**：禁止跨页重复挂载完整业务面板（三盘前瞻归 `/intel`、AI 模型配置归 `/ai-center`、Webhook 通道归 `/external-sources`、宏观风向走 Pinia 缓存）；巨型页面拆分子组件至 `src/components/<domain>/`，`M1/MICRO` 按日期切片懒加载；严格复用 `api/client.ts`、`utils/echarts.ts`、`components/` 与 `composables/`。

---

## 7. AlphaRsiX 研究增量（隔离验收）

* 导航自 [docs/v3.0/README.md](docs/v3.0/README.md)（`04 §1.3` 优先级、`05` 目录、`06` 盈利因子、`07` 预登记、`08` P0 跟踪、`09` 受控自进化提案 `R19/E06/AT19`、`10` XAUUSD 先行与多市场扩展、`11` XAUUSD 短线与超短线原生策略挖掘方案）。提案与待评审参数不代表已实施或批准。
* 保留原 17 页面、6 模块、150 旧路由与 8 张 V1 表；增量含 `/research`、离线 `AlphaReplay`/`BaseTableExporter`（配套 `AlphaSampler`/`BaseFeatureSampler`）、`alpharsix-research`（`research.py`/`statistics_alpha.py`/`power_alpha.py`/`factor_harness.py`）与隔离库 Flyway `V2~V8`。受管研究默认关闭；严禁将 `HOLDOUT`、原始分区或凭据放入 `dashboard_data`；旧实验与 MT5 授权不随研究服务重放；合成样本仅用于流程验收。任何 P1/P2 自进化扩展均不得突破零未来泄露、保留区隔离、人工审批、禁盘中改参、禁远程下单与禁解 `HALT` 红线。
* 受管开发执行器只能领取 `DEV`。研究完成和发布前由服务端从受限只读制品挂载逐文件核验，V5 封存尝试的校验清单摘要。文件 I/O 在数据库事务外执行，最终状态写入在短事务内重新检查凭据、审批和租约。原始报价、保留区和执行器凭据均不得挂载到制品目录。
* 扫损收回研究从固定参考位的同侧首次收回取信号。`sweep_validation.py` 只读取 `first-full-reclaim-v2` 的开发宽表，按同事件、同点差和同退出做主对照，保留统一 UTC 交易日历与未成交原因。开发滚动结果须经过真实成本核验和独立盲测方可用于正式盈利结论。

---

## 8. 每次提交/完成任务前的自检清单

### 架构、因果与安全红线
- [ ] 符合 [docs/phase1-requirements-design.md](docs/phase1-requirements-design.md) v2.2，未耦合 EA 源码、未引入远程下单/强平、未拆微服务？
- [ ] `common` 零非测试依赖、`engine`/`indicator` 仅依赖 `common`，且 `check_sdk.sh`（双采样器）、8 周期/指标前缀不变性、`VAL<=POC<=VAH`、`HALT` 静默与休市/时区测试全通过？
- [ ] AI 遵守时间与绝对价脱敏、`SHA-256` 缓存、`Mock` 单测、超时降级与永不解 `HALT`？MT5 保持只控开关/只读盈亏并通过 `Mt5StrategyControlTest`/`Mt5BacktestServiceTest`？
- [ ] 未泄露保留区/原始分区/凭据至 `dashboard_data`，所有阈值与规则参数外置 YAML？

### 代码简洁、复用与设计模式
- [ ] 新增/改动的函数与组件职责单一、控制流扁平（无深层嵌套、无上帝类/巨型视图），并合理使用 Java 25 / TS / Python 3.12 现代语法？
- [ ] 已优先复用项目现有共用资产（`common`、`engine/buffer`、`server/framework`、`api/client.ts`、`utils/echarts.ts`、研究共用模块），无重复造轮子与复制粘贴代码？
- [ ] 扩展点合理应用策略/工厂/模板/观察者/装饰器/状态机等模式，既无冗长 `if-else` 又无过度抽象，且已清理废弃副本与死代码？

### 验证与文档同步
- [ ] 已按改动范围执行对应验证环（L1 `verify_l1.sh` / L2 `verify_l2.sh` / L3 `verify.sh` 或 `docker compose build`）并全绿？
- [ ] 变更核心架构、模型、共用契约、目录或红线时，已同步更新设计文档与本 `AGENTS.md`？
