# AlphaRsiX 架构收敛与分阶段重构实施方案（AGY 执行）

> 状态：P1（PR A–D）与 P2（P2-1/2/3）核心重构已合入 `main`（`65e3d9d`、`0ad5e0e`，当前基线 `38da481`）；剩余增量热点（`Mt5BacktestService` 任务协调、`AlphaRsiPolicyGuard` 配置仓储、`mt5_tester_agent.py` 模块化、`AiCenterView` / `AlphaRsiStrategyAssetsPane`）按需小步收敛。执行前重新核对最新 SHA、现有实现、正在工作的分支与 [共享项目状态](../PROJECT_STATE.md)。不覆盖其他 Agent 的修改。
>
> 用户意图：保持代码规整、简洁、易扩展；先完成 AGY 正在进行的业务优化，再由 AGY 逐阶段收敛架构。**本方案不授权改动交易参数、策略行为、实盘、数据准入、数据库历史迁移或自动发布。**

## 1. 架构判断

现有模块化单体方向合理，不需要拆微服务，也不需要更换语言、框架、数据库或重写系统。

| 层 | 保留职责 |
|---|---|
| `alpharsix/common` | 领域基础类型、SPI；维持无非测试依赖 |
| `engine` / `indicator` | 逐 Tick 市场判定、指标；仅依赖 common |
| `extensions` | AI 适配、外部扩展 |
| `backtest` | 数据、离线回放、MT5 任务与控制适配 |
| `server` | REST/SSE、鉴权、持久化与应用编排 |
| `alpharsix-rsi-agent` | Python 离线归因、受控候选、统计检验 |
| `alpharsix-web` | Vue 视图、交互与可视化 |
| `scripts/mql5` / Tester Agent | 受控模板、独立执行与实际证据回传 |

Maven 的六个模块依赖方向总体清晰；Python 协处理器与 Java 控制面通过现有协议隔离。问题主要是内部单个服务/页面同时承担多类职责，不是目录数量不够。保持 API、SSE、文件、配置、DB 和交易控制协议兼容。用于大型重构的是以下可测职责拆分，不是按行数机械切割。

## 2. 当前代码热点（基线静态核对）

| 优先级 | 文件/规模 | 已观察到的混合职责 |
|---|---|---|
| P0 前置 | `AlphaRsiPromotionService.java` | HOLDOUT 绑定、候选制品、晋升状态；缺失候选 artifact 仍有回退原始 profile 的路径，可能破坏验证 |
| P1-1 | `AlphaRsiCampaignOrchestrator.java`，1848 行 | 启停/恢复、双循环调度、Tester 回执、统计闸门、L1 变异、候选继承、蒙特卡洛、SSE |
| P1-2 | `Mt5BacktestService.java`，2282 行 | 配置、Agent 心跳/任务、回执与曲线、归档/导入导出、AI 诊断与对比、文件和状态持久化 |
| P1-3 | `ChartView.vue`，2202 行 | 多周期数据请求、同代校验、指标/窗口偏好、图层、绘图、笔记、告警、生命周期 |
| P1-4 | `Mt5BacktestView.vue`，2087 行 | Runner 参数、任务、报告/曲线、归档筛选、AI 评审、场景比较、弹窗/URL 状态 |
| P2-1 | `Mt5StrategyControlService.java`，约 91 KB | 策略控制、连接/心跳、风险判断、配置/账户状态 |
| P2-2 | `KlineDataSourceManager.java`，1362 行；`EconomicCalendarService.java`，1352 行 | 源配置/切换/同步/聚合/持久化；日历 CRUD/采集/解析/预测解释 |
| P2-3 | `AlphaRsiStore.java`，865 行；`AlpharsixPortalContext.java`，457 行 | SQL 多聚合存储；全局装配与服务入口 |

文件位置以当前 Git 树为准。已存在 `AlphaRsiPolicyGuard`、`AlphaRsiPromotionStore`、`AlphaRsiSnapshotStore`、`AlphaRsiSnapshotImporter`、`Mt5ArchiveAnalytics`、`Mt5BacktestAiService`、前端 chart / mt5-backtest 组件；**先复用已有职责，不复制一套近似实现**。

## 3. P0：先可靠、后拆分

P0 是前置验证项，不要求在结构重构 PR 中顺带修业务，尤其 AGY 可能已经处理。用最新代码复核并在独立缺陷 PR 完成：

1. 晋升前必须存在唯一、冻结、可核验的候选源码/参数/数据；候选 artifact 缺失、错误或 profile 不一致应拒绝，不用原始参数替代。HOLDOUT 槽位消耗与登记/派发状态一致；不存在 promotion、品种不一致、任务不可用的场景不得无意义占用槽位。验证一次性盲测事务与失败恢复策略，不重复消费。
2. 用与默认值明显不同的候选参数，核对真实隔离 Tester 的有效配置、实际报告及候选哈希。仅 Mock 或 Java 端入参断言不等于真实回测。
3. 检查已落地的 V11 / 新增待派发记录、预算及回执去重，不覆盖先前业务修复；缺失、失败、重复与重启恢复需有可重复证据。研究只在 DEMO / 独立 Tester，不碰实盘。
4. 禁止降低防过拟合闸门、取消数据隔离、放松白名单或把失败/缺失当成功。

如 AGY 正在修正此链路，等其提交并通过针对性测试后再执行 P1；不可从旧 SHA 重新引入已修缺陷。

## 4. P1：按顺序收敛最重组件

### PR A：自进化实验编排（最高优先）

现有类位于 `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiCampaignOrchestrator.java`。基线中 `runDualLoopOrchestration`（约 201–655 行）、`ingestTesterReceiptAndAdvance`（约 656–1018 行）、`stepCampaign`（约 1285–1480 行）很长，包含多种行为。保持现有 `AlphaRsiService` 门面、控制器和 DTO，逐步提取同一 server 模块内的协作类：

| 顺序 | 建议职责（命名可适应现有结构） | 迁移入口/验收 |
|---|---|---|
| A1 | `CampaignMetricsEvaluator`：纯统计函数、闸门与成本参数校验；明确 Java/Python 的裁判单一真源 | `evaluateGates`、OOS t-stat、相关性、平滑度、trimmed expectancy；先冻结既有黄金样例，新旧结果数值/缺失语义一致。不要在结构 PR 修改门槛。 |
| A2 | `CampaignCandidatePlanner`：父代选择、变异计划、连续无改善/失败计数 | `proposeL1Mutation`、`selectEliteParentTrial`、连续失败计算；同一固定输入与种子、同一候选与预算，来源可追溯。 |
| A3 | `CampaignReceiptHandler`：回执验签/匹配、去重、持久化和下一步意图 | `ingestTesterReceiptAndAdvance`，保留唯一事务与账本；重复、晚到、错候选、失败回执均回归。状态推进仍由单一编排所有者负责，禁止双写。 |
| A4 | `CampaignExecutionCoordinator`：MT5 任务构造与派发，重启恢复/退出/状态转换 | `runDualLoopOrchestration`、start/stop/reconcile；保持现有并发限额和锁粒度，异常/取消不得产生孤儿任务。仅在明确设计后调整事务与外部 I/O 边界。 |
| A5 | 进度事件/蒙特卡洛服务（只在真有独立职责时） | 复用 `SseEventGateway`、已有 Python 实现；保持事件类型/载荷和计算语义，无新增循环依赖。 |

优先抽取纯函数，再抽取一条可测试的状态路径；不要一次移动整类。编排器保留生命周期与状态机授权，外部协作类不自行启动第二个同类调度器，也不各自持有独立锁。评估状态和回执处理的原子性；结构与行为修复必须分开。

### PR B：MT5 回测服务

文件：`alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/admin/Mt5BacktestService.java`。

1. 先抽取 **任务与 Agent 会话协调**：`pollNextJobForAgent`、`registerOrHeartbeatAgent`、`updateJobProgress`、`cancelJob`、AlphaRsi 入队方法。保留现有租约、唯一任务身份、取消和回执授权；不破坏通用回测与 HOLDOUT 隔离。
2. 提取 **回执/证据装配**：`completeJobFromAgent`、原始报告文件、曲线与导出；禁止同一原始报告被多次入库。使用同一 job/candidate 标识，归档失败保持可恢复。
3. 提取 **归档仓储与生命周期**：`importManualArchive`、`autoIngestReport`、`ingestAndStoreArchive`、索引与持久化、删除/收藏。复用已有 `Mt5BacktestReportParser` 和 `Mt5ArchiveAnalytics`；保留 atomic write、保护收藏、路径校验、原始文件不变。
4. AI review / compare / what-if 继续委派 `Mt5BacktestAiService` 和 analytics；外部 facade/REST 请求和响应不变。配置存储、任务存储和归档不得形成循环依赖。

任务状态只能有一处持有，文件 I/O 不为了省代码扩大锁，禁止自动覆盖活跃报告或混合 Mock/真实回测。

### PR C：图表视图

文件：`alpharsix-web/src/views/ChartView.vue`。保留路由和外观，先拆无 UI 逻辑，再拆自然界面的组件：

- 数据加载：提取 `useChartData`（示意），复用已有 latestRequest、usePolling、useSseStream，统一 symbol/timeframe/slice/runId、取消/过期响应及刷新；同一发布批次才渲染，失败不呈现绿色旧状态。
- 图表生命周期：复用 `useECharts`、既有 chartPeriods/chartViewHelpers 等工具，拆 viewport、图层 option 与事件绑定；重建/resize/unmount 无泄漏，不改变图表画线、缩放或固定 Bar 行为。
- 指标/研究工具：复用 chartIndicatorPrefStore、已有 ChartIndicatorDefaultsDialog、ChartDrawingToolbar、价格形态/成交量工具；保留用户默认、隐藏图层、主题、周期、完成 Bar 的因果规则。
- Notes/告警交互单独 composable/组件，保留 symbol/timeframe 作用域、请求竞态防护和文本转义。不要横向引入全局 store 万能状态。
- 每个提取先有组件或 composable 测试，再替换调用点；现有页面只保留组合与布局。

### PR D：MT5 回测视图

文件：`alpharsix-web/src/views/Mt5BacktestView.vue`。

先复用 Mt5ArchiveTreePane、Mt5BacktestSettingsPanel、Mt5BacktestDetailDrawer、Mt5BacktestLiveCurve、Mt5PortfolioCorrelationPanel、Mt5WhatIfSimulatorPanel 等已存在组件，逐步把 Runner 参数/上传、任务轮询/曲线、归档查询与操作、AI review/compare 分离为有明确输入输出的 composable。URL tab、当前选择、loading/error 和权限校验归属唯一，不能因拆组件触发重复提交、重复轮询、旧响应覆写或丢失选中项。页面不变更业务流程和视觉设计。

## 5. P2：后续再做，不与 P1 同时开工

- **MT5 控制服务**：先固化全局开关 → MICRO HALT → 日亏熔断 → 单策略/AUTO 的现行优先级、断线只平不开；再按纯控制决策、账户心跳、策略配置/持久化、运行态查询迁移。此处风险高，没验证不动控制逻辑。
- **Kline 数据源管理**：拆配置/密钥与来源注册、探活和自动选择状态机、同步/发布、文件写入与 warmup 跨域聚合。复用现有数据源适配器；保留 broker 时钟、来源、报价完整性、真实/合成边界和同代发布。
- **经济日历**：拆提供方解析/同步、CSV/存储、模板、事件影响及解释；已有 forecast/impact 类优先复用。保留发布时间、接收时点、历史修订及缺失值；不能让模板或推断变成伪真实事件。
- **存储与装配**：`AlphaRsiStore` 已有 SnapshotStore、PromotionStore，可将试验/战役/诊断 SQL 按聚合继续收敛；事务拥有者不变，先做 PostgreSQL 定向测试。对 `AlpharsixPortalContext` 只拆实际耦合点，不再造一个全局注册表。
- 后续再检查 AI 适配依赖、重复 Map/DTO 映射、基础观测与构建一致性。不要先拆依赖 BOM 或换版本，没有重复验证点不加抽象。

## 6. 验收与协作

每阶段只处理一个核心职责，通常一项 PR；不同 Agent 不同时编辑同一核心类。基于最新 main 开独立分支，查看 [协作与交接](project-memory.md)。量化语义等价比行数重要；重构后不追求每个文件机械少于 N 行，应能明确解释每个类的职责、所有权与输入输出，新增类不能只是转发或复制逻辑。

| 范围 | 已存在的重点测试（按最新代码核实名称） |
|---|---|
| 自进化 | `AlphaRsiServiceTest`、`AlphaRsiControllerTest`、`AlphaRsiStorePgIT`；Python `test_factor_mining_and_closure.py`、`test_holdout_guard.py`、`test_gates_fitness.py`；Tester `test_alpha_rsi_harness.py` |
| MT5 回测 | `Mt5BacktestServiceTest`、`Mt5ArchiveAnalyticsTest`、`BacktestInputSnapshotTest`、相关 Tester Agent 夹具 |
| 图表 | `ChartPeriodViewRefresh.spec.ts`、`ChartViewDefaults.spec.ts`、`ChartDrawings.spec.ts`、`chartLayers.spec.ts`、chartVolumeTools、chartIndicatorPrefStore |
| 回测前端 | `Mt5Diagnostics.test.ts` 及新增交互测试，验证提交/取消、归档、筛选、选中项、重复请求 |
| 数据和日历 | `KlineDataSourceManagerTest`、`DataSourceResilienceTest`、`EconomicCalendarServiceTest`、`CalendarImpactBaselineTest` |
| MT5 控制 | `Mt5StrategyControlTest`，增加重连、熔断、优先级和未知状态反例 |

基线规则以 [AGENTS.md](../AGENTS.md) 为准。推荐定向开发阶段运行（Java 25、现有 Maven/Node/Python 环境；具体模块和方法随 PR 选取）：

```bash
mvn -B -ntp -f alpharsix/pom.xml -pl server -am -Dtest=AlphaRsiServiceTest,AlphaRsiControllerTest -Dsurefire.failIfNoSpecifiedTests=false test
mvn -B -ntp -f alpharsix/pom.xml -pl backtest -am -Dtest=Mt5BacktestServiceTest,Mt5ArchiveAnalyticsTest -Dsurefire.failIfNoSpecifiedTests=false test
cd alpharsix-web && npm run typecheck && npm test && npm run build
```

Python 及 Tester 按仓库规范在各自目录执行 `uv run pytest` / `pytest`，静态检查按改动域匹配。上述命令是实施指引，本次只审查没有运行这些业务测试。Java 结构边界变动完成时按 AGENTS 执行相应 `clean verify`；真实数据库、Windows MetaEditor、DEMO 和 Tester 是独立验收，不用 Mock 结果替代。最少验收：受影响测试通过、对照 API/DTO/SSE/文件协议、异常路径与行为等价；未运行写明原因。

如 Gemini 网页端只能修改文件、不能调用终端：由具有明确权限的本地 Antigravity/Codex、现有隔离测试机手动执行上述命令，或由 Dot 在可用测试环境进行定向验证；记录实际运行命令、退出码与摘要。不要伪造测试通过，也不要为了测试自动开启收费 GitHub Actions、登录实盘或访问公司资源。若环境缺依赖或未授权，先提交候选分支和精确阻塞信息，等验证成功后再按用户授权合并。

## 7. 给 AGY 的执行指令

> 先完成并提交正在处理的自进化业务优化，确认最新 main 和未合并分支。阅读 AGENTS.md、PROJECT_STATE.md 和本方案，复核 P0 是否已修；不重复改已完成问题。按 A1→A2→A3→A4→A5、B、C、D，再 P2 的顺序做小步、行为保持重构。任何分支均不得自动覆盖他人修改、引入新业务或改交易阈值。每阶段提交 PR，写明基线、涉及文件、测试证据、未验证项和回退点；合并遵循用户当次授权。遇到真实 Tester 或盲测证据缺失，明确未验证，不宣称盈利。若当前实现已有更合适的拆分，说明原因后复用。
