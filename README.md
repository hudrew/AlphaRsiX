# AlphaRsiX

AlphaRsiX 将行情研判、多周期评估回测、MT5 工作台、α-Rsi 离线策略自进化工作台和运维监控放在同一套控制台中。开发前先读 [AGENTS.md](AGENTS.md)；找功能、设计依据或验收状态，从 [v3.0 文档索引](docs/v3.0/README.md) 进入。以下入口描述的是仓库实现，不代表生产已部署。

| 工作内容 | 从哪里开始 |
|---|---|
| Java 内核、离线评估、应用与接口 | [主工程 POM](alpharsix/pom.xml) · [源码与制品对照](docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md) |
| 看板前端 | [前端构建](alpharsix-web/package.json) · [路由](alpharsix-web/src/router/index.ts) |
| α-Rsi 策略自进化工作台与协处理器 | [协处理器运行指南](alpharsix-rsi-agent/README.md) · [总体架构](docs/v3.0/18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md) · [全链路闭环方案](docs/v3.0/22-AlphaRsiX-AlphaRsi全链路整改与闭环实施方案.md) · [MQL5 插槽规范](scripts/mql5/AlphaRsi/README.md) |
| 黄金事件三秒顺势研究试点（独立 DEMO） | [试点方案](docs/news-event-momentum-pilot.md) · [独立 DEMO EA 说明](scripts/mql5/AlphaRsiNewsDemo/README.md) |
| 行情与运维 | [行情时效与数据边界](docs/live-input-isolation.md) · [行情链路排障](docs/v3.0/14-AlphaRsiX-行情链路监控.md) · [独立探活](scripts/monitoring/README.md) |
| Windows 开发辅助 | [Gemini Local Master Hub / gemini-pc-mcp 使用教程](docs/gemini-windows-mcp.md) |
| 多 Agent 协作与记忆 | [共享项目状态](PROJECT_STATE.md) · [Git 变更检查与交接](docs/project-memory.md) |
| 验收与状态跟踪 | [实施与验收方案](docs/v3.0/04-AlphaRsiX-项目实施与验收方案.md) · [验收进度与状态跟踪](docs/v3.0/08-AlphaRsiX-P0差距与验收跟踪.md) |

## 本地验证

从工作区根目录在 WSL2 Ubuntu 24.04 或本机环境中执行。构建需要 Java 25、Maven、Node 24 以及 Docker/Compose；运行可选的 α-Rsi 本机协处理器与 MT5 Tester 代理测试需要 Python 3.12+。

```bash
docker compose --profile backtest --profile db --profile redis --profile rsi config --quiet
mvn -B -ntp -f alpharsix/pom.xml clean verify
cd alpharsix-web && npm run typecheck && npm test && npm run build
```

若修改了 `alpharsix-rsi-agent/`，可在该目录下运行 `uv run pytest && uv run ruff check && uv run mypy src` 校验离线归因、BH-FDR 因子挖掘、Stage-0 预筛、四道裁判门、MQL5 静态审计与盲测隔离逻辑；若修改了 `scripts/mt5-tester-agent/`，运行 `pytest` 校验隔离四阶段回测漏斗。

Java 镜像从工作区根目录构建，前端镜像从 `alpharsix-web/` 构建，α-Rsi 协处理器镜像从 `alpharsix-rsi-agent/` 构建。打开 `alpharsix/pom.xml` 导入 Java 六个模块，命令行构建使用 `mvn -f alpharsix/pom.xml verify`。数据库基线位于 [服务端标准资源目录](alpharsix/server/src/main/resources/db/schema.sql)，增量迁移位于 `alpharsix/server/src/main/resources/db/migration/`（V2～V11），应用打包和 PostgreSQL 初始化使用同一份基线文件。

使用回测 CLI 的 `--db-url` 时，先用同一个 PostgreSQL 库启动开启 `ALPHARSIX_DB_ENABLED=true` 的控制面，等 Flyway 完成普通库迁移。Compose 的 `db` profile 只负责初始化 V1 基线。升级、历史数据识别及 Webhook 密钥要求见[数据库设计说明书](docs/v3.0/03-AlphaRsiX-数据库与表字段设计说明书.md#phase1-archive)，α-Rsi 补充表结构（V7～V11）见[α-Rsi 数据库补充设计](docs/v3.0/21-AlphaRsiX-AlphaRsi数据库表与字段补充设计说明书.md)。

```bash
docker build -f alpharsix/Dockerfile .
docker build ./alpharsix-web
docker build ./alpharsix-rsi-agent
```

设计文档集中在 `docs/`，共享无量纲因子配置位于 `config/alpha-rsi-factors.yaml`，运维和 MT5 工具集中在 `scripts/`（含 [MQL5 目录索引](scripts/mql5/README.md)）。根 `config/`、`data/`、`output/` 供 Compose 运行时使用。隔离测试读取 `alpharsix/test-fixtures/config/` 并使用临时数据库。原独立盈利因子研究目录（`alpharsix-research/`）及对应控制面接口已退场，相关文档（`docs/v3.0/06`–`13`）保留作历史参考。
