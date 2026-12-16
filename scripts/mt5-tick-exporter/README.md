# 独立 Windows MT5 只读 Tick 导出

只适用于单独安装、预先配置好投资者（只读）账户的 MT5。使用自己的数据目录，禁用终端自动交易且不要加载 EA。不要把实盘安装目录当作导出终端，不要在命令、出品目录或仓库里保留账户凭据。脚本不会下单，也不会读取或导出成交历史。要保留只读 Deal 及滑点审核链路，请使用 MQL5 导出版本。

1. 在专用 `terminal64.exe` 旁创建空文件 `.alpharsix-readonly-portable`。先用 `/portable` 启动该终端，手动完成只读登录并在市场报价窗口选中精确券商品种。工具会核对终端安装路径和数据路径均为该目录、账户与终端交易均禁用、服务器名称与 `--venue` 一致。标记仅确认操作人分配了独立目录，不是授权证明。
2. 在独立 Windows Python 3.12 环境装官方 MetaTrader5 SDK，不要将其加到研究环境。先用小窗口验证覆盖与双边报价。示例只读导出，时间仅作演示：

```powershell
.\run_low_priority.ps1 -TerminalPath 'D:\MT5-Research\terminal64.exe' `
  -PythonPath 'D:\mt5-readonly-env\Scripts\python.exe' -Venue 'Bybit-Live-2' `
  -Symbol 'XAUUSD' -BrokerSymbol 'XAUUSD.s' -Start '2025-09-01T00:00:00Z' `
  -End '2025-09-01T02:00:00Z' -OutDir 'D:\PrivateResearch\quotes-01' -ChunkHours 1 -SleepMs 300
```

启动器将专用终端和导出进程绑定到指定 `-CoreMask`（默认第 0 号逻辑核）并降低 CPU 优先级。如果尚未启动已配置的专用终端，可显式加 `-LaunchTerminal`；初始化失败时先检查终端状态，不要切到实盘进程使用。SDK 的[请求及响应均使用 UTC](https://www.mql5.com/en/docs/python_metatrader5/mt5copyticksrange_py)，输出窗口为左闭右开，不用 MQL5 导出器的经纪商墙钟设置。

同一目录续传需要 `-Resume`，且窗口、券商、品种和分片时长不变。每片的哈希和窗口都会核对；异常和空片不同，空片只是该次接口未返回数据，不等价于已证明休市。只有完成所有分片才写 `raw_archive_manifest.json`。导出过程被非正常终止而留下 `.export.lock` 时，先确认没有其他导出进程，再手动清除此锁并续传。存档和输出均应在仓库外；归档不是签署的 TRAIN，不代表数据许可、完整交易时段覆盖或实盘成本已核实。

合成测试不导入 MetaTrader5：

```bash
python3.12 -m unittest discover -s scripts/mt5-tick-exporter -p 'test_*.py'
```
