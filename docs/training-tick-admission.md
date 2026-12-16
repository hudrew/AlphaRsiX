# 真实训练 Tick 准入

`AlphaReplay` 和 `BaseTableExporter` 的 TRAIN 模式要求独立登记方签名。合成演示不用配密钥；旧的未签署训练文件不再接收，也不会自动改记为合成数据。

- 从受控、训练输入目录以外的位置将登记方 Ed25519 公钥（X.509 SubjectPublicKeyInfo DER）配置到 `ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY`。数据提交者不应有权限替换该配置或密钥，登记私钥不应出现在工作器、输入文件夹或仓库。
- 每个品种提供 `XAUUSD.csv`、`XAUUSD.json` 和 `XAUUSD.json.sig`。最后一个是 64 字节的原始 Ed25519 签名，签名消息由 ASCII 字符串 `AlphaRsiX/TRAIN-TICK/v1` 加换行，再拼接原样 JSON 字节组成。改动 JSON 格式、换行或编码也会令签名失效。
- 签署前由登记方独立核对券商原始 Bid/Ask 来源、品种、许可、时钟、日历、合约规格及训练边界。程序只接收签名有效、明确标为 TRAIN / ORIGINAL_BID_ASK、规格版本和品种一致的登记。拒绝保留区或由 M1 生成的 Tick；普通回测的“实盘验收未验证”不变。
- 程序将 CSV 逐块拷入独立的本地临时目录，同时比较签名里绑定的摘要，验证后只读该副本做回放。每品种单个分区最多 8 GiB；不改原件。完成或正常异常退出会清理副本，强制终止后应清理该运行留下的临时目录。输出记录登记、公钥与签名摘要。

签名证明该登记方认可这些确切字节，不会自动证明报价真伪、费用准确、独立盲测通过或能接实盘。当前未配置生产登记方，验收只用合成测试数据。

## MT5 原生单侧报价质检（不等于训练准入）

对保留了 `<FLAGS>` 列的 MT5 原始导出，可用：

```bash
python ingest_ticks.py audit /path/to/raw.csv --format mt5 --symbol XAUUSD \
  --clock YOUR_VERIFIED_CLOCK --verify-mt5-flags --out /path/to/audit-report
```

`--clock` 使用已核实的券商时钟规则。此检查只在原生标记与 Bid/Ask 字段一致、当前文件已有有效完整报价且未跨过大缺口时，才沿用未更新的一侧。遇错重新等待完整报价。诊断报告分别记录验证通过的单侧更新、拒绝行数和原件摘要。该选项不会修改 CSV、生成训练证明或启用正式 TRAIN；独立登记、时间口径、授权及签名仍需单独验收。

## 合约身份与预热 K 线

- 分区命令必须显式传 `--instrument-type`；签名登记缺少 `instrument_type` 时拒绝，不再默认按现货处理。Bybit 的黄金 CFD 应使用 `--symbol XAUUSD --instrument-type CFD --broker-symbol XAUUSD.s`。研究品种是配置键，券商原始名称独立写入签名登记；合约类型不会自动设置时段、手续费、隔夜费或滑点。
- 分区工具将预热文件 SHA-256 写入 `warmup_sha256`，键限于 `H1`、`H4`、`D1`。没有预热时写 `{}`；旧登记无此字段则视为无预热，不读取目录里碰巧存在的文件。需由独立登记方在签名前核对来源及对应时钟。
- 两个 TRAIN 入口读取签名声明的文件，每个最多 4 MiB，验证并解析同一份字节。文件缺失、摘要不符、或 K 线收盘时间晚于 TRAIN 开始均拒绝。更换预热文件时必须重新核对并签名。
