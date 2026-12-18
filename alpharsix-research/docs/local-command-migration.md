# Windows、WSL 和云机：研究命令迁移手册

本手册适用于仓库中已移除旧转发入口的版本。**旧根目录脚本和 `legacy-cli/` 不再存在**；更新代码后，仍使用旧路径的命令或计划任务会启动失败，不会自动切换。迁移只改入口、参数传递和工作目录，不改交易终端、账户、策略设置或数据范围。

## 1. 先找出要改的任务

1. 确认该任务实际使用的仓库副本、分支、解释器和运行账户；一个 Windows 任务可能只是启动 WSL，改错一边不会生效。记录任务的**程序、参数、工作目录、环境变量名称和日志位置**，不要复制密钥、券商凭据或带密钥的参数到文档。
2. 在自己的启动脚本和任务定义里找 `alpharsix-research/脚本.py`、`alpharsix-research\脚本.py`、`legacy-cli` 和 `verify_l1.sh` 等旧路径。Windows 查任务计划程序的「操作」及调用的 `.ps1` / `.cmd`；WSL 查自己的 `crontab -l`；Linux 云机查对应的 systemd 服务和定时器、cron 或 Compose 的 `command`。在原保存位置修改，不要另加一个重复的定时任务。
3. 有未提交修改先保留，确认可正常更新后再拉取目标版本。优先找预检、回放及验收等低风险任务逐个迁；直接接触真实数据或 MT5 的任务按原审批走，不拿实盘做测试。

## 2. 旧命令换成什么

表中路径相对于 **`alpharsix-research/` 工程目录**；从仓库根目录执行时加上 `alpharsix-research/` 前缀。新入口后的参数照原样传；带空格的绝对路径仍应加引号。没有改 `alpharsix_research` 的 Python 导入名。

| 旧命令文件（原在 `alpharsix-research/` 下） | 新命令或子命令 |
| --- | --- |
| `research_preflight.py` | `tools/research_cli.py research-preflight` |
| `research.py` | `tools/research_cli.py research` |
| `fetch_ticks.py` / `ingest_ticks.py` | `tools/research_cli.py fetch-ticks` / `tools/research_cli.py ingest-ticks` |
| `export_mt5_train.py` / `prepare_train_partition.py` | `tools/research_cli.py export-mt5-train` / `tools/research_cli.py prepare-train-partition` |
| `worker.py` | `tools/research_cli.py worker`；保持原 DEV 隔离、输入只读挂载和凭据注入方式 |
| `verify_l1.sh` / `verify_l2.sh` / `verify.sh` | `tools/verify.sh l1` / `tools/verify.sh l2` / `tools/verify.sh l3` |
| `check_contracts.py` | `tests/contracts/check_contracts.py` |
| `run_xauusd_pilot.sh` | `tools/run_xauusd_pilot.sh` |
| `check_sdk.sh` / `smoke.sh` / `stage_research_sources.sh` | 同名脚本移到 `tools/_internal/`，日常验收优先用 `tools/verify.sh` |
| `benchmark_formula_dsl.py` | `benchmarks/benchmark_formula_dsl.py` |
| `check_pg.py` / `smoke_http.py` | `tests/integration/postgres/check_pg.py` / `tests/integration/http/smoke_http.py` |

此前从 `legacy-cli/` 调用的命令使用同一张对照表。其余有命令行入口的脚本统一遵循 `文件名.py → tools/research_cli.py 文件名`（把下划线换成短横线），完整命令以 `research_cli.py --help` 为准。只作为库使用的模块改为从 `alpharsix_research` 导入，不能按脚本调用。

表内 Python 路径前使用原 Python 3.12 解释器，或使用以下 `uv` 命令形式。查看其他子命令时运行 `research_cli.py --help`。Windows 独立只读 MT5 采集器仍使用 [原导出脚本](../../scripts/mt5-tick-exporter/README.md)，**不要**把它改成 `export-mt5-train`：两者不是同一个入口。Bash 验证脚本用 WSL 或 Linux，不在原生 PowerShell 里直接执行。

## 3. 按环境改启动方式

**Windows PowerShell / 任务计划程序**：操作的「起始于」填写实际仓库根目录。优先修改现有脚本；若任务使用 `uv.exe`，保留现有绝对路径或确认该运行账户能在 PATH 中找到它。先在同一账户的终端验证：

```powershell
Set-Location 'D:\Trading\AlphaRsiX'  # 换成实际位置
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py research-preflight --help
$LASTEXITCODE
```

**WSL**：用 `wsl.exe -l -v` 核对发行版名。进入任务原来使用的发行版和仓库副本，不必把仓库从 Windows 盘迁走。原任务若从 Windows 启动 WSL，应同时核对 Windows 任务参数中的发行版和工作目录。

```bash
cd '/path/to/AlphaRsiX'  # 换成实际位置
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py research-preflight --help
bash alpharsix-research/tools/verify.sh --help
```

**Linux 云机 / systemd、cron、Compose**：使用实际仓库路径和原虚拟环境，保留运行身份。systemd 的 `WorkingDirectory=` 或 cron 中显式 `cd` 指向仓库根目录；根据实际用途把原启动文件换成上表的新入口，不假设定时任务继承交互终端的 PATH。容器里的路径是挂载后的路径，不是宿主机盘符。下例只检查解释器和入口，不启动服务：

```bash
cd '/srv/AlphaRsiX'  # 换成实际位置
/path/to/venv/bin/python alpharsix-research/tools/research_cli.py research-preflight --help
```

预检本身只需 Python 3.12 标准库；如果机器没有 `uv` 或 PyArrow，用原 Python 3.12 直接运行上述入口。正常回放和其他研究命令仍按 [研究工程说明](../README.md) 配置依赖。不要为了迁移升级依赖或更换实盘终端。

## 4. 验收、切换和回退

- [ ] 备份原任务定义或配置；记录任务用的代码版本、身份、工作目录、输入、输出、计划与退出码。记录秘密变量名称即可，不记录值。
- [ ] 用**相同账户和工作目录**运行新入口的 `--help`，确认退出码为 `0`；再用合成或已有脱敏夹具做一次受控验证，使用新的输出目录，不覆盖历史报告。需要跑 L2/L3 时按工程说明准备 Docker 等依赖，不能把 `--help` 当全链路通过。
- [ ] 保留原参数及安全边界。预检仍只读，worker 仍只领 DEV；不要用 HOLDOUT、真实订单、实盘 EA 或密钥来测试。验证日志和产物落在预期位置。
- [ ] 逐台替换任务，确认下一次**实际调度**正常后标记该机器完成。暂不使用的任务可以先停，之后需要时再迁移；不要让新旧两个任务并行写同一输出。
- [ ] 如新任务异常，先暂停这项任务并查退出码和日志。若当前版本仍有兼容入口，可恢复备份的旧任务定义；若旧入口已删除，使用之前已验证且仍兼容的数据、配置和代码副本，或修正新命令。不要靠覆盖输出、修改签名规则或重置共享分支回退。

**仓库清理不代表机器已经迁移。** 仍需运行的任务逐台按上面步骤修改、验收。