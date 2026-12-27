//+------------------------------------------------------------------+
//|                                       FeatureSnapshotLogger.mqh  |
//|           AlphaRsiX α-Rsi Core [IMMUTABLE - ZERO DLL]            |
//|   Dual-mode (LIVE/DEMO/BACKTEST) CSV feature snapshot writer.    |
//+------------------------------------------------------------------+
#ifndef __ALPHARSI_FEATURE_SNAPSHOT_LOGGER_MQH__
#define __ALPHARSI_FEATURE_SNAPSHOT_LOGGER_MQH__

#include "FeatureExtractor.mqh"

class CAlphaFeatureSnapshotLogger
{
private:
   int      m_handle;
   string   m_run_mode;
   string   m_source_ref_id;
   long     m_magic;
   long     m_seq;

public:
   CAlphaFeatureSnapshotLogger()
      : m_handle(INVALID_HANDLE), m_run_mode("BACKTEST"), m_source_ref_id("local"), m_magic(0), m_seq(0)
   {
   }

   bool Open(const string filename, const string run_mode, const string source_ref_id, const long magic)
   {
      m_run_mode = run_mode;
      m_source_ref_id = source_ref_id;
      m_magic = magic;

      bool exists = FileIsExist(filename, FILE_COMMON);
      m_handle = FileOpen(filename, FILE_WRITE | FILE_READ | FILE_CSV | FILE_ANSI | FILE_COMMON, ',');
      if(m_handle == INVALID_HANDLE) return false;

      FileSeek(m_handle, 0, SEEK_END);
      if(!exists || FileTell(m_handle) == 0)
      {
         FileWrite(m_handle,
            "schema_version", "run_mode", "source_ref_id", "signal_uid", "deal_ticket",
            "magic_number", "symbol", "direction", "signal_action", "open_time_utc_ms",
            "close_time_utc_ms", "session_bucket", "hour_utc", "weekday_utc",
            "atr_m1_pips", "atr_m5_pips", "atr_pct_rank_60m", "move_5s_atr_ratio",
            "move_30s_atr_ratio", "spread_atr_ratio", "spread_pips", "dist_ema20_atr",
            "tick_rate_zscore_30s", "regime_state", "expected_slippage_pips",
            "net_profit_usd", "r_multiple", "mfe_atr", "mae_atr", "hold_duration_sec",
            "mins_to_high_impact_event", "mins_since_high_impact_event", "sl_atr",
            "extra_features_json");
      }
      return true;
   }

   void Close()
   {
      if(m_handle != INVALID_HANDLE)
      {
         FileFlush(m_handle);
         FileClose(m_handle);
         m_handle = INVALID_HANDLE;
      }
   }

   string NextSignalUid(const long time_utc_ms)
   {
      m_seq++;
      return StringFormat("%s_%I64d_%I64d_%I64d", m_run_mode, m_magic, time_utc_ms, m_seq);
   }

   static string EscapeCsvField(const string raw)
   {
      string escaped = raw;
      StringReplace(escaped, "\"", "\"\"");
      if(StringFind(escaped, ",") >= 0 || StringFind(escaped, "\"") >= 0
         || StringFind(escaped, "\n") >= 0 || StringFind(escaped, "\r") >= 0)
      {
         return "\"" + escaped + "\"";
      }
      return escaped;
   }

   static string MergeExtraFeaturesJson(
      const AlphaMarketFeatures &f,
      const double sl_atr,
      const string extra_json)
   {
      string base_fields = StringFormat(
         "\"ema_slope_m5_atr\":%.4f,\"rsi14_m5_norm\":%.4f,\"ret_5bar_m5_atr\":%.4f,\"atr_m1_m5_ratio\":%.4f,\"bar_body_ratio_m1\":%.4f,\"wick_rejection_m1\":%.4f,\"tick_vol_ratio_60\":%.4f",
         f.ema_slope_m5_atr, f.rsi14_m5_norm, f.ret_5bar_m5_atr, f.atr_m1_m5_ratio,
         f.bar_body_ratio_m1, f.wick_rejection_m1, f.tick_vol_ratio_60
      );
      if(f.tick_buf_overflow)
         base_fields += ",\"tick_buf_overflow\":1";
      if(sl_atr > 0.0 && StringFind(extra_json, "\"sl_atr\"") < 0)
         base_fields += StringFormat(",\"sl_atr\":%.4f", sl_atr);

      string trimmed = extra_json;
      StringTrimLeft(trimmed);
      StringTrimRight(trimmed);
      if(StringLen(trimmed) > 2 && StringGetCharacter(trimmed, 0) == '{'
         && StringGetCharacter(trimmed, StringLen(trimmed) - 1) == '}')
      {
         string inner = StringSubstr(trimmed, 1, StringLen(trimmed) - 2);
         StringTrimLeft(inner);
         StringTrimRight(inner);
         if(StringLen(inner) > 0)
            return "{" + base_fields + "," + inner + "}";
      }
      return "{" + base_fields + "}";
   }

   void LogSignal(
      const string signal_uid,
      const long deal_ticket,
      const string direction,
      const string signal_action,
      const AlphaMarketFeatures &f,
      const long close_time_utc_ms = 0,
      const double expected_slippage_pips = 0.0,
      const double net_profit_usd = 0.0,
      const double r_multiple = 0.0,
      const double mfe_atr = 0.0,
      const double mae_atr = 0.0,
      const long hold_duration_sec = 0,
      const double sl_atr = 0.0,
      const string extra_json = "{}")
   {
      if(m_handle == INVALID_HANDLE) return;
      string mins_to_str = (f.mins_to_high_impact_event >= 0) ? IntegerToString(f.mins_to_high_impact_event) : "";
      string mins_since_str = (f.mins_since_high_impact_event >= 0) ? IntegerToString(f.mins_since_high_impact_event) : "";
      string sl_atr_str = (sl_atr > 0.0) ? DoubleToString(sl_atr, 4) : "";
      string merged_extra = MergeExtraFeaturesJson(f, sl_atr, extra_json);
      FileWrite(m_handle,
         "v1",
         m_run_mode,
         m_source_ref_id,
         signal_uid,
         deal_ticket,
         m_magic,
         f.symbol,
         direction,
         signal_action,
         f.time_utc_ms,
         close_time_utc_ms,
         f.session_bucket,
         f.hour_utc,
         f.weekday_utc,
         DoubleToString(f.atr_m1_pips, 4),
         DoubleToString(f.atr_m5_pips, 4),
         DoubleToString(f.atr_pct_rank_60m, 4),
         DoubleToString(f.move_5s_atr_ratio, 4),
         DoubleToString(f.move_30s_atr_ratio, 4),
         DoubleToString(f.spread_atr_ratio, 4),
         DoubleToString(f.spread_pips, 4),
         DoubleToString(f.dist_ema20_atr, 4),
         DoubleToString(f.tick_rate_zscore_30s, 4),
         f.regime_state,
         DoubleToString(expected_slippage_pips, 4),
         DoubleToString(net_profit_usd, 2),
         DoubleToString(r_multiple, 4),
         DoubleToString(mfe_atr, 4),
         DoubleToString(mae_atr, 4),
         hold_duration_sec,
         mins_to_str,
         mins_since_str,
         sl_atr_str,
         EscapeCsvField(merged_extra));
      FileFlush(m_handle);
   }
};

// Lightweight open-position tracker pairing entry features with closed-bar MFE/MAE & exit PnL
struct AlphaTrackedPosition
{
   ulong               position_id;
   string              signal_uid;
   string              direction;
   double              entry_price;
   double              sl_price;
   double              atr_m1_price;
   double              sl_atr;
   double              expected_slippage_pips;
   double              max_fav_price;
   double              max_adv_price;
   AlphaMarketFeatures entry_features;
};

class CAlphaDealLifecycleTracker
{
private:
   AlphaTrackedPosition m_open[];

public:
   void OnAlphaDealOpened(
      const ulong position_id,
      const string signal_uid,
      const string direction,
      const double entry_price,
      const double sl_price,
      const double pip_size,
      const double expected_slippage_pips,
      const AlphaMarketFeatures &entry_features)
   {
      int sz = ArraySize(m_open);
      ArrayResize(m_open, sz + 1);
      double atr_px = MathMax(1e-9, entry_features.atr_m1_pips * MathMax(1e-9, pip_size));
      double sl_dist = (sl_price > 0.0) ? MathAbs(entry_price - sl_price) : 0.0;
      m_open[sz].position_id = position_id;
      m_open[sz].signal_uid = signal_uid;
      m_open[sz].direction = direction;
      m_open[sz].entry_price = entry_price;
      m_open[sz].sl_price = sl_price;
      m_open[sz].atr_m1_price = atr_px;
      m_open[sz].sl_atr = (sl_dist > 0.0) ? (sl_dist / atr_px) : 0.0;
      m_open[sz].expected_slippage_pips = expected_slippage_pips;
      m_open[sz].max_fav_price = 0.0;
      m_open[sz].max_adv_price = 0.0;
      m_open[sz].entry_features = entry_features;
   }

   // Call once per closed M1 bar (shift=1, zero lookahead) to accumulate MFE/MAE in ATR units
   void OnAlphaClosedBar(const string symbol)
   {
      double hi = iHigh(symbol, PERIOD_M1, 1);
      double lo = iLow(symbol, PERIOD_M1, 1);
      int sz = ArraySize(m_open);
      for(int i = 0; i < sz; i++)
      {
         if(m_open[i].entry_features.symbol != symbol) continue;
         bool is_buy = (m_open[i].direction == "BUY");
         double fav = is_buy ? (hi - m_open[i].entry_price) : (m_open[i].entry_price - lo);
         double adv = is_buy ? (m_open[i].entry_price - lo) : (hi - m_open[i].entry_price);
         if(fav > m_open[i].max_fav_price) m_open[i].max_fav_price = fav;
         if(adv > m_open[i].max_adv_price) m_open[i].max_adv_price = adv;
      }
   }

   bool OnAlphaDealClosed(
      CAlphaFeatureSnapshotLogger &logger,
      const ulong position_id,
      const long close_deal_ticket,
      const long close_time_utc_ms,
      const double net_profit_usd,
      const double risk_usd)
   {
      int sz = ArraySize(m_open);
      for(int i = 0; i < sz; i++)
      {
         if(m_open[i].position_id != position_id) continue;
         AlphaTrackedPosition p = m_open[i];
         double r_mult = (risk_usd > 1e-6) ? (net_profit_usd / risk_usd) : 0.0;
         double mfe_atr = p.max_fav_price / p.atr_m1_price;
         double mae_atr = p.max_adv_price / p.atr_m1_price;
         long hold_sec = MathMax(0, (close_time_utc_ms - p.entry_features.time_utc_ms) / 1000);
         string extra = (p.sl_atr > 0.0) ? StringFormat("{\"sl_atr\":%.4f}", p.sl_atr) : "{}";
         logger.LogSignal(
            p.signal_uid,
            close_deal_ticket,
            p.direction,
            "EXECUTED",
            p.entry_features,
            close_time_utc_ms,
            p.expected_slippage_pips,
            net_profit_usd,
            r_mult,
            mfe_atr,
            mae_atr,
            hold_sec,
            p.sl_atr,
            extra);
         // Remove closed position from array
         for(int j = i + 1; j < sz; j++) m_open[j - 1] = m_open[j];
         ArrayResize(m_open, sz - 1);
         return true;
      }
      return false;
   }
};

#endif
