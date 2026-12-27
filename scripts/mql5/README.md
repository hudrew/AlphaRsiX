# MT5 MQL5 桥接与研究脚本目录指南（本机 Windows 零 DLL）

## 目录索引

| 路径 | 用途 | 适用环境与边界 |
|---|---|---|
| `AlpharsixBridgeEA.mq5` / `AlpharsixSwitchClient.mqh` | 轻量心跳桥接 EA 与业务 EA 三行开仓许可头文件（`X-MT5-Control-Protocol: 2`） | 实盘/模拟盘只读监控与策略开关（仅控新开仓，不远程下单或强平） |
| `AlpharsixExportTrain.mq5` / `AlpharsixBacktestExporter.mqh` / `AlpharsixBacktestCurve.mqh` | MT5 回测净值曲线与训练样本导出工具 | 离线回测导出 |
| [AlphaRsi/](AlphaRsi/README.md) | α-Rsi 策略自进化公共无业务 SDK（`Core/` 只读 SHA-256 锁定 + `Slots/` 受控变异 + `CAlphaDealLifecycleTracker` 开平仓配对） | 回测/实盘同源埋点与隔离 Portable Tester 自进化（零 DLL、严格 `shift >= 1`） |
| [AlphaRsiNewsDemo/](AlphaRsiNewsDemo/README.md) | 黄金高影响新闻事件三秒顺势研究试点独立 DEMO EA（含日历门禁、执行护栏与日志） | **仅限隔离 DEMO 账户研究验证**，严禁直接用于实盘 |

---

# MT5 策略开关与实盘盈亏桥接部署指南（本机 Windows 零 DLL）

本目录根目录提供两个零外部依赖的 MQL5 桥接文件。它们通过终端开关提供新开仓许可，并上报只读盈亏。

* `AlpharsixBridgeEA.mq5` — 挂在 MT5 任意一个图表上的轻量心跳桥接 EA（每秒上报账户/持仓/今日平仓盈亏，并拉取网页端策略开关写入 MT5 全局变量）。
* `AlpharsixSwitchClient.mqh` — 业务 EA 引入的 3 行开关读取头文件。

## 快速接入（3 步）

### 1. 在 MT5 允许本机 WebRequest URL
打开 MT5 → **工具 (Tools) → 选项 (Options) → EA 交易 (Expert Advisors)**：
1. 勾选 **允许算法交易 (Allow algorithmic trading)**；
2. 勾选 **允许 WebRequest 用于列出的 URL**，添加：
   ```text
   http://127.0.0.1:8088
   ```
   （如未走 Nginx 8088 而直连 Java 8089，可添加 `http://127.0.0.1:8089`）

### 2. 部署并挂载 `AlpharsixBridgeEA.mq5`
1. 将 `AlpharsixBridgeEA.mq5` 与 `AlpharsixSwitchClient.mqh` 一同复制到 MT5 数据目录的 `MQL5/Experts/`。每个终端只挂载一个新版桥接 EA。
2. 在 MetaEditor 中按 `F7` 编译，将其拖到任意一张图表上（例如新建一张不跑策略的空白图表）；
3. 默认参数 `InpHeartbeatUrl = http://127.0.0.1:8088/api/mt5/bridge/heartbeat` 即可，图表左上角出现 `ONLINE` 即表示与网页后台联通成功。

### 3. 在业务 EA 中检查开仓权限
1. 将 `AlpharsixSwitchClient.mqh` 复制到 MT5 数据目录的 `MQL5/Include/`；
2. 在业务 EA 代码中加入：
```mql5
#include <AlpharsixSwitchClient.mqh>

void OnTick()
{
   // ... 这里保留你原有的已有持仓止损 / 移动止盈 / 平仓管理逻辑 ...

   // 2) 开新仓前检查（PAUSE_NEW / HALT 熔断 / 日亏风控触发时拦截开新仓）
   if (!AlpharsixCanOpenNewTrade(InpMagic)) return;

   // ... 原有开新仓逻辑 ...
}
```
3. 重新编译所有接入的业务 EA，在每个开仓入口前检查 `AlpharsixCanOpenNewTrade`。旧模板若在持仓管理前调用 `AlpharsixIsStrategyEnabled` 并提前返回，将该判断移至持仓管理之后。
4. 在网页端 **「工作台与监控 → MT5 策略与实盘盈亏」** 中绑定 `MagicNumber`。首次连接或失联恢复后，先等待终端确认只平不开，再核对当前策略配置并点击「重新授权开仓」或将全局模式切换为「全部运行」。

升级时配套更新 Java 服务、桥接 EA 和业务 EA 的头文件。新版桥接以 `X-MT5-Control-Protocol: 2` 获取完整开关表，下一次心跳带回实际值。旧版心跳仍可上报，但服务端下发的开仓许可保持暂停。新版头文件对未绑定、无效响应、首次同步前以及过期的许可均禁止开仓。`InpFailSafeMode` 已移除，`InpFailSafeSec` 只会缩短后端许可有效期。正式接入前在独立环境编译并验证业务 EA 的持仓保护路径。
