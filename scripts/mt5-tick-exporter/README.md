# 独立 Windows MT5 只读 Tick 导出

只适用于单独安装、预先配置好投资者（只读）账户的 MT5。使用自己的数据目录，禁用终端自动交易且不要加载 EA。不要把实盘安装目录当作导出终端，不要在命令、出品目录或仓库里保留账户凭据。脚本不会下单，也不会读取或导出成交历史。要保留只读 Deal 及滑点审核链路，请使用 MQL5 导出版本。

1. 在专用 `terminal64.exe` 旁创建空文件 `.alpharsix-readonly-portable`。先用 `/portable` 启动该终端，手动完成只读登录并在市场报价窗口选中精确券商品种。工具会核对终端安装路径和数据路径均为该目录、账户与终端交易均禁用、服务器名称与 `--venue` 一致。标记仅确认操作人分配了独立目录，不是授权证明。
2. 在独立 Windows Python 3.12 环境装官方 MetaTrader5 SDK，不要将其加到研究环境。先用小窗口验证覆盖与双边报价。示例只读导出，时间仅作演示：

```powershell
.\run_low_priority.ps1 -TerminalPath 'D:\MT5-Research\terminal64.exe' `
  -PythonPath 'D:\mt5-readonly-env\Scripts\python.exe' -Venue 'Bybit-Live-2' `
  -Symbol 'XAUUSD' -BrokerSymbol 'XAUUSD.s' -Start '2025-09-01T00:00:00Z' `
  -End '2025-09-01T02:00:00Z' -Clock 'US_DST_EET' -OutDir 'D:\PrivateResearch\quotes-01' -ChunkHours 1 -SleepMs 300
```

启动器将专用终端和导出进程绑定到指定 `-CoreMask`（默认第 0 号逻辑核）并降低 CPU 优先级。如果尚未启动已配置的专用终端，可显式加 `-LaunchTerminal`；启动时会短暂等待并有限次重试连接；若仍失败，检查独立终端。Start 和 End 必须带时区偏移，窗口与清单边界是实际 UTC。Clock（直接调用 Python 时为 --clock）应选实测的券商 SDK 时钟 US_DST_EET、EU_DST_EET 或 UTC。SDK 参数始终使用 UTC-aware datetime 承载所选服务器时间，不受 Windows 本地时区影响。CSV 保留服务器时间；后续切分须采用清单中的同一时钟。示例不是时钟证明，旧默认 UTC 归档请先核实源时钟。先以 5 分钟样本比对；夏令时重复小时若有报价，工具停止而不猜测归属。

同一目录续传需要 `-Resume`，且窗口、券商、品种、时钟和分片时长不变。每片的哈希和窗口都会核对；异常和空片不同，空片只是该次接口未返回数据，不等价于已证明休市。只有完成所有分片才写 `raw_archive_manifest.json`。导出过程被非正常终止而留下 `.export.lock` 时，先确认没有其他导出进程，再手动清除此锁并续传。存档和输出均应在仓库外；归档不是签署的 TRAIN，不代表数据许可、完整交易时段覆盖或实盘成本已核实。

合成测试不导入 MetaTrader5：

```bash
python3.12 -m unittest discover -s scripts/mt5-tick-exporter -p 'test_*.py'
```
