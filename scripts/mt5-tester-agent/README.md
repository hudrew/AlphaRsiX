# Windows 本机 MT5 Strategy Tester Agent 使用指南

本目录提供零外部依赖的 Python 3 本机代理脚本 `mt5_tester_agent.py`，用于联通 **Windows 宿主机 MetaTrader 5** 与 **Docker/WSL2 中运行的 `market-alpharsix-web`** 后台，实现：

1. **自动扫描本机 `.ex5` EA 与 `.set` 参数模板**，同步到网页端下拉选择；
2. **网页端一键启动 MT5 回测 / 前向验证 / 遗传优化**（自动生成 `.ini` 与 `.set` 并调用 `terminal64.exe /config:...`）；
3. **双通道自动存档**：
   - 网页端发起的回测跑完后自动上传 HTML/XML 报告与 `.set` 存档；
   - **目录自动监听（Auto-Watcher）**：自动监听 `~/Documents/MT5-Backtest-AutoArchive/` 与 `<MT5数据目录>/MQL5/Files/alpharsix_bt_outbox/`，即使你在 MT5 GUI 里手动点“开始测试”并把报告保存到该目录（或接入 `AlpharsixBacktestExporter.mqh`），也会在 2~4 秒内自动上传存档并去重！

---

## 一键启动（PowerShell）

```powershell
# 默认连接 http://127.0.0.1:8088，自动探测本机 MT5 安装路径与数据目录
.\scripts\mt5-tester-agent\start-agent.ps1

# 如本机安装了多个券商 MT5，可显式指定 terminal64.exe 与自定义监听目录：
.\scripts\mt5-tester-agent\start-agent.ps1 `
  -Server "http://127.0.0.1:8089" `
  -Mt5Exe "C:\MT5-Tester-Portable\terminal64.exe" `
  -Mt5DataDir "C:\MT5-Tester-Portable" `
  -WatchDir "D:\MT5_Reports"

# 多隔离 Portable MT5 并发池（自动隔离槽位并防回退至默认/实盘目录）：
.\scripts\mt5-tester-agent\start-agent.ps1 `
  -Server "http://127.0.0.1:8089" `
  -WorkerDirs @("C:\MT5-Tester-Portable", "C:\MT5-Tester-Portable-2") `
  -MaxWorkers 2
```

## 网页实时净值与原件下载

将 `scripts/mql5/AlpharsixBacktestCurve.mqh` 放入 MT5 的 `MQL5/Include`，在 EA 中加入
`#include <AlpharsixBacktestCurve.mqh>` 并重新编译。在现有 `OnInit` 调用
`AlpharsixBacktestCurveOpen()`，在 `OnTick` 策略逻辑结束后调用 `AlpharsixBacktestCurveSample()`，
在 `OnDeinit` 调用 `AlpharsixBacktestCurveClose()`。已有成交事件处理的 EA 可在该函数中
调用 `AlpharsixBacktestCurveSample(true)` 补采成交时点。网页提交本机单次任务时勾选
「实时曲线（EA 已接入采样）」。Agent 使用 MT5 数据目录同级的 `Common/Files`，多个终端安装时
用 `--mt5-data-dir` 指定运行测试的终端数据目录。

采样周期与券商时区在 `config/mt5-backtest.yaml` 中配置。Agent 批量上送余额和净值，浏览器按
UTC 模拟时间绘图。实际报告、前向报告、运行参数和 MT5 输出的同名图表可从任务「原始文件」
下载。归档 ZIP 还可包含 `sampled_equity.csv`。原件上传上限为单文件 12 MiB、每任务合计
32 MiB。只有 EX5 且未接入采样的策略可以照常运行和导出原件。

如果网络中断导致报告未收到归档确认，Agent 会保留 `pending-jobs` 子目录中的 `report-upload.json`。
该文件包含主报告、参数、前向报告和图表的原始字节及 SHA-256。服务恢复后，使用同一服务地址和 Agent 凭据补传原任务。

```powershell
python .\scripts\mt5-tester-agent\mt5_tester_agent.py --retry-report "<日志中的 report-upload.json 路径>"
```

收到归档确认后，补传命令移除待上传文件。服务端已取消任务或已判定报告解析失败时，仍可从本机保留的文件中取回原件。

## 可选：MQL5 零手工自动导出钩子（`AlpharsixBacktestExporter.mqh`）

如果你希望在 MT5 GUI 里点完“开始”后**连“右键 → 保存报告”都省去**，可将 `scripts/mql5/AlpharsixBacktestExporter.mqh` 复制到 `MQL5/Include/`，在 EA 中加 2 行代码：

```mql5
#include <AlpharsixBacktestExporter.mqh>

void OnTesterDeinit()
{
   AlpharsixExportBacktestResult("MyTrendEA");
}
```
回测结束时会自动在 `MQL5/Files/alpharsix_bt_outbox/` 生成标准化 JSON，本机 Agent 秒级捕获并自动存档入库。
