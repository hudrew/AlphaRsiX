# AlphaRsiX

AlphaRsiX 将行情研判、隔离因子研究、MT5 工作台和运维监控放在同一套控制台中。开发前先读 [AGENTS.md](AGENTS.md)；找功能、设计依据或验收状态，从 [v3.0 文档索引](docs/v3.0/README.md) 进入。以下入口描述的是仓库实现，不代表生产已部署或研究已经证明盈利。

| 工作内容 | 从哪里开始 |
|---|---|
| Java 内核、离线评估、应用与接口 | [主工程 POM](alpharsix/pom.xml) · [源码与制品对照](docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md) |
| 看板和研究页 | [前端构建](alpharsix-web/package.json) · [路由](alpharsix-web/src/router/index.ts) |
| 研究和验证 | [研究运行指南](alpharsix-research/README.md) · [对话式研究](docs/v3.0/13-AlphaRsiX-对话式因子研究.md) · [正式数据准入](docs/training-tick-admission.md) |
| 行情与运维 | [行情时效与数据边界](docs/live-input-isolation.md) · [行情链路排障](docs/v3.0/14-AlphaRsiX-行情链路监控.md) · [独立探活](scripts/monitoring/README.md) |
| Windows 开发辅助 | [Gemini Local Master Hub / gemini-pc-mcp 使用教程](docs/gemini-windows-mcp.md) |
| 验收与上线 | [实施与验收方案](docs/v3.0/04-AlphaRsiX-项目实施与验收方案.md) · [验收进度与缺口](docs/v3.0/08-AlphaRsiX-P0差距与验收跟踪.md) |

## 本地验证

从工作区根目录在 WSL2 Ubuntu 24.04 中执行。纯文档改动检查仓内链接、锚点和受影响的契约；下列是完整隔离验证入口，并非每个文档改动都需运行。构建需要 Docker、Compose 和 Java 25 构建镜像。完整研究验证还需 Python 3.12、uv、OpenSSL 与已准备的依赖。

```bash
docker compose --profile backtest --profile db --profile redis config --quiet
python3 alpharsix-research/tests/contracts/check_contracts.py
bash alpharsix-research/tools/verify.sh l2
bash alpharsix-research/tools/verify.sh l3
```

Java 镜像从工作区根目录构建，前端镜像从 `alpharsix-web/` 构建。打开 `alpharsix/pom.xml` 导入 Java 六个模块。命令行构建使用 `mvn -f alpharsix/pom.xml verify`。数据库基线位于 [服务端标准资源目录](alpharsix/server/src/main/resources/db/schema.sql)，应用打包和 PostgreSQL 初始化使用同一份文件。

使用回测 CLI 的 `--db-url` 时，先用同一个 PostgreSQL 库启动开启 `ALPHARSIX_DB_ENABLED=true` 的控制面，等 Flyway 完成普通库迁移。Compose 的 `db` profile 只负责初始化 V1 基线。升级、历史数据识别及 Webhook 密钥要求见[数据库设计说明书](docs/v3.0/03-AlphaRsiX-数据库与表字段设计说明书.md#phase1-archive)。

```bash
docker build -f alpharsix/Dockerfile .
docker build ./alpharsix-web
```

设计文档集中在 `docs/`，运维和 MT5 工具集中在 `scripts/`。根 `config/`、`data/`、`output/` 供 Compose 运行时使用。隔离验证读取 `alpharsix/test-fixtures/config/` 并使用临时数据库。
