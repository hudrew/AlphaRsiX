# 真实训练 Tick 准入

> **历史归档（2026-12-19）**：本文涉及的 Python 命令行工具（`alpharsix-research/tools/research_cli.py` 下的 `export-mt5-train`、`ingest-ticks`、`fetch-ticks`、`prepare-train-partition`）及 Java `AlphaReplay`/`BaseTableExporter` 入口已随旧盈利因子研究链路于 `b645107` 移除。本文保留作 MT5 原始数据导出、时钟核验与物理隔离规范的历史参考。

## Bybit XAUUSD.s 只读导出

在 `Bybit-Live-2` 的 MT5 终端中运行 [AlpharsixExportTrain.mq5](../scripts/mql5/AlpharsixExportTrain.mq5)。脚本只调用历史行情及历史成交读取接口，将文件写入 `MQL5/Files/AlphaRsiXTrain/<RunId>/`。`XAUUSD.s` 应已在市场报价窗口选中。每次使用新 RunId。仅在 `export.tsv` 存在时继续准备登记；它记录实际行数、空行情块和终端合约规格。

先用 `export_mt5_train.py bounds` 将获准的 UTC 窗口转换为脚本输入框的四个时间。下例日期只演示命令格式。`--clock` 必须是已核实的该终端 API 时钟。若原生报价窗口与 API 返回时间不同，应先用同一笔已有诊断报价校对。已有的冬季样本只能核对该日期的偏移。

```bash
python alpharsix-research/tools/research_cli.py export-mt5-train bounds --clock US_DST_EET \
  --train-start 2025-09-01T00:00:00Z --train-end 2025-09-15T00:00:00Z \
  --deals-start 2025-08-01T00:00:00Z --deals-end 2025-09-01T00:00:00Z
```

Tick 查询按小时分块，逐块终点为排他边界前一毫秒。`ticks.csv` 留存 MT5 接口返回的 Bid、Ask、毫秒、顺序和更新标记。MT5 会在快照中返回未更新一侧的最近有效值，因此审计这份文件时使用严格完整双边检查。下方的原生稀疏 CSV `--verify-mt5-flags` 专用于界面导出里空着未更新一侧的格式。终端返回错误或部分历史超时会使本次导出缺少完成清单。空块仍需结合券商交易日历复核覆盖。

用同样的四个窗口和时钟运行 `prepare`，传入终端导出目录与新的本地输出目录。它核对区间、行数、双边报价与成交品种，按原字节留存 `XAUUSD.csv` 和 `deals-server.csv`。`deals.csv` 将成交时间转换为 UTC，并可按订单号匹配早于成交的原始请求价格。如果持有原始请求日志，可加 `--requests FILE --request-evidence REFERENCE`。日志列为 `order_ticket,symbol,side,time_utc_ms,requested_price`。MT5 历史订单里的 `ORDER_PRICE_OPEN` 独立保留，只有与原始请求日志成功匹配的成交会进入滑点校准候选。默认至少需要 30 笔具备请求价的成交。

```bash
python alpharsix-research/tools/research_cli.py export-mt5-train prepare /path/to/mt5/export /path/to/new/train-draft \
  --clock US_DST_EET \
  --train-start 2025-09-01T00:00:00Z --train-end 2025-09-15T00:00:00Z \
  --deals-start 2025-08-01T00:00:00Z --deals-end 2025-09-01T00:00:00Z
```

配置草案为 [CFD 计划](../config/xauusd-bybit-train.yaml) 和 [品种规格模板](../config/xauusd-bybit-instruments.template.yaml)。以终端导出快照核对合约乘数、价格单位及手数步长，另核对券商佣金、时段与市场休市。`--instruments FILE` 将审核过的规格文件摘要写进登记草稿，`--license-reference REFERENCE` 记录可复查的许可凭证。现场输出 `XAUUSD.registration.draft.json`，格式见 [登记模板](../alpharsix/contracts/examples/xauusd-bybit-train-registration.template.json)。其中 `holdout_start_ms` 保守取获准 TRAIN 的排他终点，脚本只读取前述两段授权窗口。独立登记方核验并签署最终 `XAUUSD.json` 后，才可把签名、证明和 CSV 放入 TRAIN 目录。

## 签名与登记

`AlphaReplay` 和 `BaseTableExporter` 的 TRAIN 模式要求独立登记方签名。合成演示不用配密钥；旧的未签署训练文件不再接收，也不会自动改记为合成数据。

- 从受控、训练输入目录以外的位置将登记方 Ed25519 公钥（X.509 SubjectPublicKeyInfo DER）配置到 `ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY`。数据提交者不应有权限替换该配置或密钥，登记私钥不应出现在工作器、输入文件夹或仓库。
- 每个品种提供 `XAUUSD.csv`、`XAUUSD.json` 和 `XAUUSD.json.sig`。最后一个是 64 字节的原始 Ed25519 签名，签名消息由 ASCII 字符串 `AlphaRsiX/TRAIN-TICK/v1` 加换行，再拼接原样 JSON 字节组成。改动 JSON 格式、换行或编码也会令签名失效。
- 签署前由登记方独立核对券商原始 Bid/Ask 来源、品种、许可、时钟、日历、合约规格及训练边界。程序只接收签名有效、明确标为 TRAIN / ORIGINAL_BID_ASK、规格版本和品种一致的登记。拒绝保留区或由 M1 生成的 Tick；普通回测的“实盘验收未验证”不变。
- 程序将 CSV 逐块拷入独立的本地临时目录，同时比较签名里绑定的摘要，验证后只读该副本做回放。每品种单个分区最多 8 GiB；不改原件。完成或正常异常退出会清理副本，强制终止后应清理该运行留下的临时目录。输出记录登记、公钥与签名摘要。

签名证明该登记方认可这些确切字节，不会自动证明报价真伪、费用准确、独立盲测通过或能接实盘。当前未配置生产登记方，验收只用合成测试数据。

## MT5 原生单侧报价质检（不等于训练准入）

对保留了 `<FLAGS>` 列的 MT5 原始导出，可用：

```bash
python alpharsix-research/tools/research_cli.py ingest-ticks audit /path/to/raw.csv --format mt5 --symbol XAUUSD \
  --clock YOUR_VERIFIED_CLOCK --verify-mt5-flags --out /path/to/audit-report
```

`--clock` 使用已核实的券商时钟规则。此检查只在原生标记与 Bid/Ask 字段一致、当前文件已有有效完整报价且未跨过大缺口时，才沿用未更新的一侧。遇错重新等待完整报价。诊断报告分别记录验证通过的单侧更新、拒绝行数和原件摘要。该选项不会修改 CSV、生成训练证明或启用正式 TRAIN；独立登记、时间口径、授权及签名仍需单独验收。

## 合约身份与预热 K 线

- 分区命令必须显式传 `--instrument-type`；签名登记缺少 `instrument_type` 时拒绝，不再默认按现货处理。Bybit 的黄金 CFD 应使用 `--symbol XAUUSD --instrument-type CFD --broker-symbol XAUUSD.s`。研究品种是配置键，券商原始名称独立写入签名登记；合约类型不会自动设置时段、手续费、隔夜费或滑点。
- 分区工具将预热文件 SHA-256 写入 `warmup_sha256`，键限于 `H1`、`H4`、`D1`。没有预热时写 `{}`；旧登记无此字段则视为无预热，不读取目录里碰巧存在的文件。需由独立登记方在签名前核对来源及对应时钟。
- 两个 TRAIN 入口读取签名声明的文件，每个最多 4 MiB，验证并解析同一份字节。文件缺失、摘要不符、或 K 线收盘时间晚于 TRAIN 开始均拒绝。更换预热文件时必须重新核对并签名。

## 双路线训练资料：准备、复核、签署

这套工具只做**数据准备和开发验收**。数据能下载，不代表许可允许长期留存或私有云使用。没有数据许可原件、券商时间和合约规格证据时，先停在草稿。不得把 Dukascopy、Exness 报价当成 Bybit 的实盘点差、滑点或报价历史。

| 选择 | 准备方式 | 时钟 |
|---|---|---|
| `external_dukascopy` | 用 `fetch_ticks.py --route dukascopy` 按小时限流；首次仅取小区间，断点记录和原件摘要留存。下载失败不能记入已完成休市块。 | UTC |
| `external_exness` | 由操作者获得获准的月度 ZIP/CSV 后，用 `fetch_ticks.py --route exness` 本地校验和解包。 | UTC |
| `external_generic_utc` | 核对提供方、品种和范围，再归档合法的 UTC 双边 CSV。 | UTC |
| `mt5_throttled_python` | Windows 独立 `/portable` 只读终端；低优先级分片导出。先将 SDK 原始时间与已知 UTC 样本交叉核对，再明确传入时钟；请求的研究起止时间与清单窗口仍使用 UTC。 | `US_DST_EET` / `EU_DST_EET` / `UTC`（经核对） |
| `mt5_mql5_readonly` | 用本页 Bybit 命令；脚本的 `ChunkMinutes`（5–240）、`ThrottleSleepMs`（0–5000）和 `FlushEachChunk` 可从小批次调起。仅接受明确完成的清单。 | 经核实的终端服务器时钟 |

1. **分区。** 在受控数据目录运行 `prepare_train_partition.py --help`；指定需人工提供的真实许可引用、受核对的品种规格和两个不同的目的目录。原始归档、TRAIN 和记载 HOLDOUT 的目录互相分离。TRAIN 工作器只挂载准入后的 TRAIN 目录；不要挂载父目录或 HOLDOUT。文件权限只是辅助，实际隔离靠分开的账号和挂载。任何目录的首次生成运行均不等同于正式签名。
2. **复核配置。** 用 `validate_research_config.py --help` 检查冻结时钟、日历、合约费用、融资、三倍日和登记摘要。样本时钟诊断只找可疑边界，不能代替与券商确认。模板中的 `REVIEW_*` 不是成本证据。
3. **独立签署。** 登记人在 Linux/WSL 用 `train_registrar.py keygen --out-dir DIRECTORY` 在仓库、TRAIN 和共享挂载之外生成密钥。核对来源与许可后，把审核过的登记草稿保存成 `SYMBOL.json`，再用 `sign --train-dir DIR --symbol SYMBOL --private-key PEM --instruments YAML`。验证用 `verify --train-dir DIR --symbol SYMBOL --public-key DER --instruments YAML`。私钥只留在登记人的受控位置；运行方必须独立固定 DER 公钥，不从数据提交目录取公钥。
4. **开发试点。** 先跑合成链路，再用已验签 TRAIN；`run_xauusd_pilot.sh --with-micro` 仅显式开启，结果不是盈利或盲测结论。合成测试不授权执行真实采集、保留样本验收或生产部署。

### 路线 A/B 切换示例

先在仓库外设定 `RAW`（原始归档根）、`SPEC`（需真实审核的品种配置）、`DATA`（训练与保留区父路径），以及 `TRAIN_FROM`、`HOLDOUT_FROM`、`HOLDOUT_UNTIL` 三个已授权的 UTC 边界。以下示例不替你选择时间窗口、券商或授权。

```bash
# 路线 A：操作者已取得获准的通用 UTC CSV
python alpharsix-research/tools/research_cli.py fetch-ticks --route generic_utc --symbol XAUUSD \
  --broker-symbol "$SOURCE_SYMBOL" --input "$INCOMING_CSV" --out-dir "$RAW"

# 只填写人工复核过的来源与许可引用，不要写 TBD
: "${LICENSE_REFERENCE:?请先核对来源许可凭证}"
python alpharsix-research/tools/research_cli.py prepare-train-partition --route external_generic_utc \
  --raw-input "$RAW" --symbol XAUUSD --broker-symbol "$SOURCE_SYMBOL" \
  --venue "$SOURCE_VENUE" --source "$SOURCE_NAME" --instrument-type CFD \
  --license "$LICENSE_REFERENCE" --instruments "$SPEC" --clock UTC --calendar NY_17_V2 \
  --train-start "$TRAIN_FROM" --holdout-start "$HOLDOUT_FROM" --holdout-end "$HOLDOUT_UNTIL" \
  --train-out "$DATA/train_xauusd" --holdout-out "$DATA/holdout_xauusd"
```

单次 MT5 Python 导出的 31 天和节流上限不变。跨月按从早到晚传入多个已完成目录，例如 `--raw-input "$RAW_JAN" "$RAW_FEB" "$RAW_MAR" "$RAW_APR" "$RAW_MAY" "$RAW_JUN"`。外部归档允许不重叠的间隔；MT5 Python 归档必须首尾连续。准备工具会检查每份清单的范围和 CSV 字节哈希，且只在单独的 HOLDOUT 目录保存合并清单。MQL5 路线仍使用一个带 `export.tsv` 的已完成目录。示例不代表行情完整性或实盘验收。

以上假定研究用的合约是 CFD 且日历经复核。若真实品种或日历不同，选用相应登记类型和计划，不能套用示例。同一 CLI 切到 `mt5_throttled_python` 时，使用[只读 Windows 导出](../scripts/mt5-tick-exporter/README.md)生成的完整归档，并传入与各归档清单一致的已核实时钟；切到 `mt5_mql5_readonly` 时，指向带 `export.tsv` 的目录，使用已核验的 MQL5 时钟。成交候选只能从另一份**仅覆盖 TRAIN** 的完整 MQL5 导出提取（`--export-dir` 及先行成交窗）。不能将独立保留区加载到开发试点或 DEV 工作器。
