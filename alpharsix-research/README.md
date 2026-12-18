# AlphaRsiX 研究中心

面向研究与维护人员。受管研究默认关闭。先根据手里的证据选择入口：仅验证想法用 [对话研究的合成演示](../docs/v3.0/13-AlphaRsiX-对话式因子研究.md)；准备真实报价走 [TRAIN 准入](../docs/training-tick-admission.md)；核对已实现和尚未验收的范围，看 [验收跟踪](../docs/v3.0/08-AlphaRsiX-P0差距与验收跟踪.md)。下列命令在工作区根目录、WSL Ubuntu 24.04 x86_64 执行。

## 正式入口与迁移

Windows、WSL 或云机的旧命令和计划任务，见[本机命令迁移手册](docs/local-command-migration.md)。

从仓库根目录运行：`bash alpharsix-research/tools/verify.sh l1`（或显式指定 `l2`、`l3`）。
Python 命令使用 `uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py --help`。
试跑用 `bash alpharsix-research/tools/run_xauusd_pilot.sh`。旧根目录脚本和 `legacy-cli/` 已移除，仍使用旧路径的任务须先迁移。

## 工程布局

- `alpharsix_research/`：研究实现，按 data、replay、evaluation、factors、runtime 分层。
- `tests/`：按研究模块放单测，另有 `contracts/` 和 `integration/`；后者收纳 SDK 编译夹具、HTTP 烟测、PostgreSQL 校验及专用 Compose。
- `benchmarks/`：独立合成性能基准，不作为自动化测试运行。
- `docs/`：研究工具使用手册；`evidence/`：原有的可复核证据，不参与运行或测试发现。
- `tools/`：研究 CLI、试跑、L1/L2/L3 验证与内部运维脚本。
- 根目录文件仅 `README.md`、`pyproject.toml` 和 `uv.lock`。

运行单个测试模块，例如：`uv run --project alpharsix-research --frozen python -m pytest alpharsix-research/tests/data`。

## 可重复的合成演示

需要 Docker Engine、Compose、OpenSSL、Python 3.12、uv 0.8.22 和可用构建缓存。依赖见 [uv.lock](uv.lock)、alpharsix/pom.xml、alpharsix-web/package-lock.json。首次准备需要下载 Maven、npm、Python 依赖和镜像。脚本使用 node:24-alpine、nginx:alpine、Temurin 25、postgres:16-alpine 和 smoke.sh 内指定摘要的 python:3.12-slim。脚本不修改正在运行的 Compose 项目。检查构建配置只含开发参数后执行。

```bash
bash alpharsix-research/tools/verify.sh l2
bash alpharsix-research/tools/verify.sh l3
# 已经预取镜像及依赖且具备 npm 层缓存时
UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/tools/verify.sh l3
```

脚本为每次执行分配独立的临时目录和镜像标签。构建上下文只复制模块源文件、构建描述、SQL 和计算配置。Mock 与研究回放不联网。临时 HTTP、Nginx、执行器和数据库仅共享无外网的容器回环地址，无宿主端口。控制面仅为临时空库使用初始化账户。只授予 EXECUTE 的测试角色用于验证状态机。勿将演示角色、口令或数据带入长期部署。停止临时容器时丢弃内存卷，日志、合成报告、逻辑备份及构建镜像在本地保留。

输出目录以第一行 Evidence directory 为准。检查 build.log、images.txt、runs/base、runs/A/manifest.json、runs/reportA/report.md、summary.json、folds.json 和 checksums.json。任何差异都应停止发布。运行独立 Python 复核时目标目录须为新路径。

```bash
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py research INPUT NEW_REPORT
```

## 核对隔离打包

实现已分到 `alpharsix_research/{data,replay,evaluation,factors,runtime}`，各层职责见 [工程目录与重构边界](../docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md#python-研究入口与打包)。切换入口不需要安装新项目或更换 `uv.lock`。

`verify.sh` 使用 `stage_research_sources.sh` 冻结研究代码和指定的合成配置。包内按相对目录递归复制 `.py` 源码，不整体复制包目录；不纳入缓存、运行配置、真实行情、研究产出或凭据。可单独检查这一步，不启动容器：

```bash
stage=$(mktemp -d)
bash alpharsix-research/tools/_internal/stage_research_sources.sh "$stage"
python3.12 -E -S "$stage/alpharsix-research/tools/research_cli.py" research-preflight --help
```

正式入口与最小隔离包都使用 `tools/` 下的同一命令。改动包内实现时，验证完整检出和最小暂存的入口。分层不改变数据准入、签名、受管 DEV 或盲测边界。

## 输入与计算

Java 入口为 com.quant.alpharsix.backtest.research.AlphaReplay，参数是配置目录、新输出目录、可选的只读训练分区目录。省略第三个参数即使用确定性的合成源。默认实验参数见 [alpha-001.yaml](../alpharsix/test-fixtures/config/alpha-001.yaml)。这里的 `alpha-001.yaml` 固定四个基准品种；试点可按各自实验配置声明单品种或多品种。旧演示的每手佣金与 ZERO（零额外滑点）、USD 分位 HALF_EVEN 舍入口径不等于正式报价成本。真实融资、税费、汇率和市场日历按实验规则及证据计算；缺失时不以演示零值补齐。

训练输入仅支持事前物理隔离的训练区。一个品种对应 SYMBOL.csv 和 SYMBOL.json，不扫描或拆分混有保留区的全量文件。按[真实训练 Tick 准入](../docs/training-tick-admission.md)准备原件、清单、合约与时钟证明、独立签名及适用的预热资料。时钟按具体来源配置和核验，不把示例券商时钟当成通用默认值；UTC 区间左闭右开。清单只校验声明和摘要，不能独立证实来源许可。禁止用自填声明把来源不明的文件升级为真实证据。含补价、逆序、无效报价或超边界输入的目录不生成完成清单。

内部报价缓存以每行 24 字节存 UTC 毫秒 int64、Bid 和 Ask 各 float64，均为大端，行号从 1 起。时间戳视作可用时刻。特征保持 double 精度，报价缓存继承原 Java Tick 精度。标签在特征冻结后生成，金额边界使用 BigDecimal、Decimal 和 Parquet DECIMAL(38,18)。首个可执行 Tick 必须晚于决策序号且达到延迟。固定视界按理论 M5 收盘加 15 分钟，另记对称 ATR 屏障。REV-01 以 M5 VWAP 减收盘再除 ATR20，使用报价次数代理。统计中 B 和 C 对比以基点计，三分位点仅从前序日期拟合，验证标签终点必须严格早于下一折。区块不足时不输出显著性结论。曲线是事件基点的累加，未模拟保证金或复利。

## 受管接口和回退

[OpenAPI 快照](../alpharsix/contracts/openapi.json) 与 [旧接口清单](../alpharsix/server/src/test/resources/legacy-api-routes.txt) 一起核验。当前使用本地适配路径。ALPHARSIX_DB_ENABLED、ALPHARSIX_RESEARCH_ENABLED 同时启用并指向隔离空库，Flyway 才会创建研究对象。旧非空无历史库会拒绝自动基线。不要把此配置指向共享运行库。注册脚本只接受全新空空间与合成数据。测试链路见 [smoke.sh](tools/_internal/smoke.sh)。

| 路径 | 适用身份和行为 |
|---|---|
| GET /api/research | 已认证管理者获取最近 50 条任务及待处理数量，查看者只获已审核的数字摘要。功能关闭时返回 disabled |
| POST /api/research/tasks | 管理者提交实验 UUID，必须带 Idempotency-Key。同键异体冲突 409 |
| POST /api/research/tasks/{id}/cancel 或 publish | 管理者取消或确认发布。发布需要已批准且由服务端核验的制品回执，发布后本空间读者可见 |
| POST /api/research/worker | X-Research-Key 单独鉴权。claim、renew、complete、fail 绑定空间、机器、队列和尝试序号。60 秒租约，15 秒续租，最多三次领取 |

运行 `python alpharsix-research/tools/research_cli.py worker INPUT STAGING` 时，`ALPHA_WORKER_HOST` 和 `ALPHA_WORKER_PORT` 默认使用 `127.0.0.1` 与 `8089`。开发执行器显式领取 `DEV`。将同一制品根目录只读挂载给服务器，并用 `ALPHARSIX_RESEARCH_ARTIFACT_DIR` 指定该绝对路径。目录位于看板静态目录之外，限定给受信开发执行器写入。每次尝试写入 `<workspace UUID>/<task UUID>-<epoch>/`，含原始输入清单字节、复核报告及逐文件 SHA-256 清单。服务端需要支持 `SecureDirectoryStream` 的文件系统，隔离验收使用 Linux。

V5 在完成时封存核验后的校验清单摘要，并在发布时复验原制品。新发布要求存在该封存摘要。已发布的旧记录保留历史可见性。哈希核验提供来源清单绑定和文件完整性，真实数据准入及对执行环境的信任仍遵循既有审批。

临时库仅开 DEV 队列。DEV worker 只运行预挂载的单个开发分区，拒绝真实保留区。重复揭盲防护使用单独合成账本测试。待投递数仅代表本地研究投影积压，不向外部系统广播。数据库中断先暂停领取，核对未结束的尝试、制品摘要和审计。恢复副本时禁用队列和凭据，废弃旧租约，核对独立消耗记录后才考虑恢复。回退只停研究执行器并关闭隔离应用，保留数据库与记录。已升级研究库不要用旧版 Flyway 直接启动。现有线上服务无需切换。

## Stage 2 离线因子提案（MVP）

对已用 `tools/research_cli.py factor-harness materialize` 生成、由研究员冻结并确认来源的 TRAIN/SYNTHETIC 宽表执行：

```bash
uv run --frozen python tools/research_cli.py evolve /offline/train-wide --budget 3 \
  --trials-log /offline/experiments/trials_log.jsonl
```

单轮 1–5 次试验，按 `25, 22, 28, 20, 30` 枚举已有 EMA/H1 因子的 M5 ADX 阈值，仅评估 `M5x3`；相同预算取相同前缀。只从内置注册表调用代码，不接收 Python 文本、插件路径或远程模型。先检查分区声明再核对宽表摘要；不得挂载或重标真实 HOLDOUT，摘要只能校验内容，不能验证分区声明真实性。冻结目录执行期间必须只读，不支持并行修改输入。

使用同一个专用 `trials_log.jsonl` 追加记录重复运行、因果拒绝和正常捕获的评估异常，不要为降低累计惩罚而新建或重置日志。日志不在宽表目录内；本地单写者使用，不是防篡改审计存储，进程被强杀时最后一次可能尚未落盘。候选 ID 由注册表版本、参数和视界确定；分区摘要与插件源码摘要另记。每个品种必须有可扰动的因果检查切点；后续仍复用原评估的样本量、区块、成本、置信区间和正式判定。每条原始记录保留当时的试验惩罚，输出额外按该轮结束时累计计数校正探索性 p 值；不能把它当成预登记或样本外推断。所有输出仅供人工审阅，不发布因子、不接在线路由、不证明实盘收益。

复盘既有试验时只读账本，不重跑因子，也不打开宽表：

```bash
uv run --frozen python tools/research_cli.py trial-review /offline/experiments/trials_log.jsonl
# 如需只看一个冻结输入，追加 --input-id <evolve 输出的 input_id>
```

复盘按冻结输入、候选和源码摘要分组，记录重复次数、各品种的判定和具体拦截原因，并区分跑完、拒绝、出错和未跑完的批次。跑完只表示达到了试验预算，不代表因子通过。较早的日志没有批次 ID 或详细原因时不会补猜；损坏或尚未写完整的账本直接报错，不重写原始证据。复盘不改变累计试验惩罚，只供人工审阅。

## 本地 Parquet 时间窗诊断回放

`replay-tick-window` 是 XAUUSD 双小数位的离线验证入口，不是 TRAIN、HOLDOUT 或看板发布入口。先选定一个本地诊断 Parquet 分区并核对独立取得的文件 SHA-256，输入窗口为 UTC 左闭右开；最多 1 小时、50 万 Tick、128 MiB 分区文件。程序流式核对分区摘要，只解码与窗口相交的数据块，按源顺序保留同毫秒报价，再在**全新**输出目录生成 UTC CSV 和校验清单。

```bash
uv run --frozen python tools/research_cli.py replay-tick-window \
  --parquet /private/research-preview/XAUUSD-window.parquet \
  --sha256 EXPECTED_PARQUET_SHA256 \
  --start 2026-12-16T02:32:00Z --end 2026-12-16T02:33:00Z \
  --out /private/diagnostics/new-run \
  --jar /local/build/alpharsix-backtest-1.0.0-shaded.jar
```

不传 `--jar` 时仅生成窗口 CSV；传入本机构建的 JAR 时用 Java 25、UTC、AI off、单线程，在输出目录内隔离运行 BacktestRunner。勿将这些输出接入 LIVE 静态目录。成功后 `window.json` 记录源摘要、窗口边界、读到的数据块、行数和 JAR 摘要；没有成功清单的中间文件不能进入后续流程。这里的文件形态证明和算力优化均不代替独立数据登记、盲测或上线验收。

## 网页内置因子训练计算

在 **量化评估与数据 → Alpha 隔离研究 → 内置因子训练计算** 打开 `/research?tab=factors`。
已有研究库需先应用 V9.1，并由 DBA 向应用运行角色授予
`GRANT EXECUTE ON FUNCTION ah.factor_train_request(text,text,jsonb) TO <research_http_role>;`
（角色还需原有的 schema USAGE，不需要给表读写权限）。只对已认证且具备 MANAGE 能力的账号显示当前工作空间的已审批 TRAIN 登记；DEV 队列关闭时不可提交。不要把未获许可的源数据登记为 TRAIN。

选 MTF-01 或 REV-01、训练数据和冻结方案，再点「提交计算」。ALPHA-001 用同一冻结任务计算两项指标，选择决定优先看的视图；相同登记不会重复跑。结果只显示已核验摘要；训练不等于独立盲测或实盘验证。这个入口不批准实验、不打开盲测、不发布、不改公式。

开发执行器原有单分区模式不变。多分区时，给同一工作空间的 DEV worker 挂载只读登记目录，以 `ALPHA_WORKER_REGISTERED_ROOT=1` 启动；目录中每个子目录名字必须是已登记的原始 `manifest.json` 的小写 SHA-256，内容为既有 ALPHA-001 回放制品。启用页面前先确认所有可提交登记的分区均已正确挂载，启动现有轮询执行器。缺失或摘要不匹配会使任务失败，不会回退到其他数据。不得挂载真实保留区。

## 运行前检查 DEV 回放制品

```bash
uv run --frozen python tools/research_cli.py research-preflight /offline/dev/bundle --expected-manifest-sha256 REGISTERED_SHA256
```

这条预检只依赖 Python 标准库。在没有安装 PyArrow 的隔离机器上，可以把上例的 `uv run --frozen python tools/research_cli.py research-preflight` 换成 `python3.12 tools/research_cli.py research-preflight`；正式回放对账和 Parquet 报告仍使用锁定的研究环境。

摘要使用可信登记中已确认的值，不从待检查目录自行取值。命令只读，不计算收益、不创建任务或报告。成功返回 `ARTIFACTS_READY`（退出码 0），表示清单摘要、DEV 类型、品种范围、费用模型/必要汇率引用及本地文件摘要通过检查；不代表已配置执行器、已验证原始行情来源或已通过正式验收。失败返回 `NOT_READY`（退出码 2）和机器可读的原因与文件名（如 `MISSING_ARTIFACT`、`ARTIFACT_SHA_MISMATCH`）。非 DEV 清单在读取任何行情或标签文件前停止；不把 HOLDOUT 目录挂给 DEV。

`research_contracts.py` 维护离线因果检查，`replay_inputs.py` 维护回放输入契约，`trial_ledger.py` 保存现有试验记录逻辑。研究、worker 和因子命令均由统一 CLI 调用；预检不改变网页提交状态或隔离队列权限。


### 网页提交前的就绪状态

应用升级隔离研究库至 V9.2 后，管理员还需向既有研究 HTTP 运行角色授予：
`GRANT EXECUTE ON FUNCTION ah.factor_train_guard(text,text,jsonb) TO <research_http_role>;`。
给 Java 服务设置 `ALPHARSIX_RESEARCH_DEV_INPUT_DIR` 为 Linux 上的绝对只读目录，并将**同一不可变 DEV 输入快照**挂给 Python 执行器（多分区模式使用 `ALPHA_WORKER_REGISTERED_ROOT=1`）。
两端根目录路径可以不同，子目录均名为登记的清单 SHA-256。不要挂载保留区。未配置或不可安全遍历时，网页禁止提交；现有通用研究任务入口的行为不变。

网页只在选中实验或手动重查时显示就绪状态，提交服务端会再次核对数据包并在同一数据库事务重新比对登记。单次网页预检最多流式读取 256 MiB 制品，检查预算 5 秒，同一服务只并发一个检查。超限时建议缩小训练分区；可用 Python CLI 单独诊断，不会自动跳过网页门禁。结果不是数据准入证明或盈利结论，DEV worker 仍会独立核对其挂载。

### DEV 任务失败与受控复跑

应用升级隔离研究库到 V9.3，授权既有 HTTP 运行角色：
`GRANT EXECUTE ON FUNCTION ah.dev_task_control(text,text,jsonb) TO <research_http_role>;`。
更新 DEV 执行器后只回报固定失败代码，不回传异常文本、凭据或系统路径。旧执行器仍可报告失败，但未提交原因时网页会标记未知。

在内置因子训练页打开失败任务，可查看原因及历史复跑。**只对同一冻结 TRAIN 实验、已失败且没有成功制品的 DEV 任务允许人工复跑**，最多两次；重新核对只读输入及审批，在原任务下分配下一次递增的尝试编号，不覆盖旧尝试或输出。取消、成功、盲测或已撤销审批的任务不可复跑。重复点击和过期执行器请求均被拒绝。

### XAUUSD 离线 EA 基线与固定滑点

- `MicroTableExporter --require-pinned-costs --slippage-calibration FILE CONFIG NEW_OUTPUT TRAIN_DIRECTORY` 要求预先独立固定 `ALPHARSIX_BROKER_COST_SHA256`。严格文件使用 `schema: 1`、`kind: BROKER_SLIPPAGE`、`symbol: XAUUSD`、`instrument_type: CFD`、`time_basis: UTC`，并携带券商别名、场所、报价源、规格/计划/执行证据 SHA-256，以及 `sample_start_ms`、`sample_end_ms`、`coverage_start_ms`、`coverage_end_ms`。样本区间右端不包含边界，最迟可到 TRAIN 起点。用到的 UTC 时段需要至少 5 条 `EMPIRICAL` 样本和 `normal_pips` / `stress_pips`，不允许默认值代替。旧 `slippage_calibrator.py` 产物仍可用于未核验开发研究，不会自动升级为严格凭证。固定摘要只验证文件内容与使用范围，不证明券商来源、佣金、隔夜费或真实成交质量。
- 用 `python tools/research_cli.py freeze-ea-baseline describe PARQUET FOLDS` 获取数据、成本摘要和开发验证窗口；`python tools/research_cli.py mt5-tester-baseline --help` 查看如何导入成对的 USD MT5 Tester HTML，不接受实盘账户对账单。再用 `python tools/research_cli.py freeze-ea-baseline freeze` 固定规范化结果，通过 `python tools/research_cli.py sweep-validation --ea-baseline FILE --ea-sha256 SHA` 加入对比。没有分类标签的旧 EA 产物不可用于 TRAIN，请重新冻结。
- 这条流程只接受 TRAIN 或 SYNTHETIC，基线由操作者声明，未经独立证实。不会运行 HOLDOUT、改交易路由或给策略上线背书。

## 双路线开发资料工具链

操作顺序和外部/MT5 时钟差异见[训练 Tick 准入手册](../docs/training-tick-admission.md#双路线训练资料准备复核签署)。

| CLI | 职责 |
|---|---|
| `fetch-ticks` | 采集/归档外部原件，记录摘要；不授予使用许可。 |
| `prepare-train-partition` | 选择来源、审计报价、分开落盘 TRAIN 与 HOLDOUT、输出登记草稿。 |
| `validate-research-config` | 只读核对计划、成本、日历、时钟与登记摘要。 |
| `train-registrar` | 独立登记角色生成 Ed25519 密钥，签署逐字节绑定的 TRAIN 登记，或只读验签。 |
| `tools/run_xauusd_pilot.sh --with-micro` | 默认保持旧流程；可额外做 XAUUSD 微结构开发对照。冻结报告只说明 TRAIN 功效规划。 |
| `package-dev-bundle` | 将完成对账的 TRAIN/SYNTHETIC 制品打包到摘要目录，复跑 DEV 预检，不改数据库或自动开启工作器。 |

Python 行是 `tools/research_cli.py` 的子命令；用 `research_cli.py COMMAND --help` 获取准确参数及范围。DEV 打包只表示本地制品完整，仍要独立审核登记、配置两个工作器一致的只读挂载和最小权限。真实数据、成本有效性和正式盲测仍待单独验收。

最小 DEV 示例（只读源制品，目标根目录须事先新建和隔离）：

```bash
python alpharsix-research/tools/research_cli.py package-dev-bundle /verified/replay --dev-root /isolated/dev-bundles
```

发布前人工应用独立研究库迁移至 V9.3。HTTP 角色仅授予 `ah.factor_train_request(text,text,jsonb)`、`ah.factor_train_guard(text,text,jsonb)`、`ah.dev_task_control(text,text,jsonb)` 所需的执行权限。Java 用 `ALPHARSIX_RESEARCH_DEV_INPUT_DIR` 指向只读根目录；Python 工作器使用相同版本根目录与 `ALPHA_WORKER_REGISTERED_ROOT=1`。这些示例不自动改库或挂载目录。

### Route A: offline cross-instrument context and calibration

`cross_symbol_context.enrich_context` computes a feature sidecar keyed by decision
`row_id` from admitted feature rows only. The caller must validate each
partition (classification, signed TRAIN admission when applicable, and feature
digest) before it loads rows from that partition. Do not load label columns
into the context builder. Multi-symbol row IDs must be unique.
Sampling uses the latest non-stale observation at or before each timestamp,
including exact-time peers; ties use the largest decision sequence.
The return spread compares causal sampled mid-price moves in bps across the
same lookback; it is not a tick return label or executable P&L. USD alignment
uses inverse USD direction for a USD-quoted target; a non-USD cross may
contribute to the other context measures, not the USD vote. Missing or stale
context remains unavailable; a known peer HALT is reported even if other peers
are missing.

To create a separate, review-only calibration for a development run:

```bash
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py slippage-calibrator \
  deals.csv --venue YOUR_VENUE --broker-symbol XAUUSD.s --pip-size YOUR_PIP_SIZE \
  --classification TRAIN --out calibration.json
```

Use broker-confirmed pip size, UTC timestamps, and pre-fill observed
`volatility_percentile` (0–1). Fixed UTC sessions retain the legacy OVERLAP;
buckets are [0, 1/3), [1/3, 2/3), [2/3, 1]. Sparse buckets fall back to their
session, then the existing global/config fallback. Files without the new
column remain usable with the legacy command. For a bucketed artifact, the
miner requires matching, pinned TRAIN venue/contract/units and deal
observations strictly before the TRAIN window. The frozen label export must
already price every used entry/exit session at least as conservatively as its
highest bucket; otherwise mining stops. The artifact neither signs broker
costs nor reprices the labels, and does not claim profitability.

### Route A: review-only DSL evolution

The default `ema-adx-grid/v1` invocation is unchanged. The new
`dsl-evolve/v2` consumes frozen micro feature/path bundles with both
`S30` and `S60` Bid/Ask labels, not bar-only tables. Use the pinned,
broker-native Java export and existing materializer for genuine TRAIN;
supply one `--peer-dir` per additional symbol plus its independently
reviewed input pin and bucketed calibration in the same order as the inputs.
Today a campaign exposes one predeclared fit window and one disjoint
forward window *inside TRAIN*. Walk-forward sequences require separate,
disjoint validation campaigns; no HOLDOUT is used here.

```bash
UV_OFFLINE=1 uv run --project alpharsix-research --frozen python \
  alpharsix-research/tools/research_cli.py evolve /path/to/frozen-micro \
  --workflow dsl-evolve/v2 --proposer mock --seed 617 --budget 24 \
  --campaign-id research-001 --window /path/to/window.json \
  --trials-log /path/to/trials_log.jsonl --output-dir /path/to/new-campaign
```

The window uses four UTC-midnight epoch-millisecond fields:
`train_start_ms`, `train_end_ms`, `validation_start_ms`,
`validation_end_ms`. Bounds are left inclusive/right exclusive, split
by at least one full embargo day. Label availability must precede the
end of its window, and comparison arms must share the same eligible
opportunities. Missing/stale context and missing execution prices do not
become trades or apparent improvements. Train-only proposal feedback
never receives measurements from a forward window. The local ledger
refuses overlapping TRAIN forward dates across campaigns; retain and
reuse that ledger, not a new file for each run. A checksum chain plus
the final recorded head makes edits detectable when independently pinned;
it is **not** a write-once or independently signed store.

`mock` and `genetic` are deterministic for a fixed seed and prior
ledger. `llm` is an explicit opt-in provider mode (unavailable under
`UV_OFFLINE` or `ALPHA_OFFLINE`). Set `ALPHARSIX_LLM_TIMEOUT_SEC` to a finite
value from 1 to 60 seconds (default 15). This sets both the socket timeout
and the caller's response wait. This applies only to research proposals,
not to online Copilot. No retries or redirects are permitted.

The provider sees trusted column names, a static family, allowlisted fit
failure tags, and optionally the canonical DSL of the parent and at most
four recent same-family attempts. Formulas are checked and regenerated
from a validated AST; only bounded, dimensionless numeric literals and
structural window lengths may leave the process. Each past attempt has
only a formula, direction mode and enum tags. Requests never include
timestamps, absolute prices, performance scores, sample counts, paths,
raw data, IDs or forward results. Live provider testing is not part of
the offline verification.

The standard settlement and control infrastructure are unchanged. The
report includes net performance per arm, E-Ratio, parameter-neighbor
stress, and trimmed daily stress. The comparisons use a five-UTC-trading-day
block sign test and the stronger (worse) probability of the two baselines;
this diagnostic assumes block differences are symmetric under the null.
Bonferroni counts every attempt, including rejected/duplicate proposals.
[Deflated Sharpe](https://davidhbailey.com/dhbpapers/deflated-sharpe.pdf)
uses same-window per-day trial dispersion, not a claim of independence.
Synthetic input never produces a champion. TRAIN output is internal
forward evidence for manual review only, not eligibility for live use.
The portfolio layer measures a research combination of admitted return
streams, not a lot-size instruction. The external validation/HOLDOUT
firewall, account controls and deployment are unchanged.
