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
      const string extra_json = "{}")
   {
      if(m_handle == INVALID_HANDLE) return;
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
         EscapeCsvField(extra_json));
      FileFlush(m_handle);
   }
};

#endif
