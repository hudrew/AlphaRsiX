# AlphaRsiX 研究中心

当前开发版本 0.1.0。面向项目维护者，默认关闭受管研究。先看 [验收范围](../docs/alpha-p0-acceptance.md)。在工作区根目录、WSL Ubuntu 24.04 x86_64 运行以下命令。

## 可重复的合成演示

需要 Docker Engine、Compose、OpenSSL、Python 3.12、uv 0.8.22 和可用构建缓存。依赖见 [uv.lock](uv.lock)、alpharsix/pom.xml、alpharsix-web/package-lock.json。首次准备需要下载 Maven、npm、Python 依赖和镜像。脚本使用 node:24-alpine、nginx:alpine、Temurin 25、postgres:16-alpine 和 smoke.sh 内指定摘要的 python:3.12-slim。脚本不修改正在运行的 Compose 项目。检查构建配置只含开发参数后执行。

```bash
bash alpharsix-research/check_sdk.sh
bash alpharsix-research/verify.sh
# 已经预取镜像及依赖且具备 npm 层缓存时
UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/verify.sh
```

脚本为每次执行分配独立的临时目录和镜像标签。构建上下文只复制模块源文件、构建描述、SQL 和计算配置。Mock 与研究回放不联网。临时 HTTP、Nginx、执行器和数据库仅共享无外网的容器回环地址，无宿主端口。控制面仅为临时空库使用初始化账户。只授予 EXECUTE 的测试角色用于验证状态机。勿将演示角色、口令或数据带入长期部署。停止临时容器时丢弃内存卷，日志、合成报告、逻辑备份及构建镜像在本地保留。

输出目录以第一行 Evidence directory 为准。检查 build.log、images.txt、runs/base、runs/A/manifest.json、runs/reportA/report.md、summary.json、folds.json 和 checksums.json。任何差异都应停止发布。运行独立 Python 复核时目标目录须为新路径。

```bash
uv run --project alpharsix-research --frozen python alpharsix-research/research.py INPUT NEW_REPORT
```

## 输入与计算

Java 入口为 com.quant.alpharsix.backtest.research.AlphaReplay，参数是配置目录、新输出目录、可选的只读训练分区目录。省略第三个参数即使用确定性的合成源。默认实验参数见 [alpha-001.yaml](../alpharsix/test-fixtures/config/alpha-001.yaml)。本版只接受四个固定基准品种，数量按一手，费用按配置中的每手往返佣金，ZERO 仅表示零额外滑点。JPY 以 USDJPY 两端各自最近可用的中间价换算，超龄或缺失不使用静态兜底。金额按 USD 分以 HALF_EVEN 舍入。未建模隔夜融资或税费，演示值为零。

训练输入仅支持事前物理隔离的训练区。一个品种对应 SYMBOL.csv 和 SYMBOL.json，不扫描或拆分混有保留区的全量文件。JSON 需要 symbol、venue、source、license、sha256、spec_sha256、start_ms、end_ms、holdout_start_ms、kind=ORIGINAL_BID_ASK、split=TRAIN、clock=US_DST_EET、calendar=NY_17_V2。两个摘要分别对应原件和 instruments.yaml。UTC 区间左闭右开，各品种相同。清单只校验声明和摘要，不能独立证实来源许可。禁止用自填声明把来源不明的文件升级为真实证据。含补价、逆序、无效报价或超边界输入的目录不生成完成清单。

内部报价缓存以每行 24 字节存 UTC 毫秒 int64、Bid 和 Ask 各 float64，均为大端，行号从 1 起。时间戳视作可用时刻。特征保持 double 精度，报价缓存继承原 Java Tick 精度。标签在特征冻结后生成，金额边界使用 BigDecimal、Decimal 和 Parquet DECIMAL(38,18)。首个可执行 Tick 必须晚于决策序号且达到延迟。固定视界按理论 M5 收盘加 15 分钟，另记对称 ATR 屏障。REV-01 以 M5 VWAP 减收盘再除 ATR20，使用报价次数代理。统计中 B 和 C 对比以基点计，三分位点仅从前序日期拟合，验证标签终点必须严格早于下一折。区块不足时不输出显著性结论。曲线是事件基点的累加，未模拟保证金或复利。

## 受管接口和回退

[OpenAPI 快照](../alpharsix/contracts/openapi.json) 与 [旧接口清单](../alpharsix/server/src/test/resources/legacy-api-routes.txt) 一起核验。当前使用本地适配路径。ALPHARSIX_DB_ENABLED、ALPHARSIX_RESEARCH_ENABLED 同时启用并指向隔离空库，Flyway 才会创建研究对象。旧非空无历史库会拒绝自动基线。不要把此配置指向共享运行库。注册脚本只接受全新空空间与合成数据。测试链路见 [smoke.sh](smoke.sh)。

| 路径 | 适用身份和行为 |
|---|---|
| GET /api/research | 已认证管理者获取最近 50 条任务及待处理数量，查看者只获已审核的数字摘要。功能关闭时返回 disabled |
| POST /api/research/tasks | 管理者提交实验 UUID，必须带 Idempotency-Key。同键异体冲突 409 |
| POST /api/research/tasks/{id}/cancel 或 publish | 管理者取消或确认发布。确认发布只改变测试空间内的可见性 |
| POST /api/research/worker | X-Research-Key 单独鉴权。claim、renew、complete、fail 绑定空间、机器、队列和尝试序号。60 秒租约，15 秒续租，最多三次领取 |

运行 `worker.py INPUT STAGING` 时，`ALPHA_WORKER_HOST` 和 `ALPHA_WORKER_PORT` 默认使用 `127.0.0.1` 与 `8089`。开发执行器显式领取 `DEV`。将同一制品根目录只读挂载给服务器，并用 `ALPHARSIX_RESEARCH_ARTIFACT_DIR` 指定该绝对路径。目录位于看板静态目录之外，限定给受信开发执行器写入。每次尝试写入 `<workspace UUID>/<task UUID>-<epoch>/`，含原始输入清单字节、复核报告及逐文件 SHA-256 清单。服务端需要支持 `SecureDirectoryStream` 的文件系统，隔离验收使用 Linux。

V5 在完成时封存核验后的校验清单摘要，并在发布时复验原制品。新发布要求存在该封存摘要。已发布的旧记录保留历史可见性。哈希核验提供来源清单绑定和文件完整性，真实数据准入及对执行环境的信任仍遵循既有审批。

临时库仅开 DEV 队列。worker.py 只运行预挂载的单个开发分区，拒绝真实保留区。重复揭盲防护使用单独合成账本测试。待投递数仅代表本地研究投影积压，不向外部系统广播。数据库中断先暂停领取，核对未结束的尝试、制品摘要和审计。恢复副本时禁用队列和凭据，废弃旧租约，核对独立消耗记录后才考虑恢复。回退只停研究执行器并关闭隔离应用，保留数据库与记录。已升级研究库不要用旧版 Flyway 直接启动。现有线上服务无需切换。
