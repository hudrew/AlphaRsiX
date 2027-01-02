# AlphaRsi MQL5 双模特征快照与插槽化模板（零 DLL）

本目录提供 Phase 1 标准的 `FeatureSnapshot v1` 埋点头文件与插槽骨架，供你嵌入自有 `.mq5` EA：

- `Core/FeatureExtractor.mqh`（只读底座）：在开仓/信号瞬间基于**已收盘 K 线（shift >= 1）**与最近 60 秒 Tick 环形缓存计算全部 23 个无量纲因果特征（核心波动/微结构特征 + 7 个方向性/形态扩展因子：`ema_slope_m5_atr`、`rsi14_m5_norm`、`ret_5bar_m5_atr`、`atr_m1_m5_ratio`、`bar_body_ratio_m1`、`wick_rejection_m1`、`tick_vol_ratio_60`），严禁未来函数与绝对价格硬编码。
- `Core/FeatureSnapshotLogger.mqh`（只读底座）：实盘 / 模拟盘 / Strategy Tester 同源写入 `FILE_COMMON` 目录下的标准 CSV，通过 `MergeExtraFeaturesJson()` 自动序列化上述 7 个扩展因子与 `sl_atr`，可直接上传至 AlphaRsiX 前端 **α-Rsi → 归因实验室**。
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
   g_snap.Open("alpha_rsi_snapshots_" + _Symbol + ".csv", mode, IntegerToString(AccountInfoInteger(ACCOUNT_LOGIN)), MagicNumber);
   return INIT_SUCCEEDED;
}

void OnTick()
{
   g_feat.OnTickSample();
   // 触发策略信号时：
   // AlphaMarketFeatures f;
   // if(g_feat.Capture(f)) {
   //    bool ok = AlphaAllowEntry(f, "BUY");
   //    if(!ok) {
   //       g_snap.LogSignal(g_snap.NextSignalUid(f.time_utc_ms), 0, "BUY", "FILTERED_BY_SLOT", f);
   //    }
   // }
}
```

## 压力测试参数与快照命名约定

- 特征快照 CSV 默认命名应为 `"alpha_rsi_snapshots_" + _Symbol + ".csv"`（写入 `FILE_COMMON`），与 Java 编排器派发路径一致；`mt5_tester_agent.py` 亦保留对旧文件名 `"alpharsix_rsi_snapshots.csv"` 的兼容回退。
- `Slots/AlphaParams.mqh` 中的 `AlphaStressSlippageMult` 默认值为 `1.0`（实盘），隔离 MT5 Strategy Tester 在 Stage B 压力测试阶段会自动改写为压力倍乘系数（如 `1.5`）；除 `AlphaEntryFilter.mqh` 已内置点差比加压拦截外，建议宿主 EA 在模拟/回测成交时按该倍乘叠加额外滑点/点差成本以获得真实的压力测试结果。

## 开平仓配对与 MFE/MAE 跟踪（`OnTradeTransaction` 示例）

为避免实盘或回测漏填平仓盈亏、`r_multiple`、`sl_atr` 及 `mfe_atr`/`mae_atr`，建议使用内置 `CAlphaDealLifecycleTracker` 在已收盘 M1 K 线更新浮盈/浮亏极值，并在 `OnTradeTransaction` 完成平仓配对落盘：

```mql5
CAlphaDealLifecycleTracker g_tracker;
datetime                   g_last_m1_bar = 0;

void OnTick()
{
   g_feat.OnTickSample();
   datetime cur_m1 = iTime(_Symbol, PERIOD_M1, 0);
   if(cur_m1 != g_last_m1_bar)
   {
      g_last_m1_bar = cur_m1;
      g_tracker.OnAlphaClosedBar(_Symbol); // 仅读取 shift=1 已收盘 K 线
   }
}

void OnTradeTransaction(
   const MqlTradeTransaction &trans,
   const MqlTradeRequest     &request,
   const MqlTradeResult      &result)
{
   if(trans.type != TRADE_TRANSACTION_DEAL_ADD) return;
   if(!HistoryDealSelect(trans.deal)) return;
   if(HistoryDealGetInteger(trans.deal, DEAL_MAGIC) != MagicNumber) return;

   long entry_type = HistoryDealGetInteger(trans.deal, DEAL_ENTRY);
   ulong pos_id    = (ulong)HistoryDealGetInteger(trans.deal, DEAL_POSITION_ID);
   long utc_ms     = (long)HistoryDealGetInteger(trans.deal, DEAL_TIME_MSC) - (long)g_feat.GetBrokerUtcOffsetSec() * 1000;

   if(entry_type == DEAL_ENTRY_IN)
   {
      AlphaMarketFeatures f;
      if(g_feat.Capture(f))
      {
         string dir = (HistoryDealGetInteger(trans.deal, DEAL_TYPE) == DEAL_TYPE_BUY) ? "BUY" : "SELL";
         g_tracker.OnAlphaDealOpened(pos_id, g_snap.NextSignalUid(utc_ms), dir,
                                     trans.price, trans.price_sl, 0.1, 0.0, f);
      }
   }
   else if(entry_type == DEAL_ENTRY_OUT || entry_type == DEAL_ENTRY_INOUT)
   {
      double pnl = HistoryDealGetDouble(trans.deal, DEAL_PROFIT)
                 + HistoryDealGetDouble(trans.deal, DEAL_COMMISSION)
                 + HistoryDealGetDouble(trans.deal, DEAL_SWAP);
      g_tracker.OnAlphaDealClosed(g_snap, pos_id, (long)trans.deal, utc_ms, pnl, RiskUsdPerTrade);
   }
}
```
