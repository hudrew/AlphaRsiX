# AlphaRsiX 工程目录与重构边界

[文档索引](README.md) · [02 技术架构 §3.1](02-AlphaRsiX-技术架构设计说明书.md) · [08 实施跟踪](08-AlphaRsiX-P0差距与验收跟踪.md) · [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) · [10 XAUUSD 先行与多市场扩展](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)

## 1. 工作区目录

工作区根目录为 AlphaRsiX。Java、Vue 和 Python 各有自己的工程目录，公共文档、运维脚本和运行输入集中在根目录。通过 [主工程 POM](../../alpharsix/pom.xml) 构建六个 Maven 模块，通过根 [Compose](../../docker-compose.yml) 编排。完整目录树见 [根 README](../../README.md) 与 [AGENTS.md §3](../../AGENTS.md)。

## 2. 源码归属

六个 Maven 模块使用标准的 `src/main` 和 `src/test`。下表把 02 §3.1 的架构职责映射到现有 Maven 模块。Java 父 POM 的制品名为 `alpharsix`，子模块的制品名统一使用 `alpharsix-` 前缀。

| 架构职责 | 源码位置 |
|---|---|
| 公共模型、行情识别、指标 | [common](../../alpharsix/common)、[engine](../../alpharsix/engine)、[indicator](../../alpharsix/indicator) |
| 市场规则和数据适配 | backtest 的 [loader](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/loader)、[datasource](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/datasource) 和 ResearchPartition |
| 因子、结算与研究 CLI | backtest 的 [research 包](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research)。旧 CLI 入口为 [BacktestRunner](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/BacktestRunner.java) |
| 应用服务与协议 | server 的 [service](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/service)、[controller](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/controller) 和 [Flyway 资源](../../alpharsix/server/src/main/resources/research) |
| AI、MT5 与通知 | [extensions](../../alpharsix/extensions) 负责 AI。MT5 与通知 Java 实现归 backtest，客户端工具从 [scripts](../../scripts) 进入 |
| OpenAPI 与研究样例 | [contracts](../../alpharsix/contracts) |
| 看板、统计与隔离验证 | [alpharsix-web](../../alpharsix-web)、[alpharsix-research](../../alpharsix-research/README.md) |

engine 与 indicator 各自只依赖 common。[因子检查](../../alpharsix-research/tools/_internal/check_sdk.sh) 仅用三个核心 JAR 单独编译 AlphaSampler。在常规 Maven 构建中，采样、结算与研究 CLI 编入同一回测制品。

[schema.sql](../../alpharsix/server/src/main/resources/db/schema.sql) 是 V1 基线，Compose 和 server 打包均使用该文件。根 `config/` 供运行实例使用，Java 工程下的 [固定配置](../../alpharsix/test-fixtures/config) 供隔离构建与合成回放使用。

## Python 研究入口与打包

Python 研究实现按职责放在 `alpharsix-research/alpharsix_research/`。该目录是源码组织边界，不是新的服务、安装流程或物理数据权限边界。

| 层 | 负责什么 |
|---|---|
| `data/` | 数据接入、格式和输入契约 |
| `replay/` | 回放所需的读写、执行及对账 |
| `evaluation/` | 统计检验、评分与评估 |
| `factors/` | 因子、候选筛选与组合 |
| `runtime/` | 任务编排和受控运行入口 |

研究命令统一经 `alpharsix-research/tools/research_cli.py COMMAND`，验收统一经 `alpharsix-research/tools/verify.sh {l1|l2|l3}`。旧根目录和 `legacy-cli/` 转发入口已移除；只变更入口路径，不变更参数、依赖锁或已冻结逻辑。已有计划任务参照[迁移手册](../../alpharsix-research/docs/local-command-migration.md)修改。DEV 输入校验仍不能证明原始报价来源，TRAIN/HOLDOUT 权限与签名域保持原样。隔离打包递归收集包内的 `.py` 文件并保留相对路径，其他产物不因此进入包。操作见[研究运行指南](../../alpharsix-research/README.md#核对隔离打包)。

## 3. 改动从哪里开始

| 任务 | 首选入口 | 不允许连带改变 |
|---|---|---|
| 新增候选因子 | 先在 [研究方案](06-AlphaRsiX-盈利因子研究方案.md) 指定编号、输入时点、方向、基线和反例，再在采样层与 Python 读者扩展版本 | 不给因子读取未来标签、盲测目录、AI 结果或业务 EA 的能力 |
| 修改成本、汇率、延迟或退出视界 | [config](../../alpharsix/test-fixtures/config/alpha-001.yaml)、AlphaSettlement、Python 独立核算和手算夹具 | 不覆盖旧报告，不将收益回传给分类器或修改三维评分 |
| 修改研究授权或租约 | ApiAuthFilter、ResearchController、[研究迁移](../../alpharsix/server/src/main/resources/research)及角色测试 | 不复用桥接凭据，不把外部调用包进数据库事务，不回写已执行的 V1～V4 |
| 新增研究交互 | [研究页](../../alpharsix-web/src/views/ResearchView.vue)、[路由](../../alpharsix-web/src/router/index.ts)、服务端受权接口 | 不把原始分区放进 dashboard_data，不把研究审核变成交易授权 |
| 调整核心算法、模型或验收红线 | 先评审 v2.2 与 AGENTS，核对所有调用方，明确新旧版本 | 不为改善一个实验改写公共阈值或引入单一黄金分支 |
| 扩展受控自进化或行情自适应路由（P1/P2） | 先遵循 [09 方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md)，离线进化限定在 `alpharsix-research` + `extensions` 提案层，在线路由限定在 `Mt5StrategyControlService` 开关表 | 不向 `engine`/`indicator` 注入反馈依赖，不触碰保留区，不盘中热改参数，不绕过人工审批与 `HALT` 护盾 |
| 泛化品种池 / 单品种先行（如 XAUUSD）与新市场接入 | 先遵循 [10 方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)，改动 `AlphaReplay`、`ResearchPartition`、`AlphaSettlement`、`research.py` 及独立 Plan YAML（如 `xauusd-pilot.yaml`） | 不在 `engine`/`indicator` 写单一黄金分支，不破坏既有 4 品种 `alpha-001.yaml` 与 `verify.sh` 回归 |

## 4. 验证

从 [工作区指南](../../README.md) 执行构建和隔离验证。检查六模块、SDK、旧接口、页面、基线摘要、研究报告与 PostgreSQL 受管流程。部署步骤需使用目标环境的实际挂载路径，Compose 项目标识为 `market-alpharsix-web`。

Python 单测按模块存放于 [alpharsix-research/tests/](../../alpharsix-research/tests/)，验收脚本入口统一放在 `tools/`，集成验收材料位于 `tests/integration/`。局部手册、性能基准和验收证据分别放在 `docs/`、`benchmarks/` 和 `evidence/`。
