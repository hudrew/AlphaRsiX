# AlphaRsiX 工程目录与重构边界

[文档索引](README.md) · [02 技术架构 §3.1](02-AlphaRsiX-技术架构设计说明书.md) · [08 验收与状态跟踪](08-AlphaRsiX-P0差距与验收跟踪.md) · [18 α-Rsi 总体架构](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)

> 2026-12-20 同步系统现状：已移除原独立盈利因子研究目录（`alpharsix-research/`）、Java `backtest/research` 包、控制面 `/research` 与对话研究链路及 `server/src/main/resources/research/` 迁移脚本；新增离线 α-Rsi 策略自进化工作台（`alpharsix-rsi-agent/`、`AlphaRsiController`、`/alpha-rsi`、`V7__alpha_rsi_evolution.sql` 与 `scripts/mql5/AlphaRsi/`）。

## 1. 工作区目录

工作区根目录为 `AlphaRsiX`，包含 Java 主工程、Vue 前端工程、可选的 Python α-Rsi 离线协处理器，以及公共文档、运维/MT5 脚本和运行输入目录。通过 [主工程 POM](../../alpharsix/pom.xml) 构建六个 Maven 模块，通过根 [Compose](../../docker-compose.yml) 编排。

```text
AlphaRsiX/
├── alpharsix/               Java 25 模块化单体主工程（6 个 Maven 模块）
│   ├── common/              公共模型、工具与 SPI（零非测试外部依赖）
│   ├── engine/              八周期状态机与行情识别（仅依赖 common）
│   ├── indicator/           技术指标与提醒判定（仅依赖 common）
│   ├── backtest/            数据加载、行情源、离线回测 CLI、MT5 领域与通知
│   ├── extensions/          AI 扩展与顾问服务
│   ├── server/              Spring Boot 控制面、REST/SSE、鉴权、定时任务与 Flyway 迁移
│   ├── contracts/           OpenAPI 快照、清单与契约样例
│   └── test-fixtures/       隔离测试的固定配置
├── alpharsix-web/           Vue 3 + TypeScript + Vite + Element Plus + ECharts 前端与 Nginx
├── alpharsix-rsi-agent/     可选本机 Python FastAPI α-Rsi 离线归因与 AI Harness 协处理器
├── docs/                    Phase 1 规格、v3.0 专题文档与历史归档
├── scripts/                 MT5 桥接/Tester/AlphaRsi MQL5 插槽、跨资产发布与运维探活脚本
├── config/                  Compose 运行配置
├── data/ · output/          本机行情输入与运行产物
└── docker-compose.yml · README.md · AGENTS.md
```

## 2. 源码与制品归属

六个 Maven 模块使用标准的 `src/main` 和 `src/test`。Java 父 POM 的制品名为 `alpharsix`，子模块统一使用 `alpharsix-` 前缀。

| 架构职责 | 源码位置 |
|---|---|
| 公共模型、行情识别、指标 | [common](../../alpharsix/common)、[engine](../../alpharsix/engine)、[indicator](../../alpharsix/indicator) |
| 数据加载、外部行情源与离线回测 CLI | `backtest` 的 [loader](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/loader)、[datasource](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/datasource)、[BacktestRunner](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/BacktestRunner.java) 与 [SymbolBacktestPipeline](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/SymbolBacktestPipeline.java) |
| 应用服务、REST/SSE 控制器与任务管理 | `server` 的 [service](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/service)（含 `BacktestTaskRecord`、`AlphaRsiService`、`AlphaRsiStore`）与 [controller](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/controller)（17 个控制器，含 `AlphaRsiController`） |
| 数据库基线与 Flyway 增量迁移 | [schema.sql](../../alpharsix/server/src/main/resources/db/schema.sql)（V1 八表基线）与 [db/migration](../../alpharsix/server/src/main/resources/db/migration)（已落地 V2～V12，含 α-Rsi `V7`～`V12`；`V13` 多周期/选参持久化蓝图见 [25 方案](25-AlphaRsiX-多周期多参数与AI双模式自进化研究方案.md)） |
| AI、MT5 与通知 | [extensions](../../alpharsix/extensions) 负责 AI；MT5 与通知领域实现归 `backtest` 与 `server`；本机端工具见 [scripts](../../scripts)（含 [MQL5 AlphaRsi](../../scripts/mql5/AlphaRsi/README.md)） |
| OpenAPI 与契约样例 | [contracts](../../alpharsix/contracts) |
| 看板前端 | [alpharsix-web](../../alpharsix-web)（19 条有效页面路由；Store 拆分至 `stores/modules/` 与 `stores/alphaRsiStore.ts`；布局抽离至 `components/layout/` 与 `components/AppErrorBoundary.vue`；MT5 指引抽离至 `components/mt5/`；诊断日志归 `utils/diagnostics.ts`；α-Rsi 五步工作台位于 `views/AlphaRsiView.vue` 与 `components/alpha-rsi/`；`vite.config.ts` 内置后端离线 503 Fail-Closed 容错开发代理） |
| α-Rsi 离线协处理器 | [alpharsix-rsi-agent](../../alpharsix-rsi-agent/README.md)（本机 `127.0.0.1:8095`，仅通过回环 REST/SSE 与 `alpharsix-server` 通信） |

`engine` 与 `indicator` 各自只依赖 `common`，禁止引入 Spring、AI、数据库、网络或 MT5 依赖。

[schema.sql](../../alpharsix/server/src/main/resources/db/schema.sql) 是 V1 基线，Compose `postgres` 初始化与 `server` 打包均使用该文件。根 `config/` 供运行实例使用，[test-fixtures/config](../../alpharsix/test-fixtures/config) 供隔离测试使用。

## 3. α-Rsi Python 协处理器目录（`alpharsix-rsi-agent/`）

`alpharsix-rsi-agent` 是可选的离线研究与 AI Harness 协处理服务（Docker Compose `rsi` profile），不替代 Java 模块化单体，不持有实盘或下单权限：

| 目录 | 负责什么 |
|---|---|
| `src/alpharsix_rsi/domain/` | 领域 Schema、安全策略与异常定义 |
| `src/alpharsix_rsi/analytics/` | 确定性归因分桶与统计分析（如 `bucketing.py`） |
| `src/alpharsix_rsi/harness/` | 盲测隔离守卫（`holdout_guard.py`）、MQL5 静态安检（`mql5_auditor.py`）与验证门禁（`gates.py`） |
| `src/alpharsix_rsi/agents/` | 归因分析与候选提案 Agent 节点（如 `analyst.py`） |
| `tests/` | 单元测试与接口集成测试（`unit/`、`integration/`） |

## 4. 改动从哪里开始

| 任务 | 首选入口 | 不允许连带改变 |
|---|---|---|
| 核心行情识别、指标或 FSM | [common](../../alpharsix/common)、[engine](../../alpharsix/engine)、[indicator](../../alpharsix/indicator)；改动前先核对 v2.2 与 AGENTS.md | 不引入外部框架/AI/数据库/MT5 依赖，不为黄金写特判分支，不破坏前缀不变性与 `HALT` 静默 |
| 数据源、回测与看板发布 | `backtest`（`datasource/`、`report/`、`BacktestRunner`）与 `server`（`DataSourceController`、`TaskAndRunController`、`DashboardGeneration`） | 不覆盖活跃发布批次，不用合成或陈旧数据冒充实时行情 |
| 控制面鉴权、配置与持久化 | `ApiAuthFilter`、`ConfigController`、`db/migration/` 及对应集成测试 | 不复用 MT5 桥接凭据，不重写历史已执行的 Flyway 迁移，不把原始 Tick 写入关系库 |
| 前端页面、路由与状态管理 | [路由](../../alpharsix-web/src/router/index.ts)、[菜单](../../alpharsix-web/src/config/adminMenu.ts)、`stores/modules/`、`views/` | 保留离线零 CDN，复用 `api/client.ts` 与共享组件，不向静态目录暴露私有数据 |
| α-Rsi 策略自进化与归因 | [18 总体架构](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)、`AlphaRsiController`、`AlphaRsiService`、`AlphaRsiView.vue`、`alpharsix-rsi-agent/`、`scripts/mql5/AlphaRsi/` | 不触碰或泄露 `HOLDOUT`，不污染 `common`/`engine`/`indicator`，严禁自动热改实盘或越权下单 |
| 运维监控与通知 | `SystemView.vue`、`SystemStatusService`、[独立探活手册](../../scripts/monitoring/README.md) | 默认关闭外部探活，监控不反向控制 MT5 开关 |

## 5. 验证

从工作区根目录执行主工程与前端验证（详见 [根 README](../../README.md) 与 [AGENTS.md §5](../../AGENTS.md)）：

```bash
docker compose --profile backtest --profile db --profile redis --profile rsi config --quiet
mvn -B -ntp -f alpharsix/pom.xml clean verify
cd alpharsix-web && npm run typecheck && npm test && npm run build
```

如改动了 `alpharsix-rsi-agent/`，另行在该目录下运行 `pytest` 验证单元与接口回归。Compose 项目标识保持为 `market-alpharsix-web`。
