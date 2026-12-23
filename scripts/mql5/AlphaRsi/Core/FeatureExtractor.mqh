//+------------------------------------------------------------------+
//|                                             FeatureExtractor.mqh |
//|           AlphaRsiX α-Rsi Core [IMMUTABLE - ZERO DLL]            |
//|   Computes dimensionless, relative market features at entry.     |
//+------------------------------------------------------------------+
#ifndef __ALPHARSI_FEATURE_EXTRACTOR_MQH__
#define __ALPHARSI_FEATURE_EXTRACTOR_MQH__

struct AlphaMarketFeatures
{
   string   symbol;
   long     time_utc_ms;
   string   session_bucket;
   int      hour_utc;
   int      weekday_utc;
   double   atr_m1_pips;
   double   atr_m5_pips;
   double   atr_pct_rank_60m;
   double   move_5s_atr_ratio;
   double   move_30s_atr_ratio;
   double   spread_atr_ratio;
   double   spread_pips;
   double   dist_ema20_atr;
   double   tick_rate_zscore_30s;
   string   regime_state;
   int      mins_to_high_impact_event;
   int      mins_since_high_impact_event;
   bool     tick_buf_overflow;
};

class CAlphaFeatureExtractor
{
private:
   string   m_symbol;
   double   m_pip_size;
   int      m_broker_utc_offset_sec;
   int      m_atr_m1_handle;
   int      m_atr_m5_handle;
   int      m_ema20_m5_handle;

   // Ring buffer of recent ticks (up to 60s, 8192 cap) for 5s/30s move and tick rate
   struct TickSample { long ts_ms; double mid; };
   TickSample m_ticks[];
   int        m_tick_count;
   int        m_tick_cap;
   bool       m_tick_buf_overflow;

public:
   CAlphaFeatureExtractor()
      : m_symbol(_Symbol), m_pip_size(0.1), m_broker_utc_offset_sec(0),
        m_atr_m1_handle(INVALID_HANDLE), m_atr_m5_handle(INVALID_HANDLE),
        m_ema20_m5_handle(INVALID_HANDLE), m_tick_count(0), m_tick_cap(8192),
        m_tick_buf_overflow(false)
   {
   }

   bool Init(const string symbol, const double pip_size, const int broker_utc_offset_sec = 0)
   {
      m_symbol = symbol;
      m_pip_size = (pip_size > 0.0) ? pip_size : SymbolInfoDouble(symbol, SYMBOL_POINT) * 10.0;
      m_broker_utc_offset_sec = broker_utc_offset_sec;
      m_atr_m1_handle = iATR(m_symbol, PERIOD_M1, 14);
      m_atr_m5_handle = iATR(m_symbol, PERIOD_M5, 14);
      m_ema20_m5_handle = iMA(m_symbol, PERIOD_M5, 20, 0, MODE_EMA, PRICE_CLOSE);
      ArrayResize(m_ticks, m_tick_cap);
      m_tick_count = 0;
      m_tick_buf_overflow = false;
      return (m_atr_m1_handle != INVALID_HANDLE && m_atr_m5_handle != INVALID_HANDLE && m_ema20_m5_handle != INVALID_HANDLE);
   }

   // Update broker UTC offset dynamically across DST transitions (e.g. +7200 winter / +10800 summer)
   // instead of freezing a single constant offset for multi-month Strategy Tester runs.
   void SetBrokerUtcOffsetSec(const int broker_utc_offset_sec)
   {
      m_broker_utc_offset_sec = broker_utc_offset_sec;
   }

   int GetBrokerUtcOffsetSec() const
   {
      return m_broker_utc_offset_sec;
   }

   void Deinit()
   {
      if(m_atr_m1_handle != INVALID_HANDLE) IndicatorRelease(m_atr_m1_handle);
      if(m_atr_m5_handle != INVALID_HANDLE) IndicatorRelease(m_atr_m5_handle);
      if(m_ema20_m5_handle != INVALID_HANDLE) IndicatorRelease(m_ema20_m5_handle);
   }

   void OnTickSample()
   {
      MqlTick tk;
      if(!SymbolInfoTick(m_symbol, tk)) return;
      long utc_ms = (long)tk.time_msc - (long)m_broker_utc_offset_sec * 1000;
      double mid = (tk.bid + tk.ask) * 0.5;
      if(m_tick_count >= m_tick_cap)
      {
         // Prune ticks older than 65s first; only flag overflow if 60s window itself exceeds 8192 ticks
         long cutoff = utc_ms - 65000;
         int keep_from = 0;
         while(keep_from < m_tick_count && m_ticks[keep_from].ts_ms < cutoff) keep_from++;
         if(keep_from == 0)
         {
            m_tick_buf_overflow = true;
            keep_from = m_tick_cap / 2;
         }
         for(int i = keep_from; i < m_tick_count; i++) m_ticks[i - keep_from] = m_ticks[i];
         m_tick_count -= keep_from;
      }
      m_ticks[m_tick_count].ts_ms = utc_ms;
      m_ticks[m_tick_count].mid = mid;
      m_tick_count++;
   }

   static string ResolveSessionBucket(const int hour_utc)
   {
      if(hour_utc == 21 || hour_utc == 22) return "ROLLOVER";
      if(hour_utc >= 23 || hour_utc < 7)   return "ASIA";
      if(hour_utc >= 7 && hour_utc < 9)    return "LONDON_OPEN";
      if(hour_utc >= 9 && hour_utc < 13)   return "LONDON_CORE";
      if(hour_utc >= 13 && hour_utc < 17)  return "NY_OVERLAP";
      return "NY_LATE";
   }

   bool Capture(
      AlphaMarketFeatures &out,
      const string regime_state = "UNKNOWN",
      const int mins_to_high_impact_event = -1,
      const int mins_since_high_impact_event = -1)
   {
      MqlTick tk;
      if(!SymbolInfoTick(m_symbol, tk)) return false;

      datetime utc_dt = (datetime)((long)tk.time - m_broker_utc_offset_sec);
      MqlDateTime dt;
      TimeToStruct(utc_dt, dt);

      double atr1_buf[61];
      double atr5_buf[2];
      double ema5_buf[2];
      ArraySetAsSeries(atr1_buf, true);
      ArraySetAsSeries(atr5_buf, true);
      ArraySetAsSeries(ema5_buf, true);
      // Strictly shift >= 1 (closed bars only, zero lookahead) and verify series order & full 60-bar window
      if(CopyBuffer(m_atr_m1_handle, 0, 1, 60, atr1_buf) < 60) return false;
      if(!ArrayGetAsSeries(atr1_buf)) return false;
      if(CopyBuffer(m_atr_m5_handle, 0, 1, 1, atr5_buf) < 1)   return false;
      if(CopyBuffer(m_ema20_m5_handle, 0, 1, 1, ema5_buf) < 1) return false;

      double atr_m1 = atr1_buf[0];
      double atr_m5 = atr5_buf[0];
      double ema20_m5 = ema5_buf[0];
      double mid = (tk.bid + tk.ask) * 0.5;
      double spread_price = MathMax(0.0, tk.ask - tk.bid);

      // ATR percentile rank over last 60 closed M1 bars
      int le_count = 0;
      for(int i = 0; i < 60; i++)
      {
         if(atr1_buf[i] <= atr_m1) le_count++;
      }

      long now_utc_ms = (long)tk.time_msc - (long)m_broker_utc_offset_sec * 1000;
      double move_5s = ComputeMoveWindow(now_utc_ms, 5000, mid);
      double move_30s = ComputeMoveWindow(now_utc_ms, 30000, mid);
      double tick_z = ComputeTickRateZScore(now_utc_ms);

      out.symbol = m_symbol;
      out.time_utc_ms = now_utc_ms;
      out.hour_utc = dt.hour;
      out.weekday_utc = (dt.day_of_week == 0) ? 7 : dt.day_of_week;
      out.session_bucket = ResolveSessionBucket(dt.hour);
      out.atr_m1_pips = atr_m1 / m_pip_size;
      out.atr_m5_pips = atr_m5 / m_pip_size;
      out.atr_pct_rank_60m = (double)le_count / 60.0;
      out.move_5s_atr_ratio = (atr_m1 > 0.0) ? (move_5s / atr_m1) : 0.0;
      out.move_30s_atr_ratio = (atr_m1 > 0.0) ? (move_30s / atr_m1) : 0.0;
      out.spread_pips = spread_price / m_pip_size;
      out.spread_atr_ratio = (atr_m1 > 0.0) ? (spread_price / atr_m1) : 0.0;
      out.dist_ema20_atr = (atr_m5 > 0.0) ? ((mid - ema20_m5) / atr_m5) : 0.0;
      out.tick_rate_zscore_30s = tick_z;
      out.regime_state = (StringLen(regime_state) > 0) ? regime_state : "UNKNOWN";
      out.mins_to_high_impact_event = mins_to_high_impact_event;
      out.mins_since_high_impact_event = mins_since_high_impact_event;
      out.tick_buf_overflow = m_tick_buf_overflow;
      m_tick_buf_overflow = false;
      return true;
   }

private:
   double ComputeMoveWindow(const long now_ms, const long window_ms, const double current_mid)
   {
      long cutoff = now_ms - window_ms;
      for(int i = m_tick_count - 1; i >= 0; i--)
      {
         if(m_ticks[i].ts_ms <= cutoff)
            return current_mid - m_ticks[i].mid;
      }
      return (m_tick_count > 0) ? (current_mid - m_ticks[0].mid) : 0.0;
   }

   double ComputeTickRateZScore(const long now_ms)
   {
      int recent_30s = 0;
      int prior_30s = 0;
      for(int i = m_tick_count - 1; i >= 0; i--)
      {
         long age = now_ms - m_ticks[i].ts_ms;
         if(age <= 30000) recent_30s++;
         else if(age <= 60000) prior_30s++;
         else break;
      }
      double base = MathMax(1.0, (double)prior_30s);
      return ((double)recent_30s - base) / MathSqrt(base);
   }
};

#endif
