# AlphaRsiX

这里是本机工作区。三个工程并列维护，Compose 从本目录读取配置。开发前请先看 [工程约束](AGENTS.md)、[Phase 1 规格](docs/phase1-requirements-design.md) 和 [v3.0 导航](docs/v3.0/README.md)。

| 工作内容 | 从哪里开始 |
|---|---|
| Java 内核、离线评估、应用与接口 | [主工程 POM](alpharsix/pom.xml) · [源码与制品对照](docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md) |
| 看板和研究页 | [前端构建](alpharsix-web/package.json) · [路由](alpharsix-web/src/router/index.ts) |
| 研究和验证 | [运行指南](alpharsix-research/README.md) · [接口快照](alpharsix/contracts/openapi.json) · [研究方案](docs/v3.0/06-AlphaRsiX-盈利因子研究方案.md) |

## 本地验证

从工作区根目录在 WSL2 Ubuntu 24.04 中执行。构建需要 Docker、Compose 和 Java 25 构建镜像。完整研究验证还需 Python 3.12、uv、OpenSSL 与已准备的依赖。

```bash
docker compose --profile backtest --profile db --profile redis config --quiet
python3 alpharsix-research/check_contracts.py
bash alpharsix-research/check_sdk.sh
bash alpharsix-research/verify.sh
```

Java 镜像从工作区根目录构建，前端镜像从 `alpharsix-web/` 构建。打开 `alpharsix/pom.xml` 导入 Java 六个模块。命令行构建使用 `mvn -f alpharsix/pom.xml verify`。数据库基线位于 [服务端标准资源目录](alpharsix/server/src/main/resources/db/schema.sql)，应用打包和 PostgreSQL 初始化使用同一份文件。

使用回测 CLI 的 `--db-url` 时，先用同一个 PostgreSQL 库启动开启 `ALPHARSIX_DB_ENABLED=true` 的控制面，等 Flyway 完成普通库迁移。Compose 的 `db` profile 只负责初始化 V1 基线。升级、历史数据识别及 Webhook 密钥要求见[数据库设计说明书](docs/v3.0/03-AlphaRsiX-数据库与表字段设计说明书.md#phase1-archive)。

```bash
docker build -f alpharsix/Dockerfile .
docker build ./alpharsix-web
```

设计文档集中在 `docs/`，运维和 MT5 工具集中在 `scripts/`。根 `config/`、`data/`、`output/` 供 Compose 运行时使用。隔离验证读取 `alpharsix/test-fixtures/config/` 并使用临时数据库。


