# AlphaRsi MQL5 双模特征快照与插槽化模板（零 DLL）

本目录提供 Phase 1 标准的 `FeatureSnapshot v1` 埋点头文件与插槽骨架，供你嵌入自有 `.mq5` EA：

- `Core/FeatureExtractor.mqh`（只读底座）：在开仓/信号瞬间基于**已收盘 K 线（shift >= 1）**与最近 60 秒 Tick 环形缓存计算无量纲特征（`atr_pct_rank_60m`、`move_5s_atr_ratio`、`spread_atr_ratio`、`dist_ema20_atr`、`tick_rate_zscore_30s`、`session_bucket`），严禁未来函数与绝对价格硬编码。
- `Core/FeatureSnapshotLogger.mqh`（只读底座）：实盘 / 模拟盘 / Strategy Tester 同源写入 `FILE_COMMON` 目录下的标准 CSV，可直接上传至 AlphaRsiX 前端 **α-Rsi → 归因实验室**。
- `Slots/AlphaParams.mqh`、`Slots/AlphaEntryFilter.mqh`、`Slots/AlphaExitRule.mqh`（受控进化区）：纯参数/纯判定函数，严禁在 `Slots/` 内调用 `OrderSend` 或任何 `.dll`。

## 最小接入示例

```mql5
#include "AlphaRsi/Core/FeatureExtractor.mqh"
#include "AlphaRsi/Core/FeatureSnapshotLogger.mqh"
#include "AlphaRsi/Slots/AlphaEntryFilter.mqh"

CAlphaFeatureExtractor      g_feat;
CAlphaFeatureSnapshotLogger g_snap;

int OnInit()
{
   string mode = MQLInfoInteger(MQL_TESTER) ? "BACKTEST"
               : (AccountInfoInteger(ACCOUNT_TRADE_MODE) == ACCOUNT_TRADE_MODE_DEMO ? "DEMO" : "LIVE");
   g_feat.Init(_Symbol, 0.1, 0); // XAUUSD pipSize=0.1，按券商时钟传入 UTC 偏移秒数
   g_snap.Open("alpharsix_rsi_snapshots.csv", mode, IntegerToString(AccountInfoInteger(ACCOUNT_LOGIN)), MagicNumber);
   return INIT_SUCCEEDED;
}

void OnTick()
{
   g_feat.OnTickSample();
   // 触发策略信号时：
   // AlphaMarketFeatures f;
   // if(g_feat.Capture(f)) {
   //    bool ok = AlphaAllowEntry(f, "BUY");
   //    g_snap.LogSignal(g_snap.NextSignalUid(f.time_utc_ms), dealTicket, "BUY",
   //                     ok ? "EXECUTED" : "FILTERED_BY_SLOT", f, ...);
   // }
}
```
