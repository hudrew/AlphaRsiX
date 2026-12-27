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
   // Dimensionless directional & microstructure alpha factors (strictly shift >= 1 closed bars)
   double   ema_slope_m5_atr;
   double   rsi14_m5_norm;
   double   ret_5bar_m5_atr;
   double   atr_m1_m5_ratio;
   double   bar_body_ratio_m1;
   double   wick_rejection_m1;
   double   tick_vol_ratio_60;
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
   int      m_ema5_m5_handle;
   int      m_rsi14_m5_handle;

   // True O(1) circular ring buffer of recent ticks (up to 8192 samples) for 5s/30s move and tick rate
   struct TickSample { long ts_ms; double mid; };
   TickSample m_ticks[];
   int        m_tick_head;
   int        m_tick_count;
   int        m_tick_cap;
   bool       m_tick_buf_overflow;

   int RingIndex(const int logical_offset) const
   {
      int idx = m_tick_head + logical_offset;
      if(idx >= m_tick_cap) idx -= m_tick_cap;
      return idx;
   }

public:
   CAlphaFeatureExtractor()
      : m_symbol(_Symbol), m_pip_size(0.1), m_broker_utc_offset_sec(0),
        m_atr_m1_handle(INVALID_HANDLE), m_atr_m5_handle(INVALID_HANDLE),
        m_ema20_m5_handle(INVALID_HANDLE), m_ema5_m5_handle(INVALID_HANDLE),
        m_rsi14_m5_handle(INVALID_HANDLE), m_tick_head(0), m_tick_count(0), m_tick_cap(8192),
        m_tick_buf_overflow(false)
   {
   }

   bool Init(
      const string symbol,
      const double pip_size,
      const int broker_utc_offset_sec = 0,
      const int atr_m1_period = 14,
      const int atr_m5_period = 14,
      const int ema_m5_period = 20)
   {
      m_symbol = symbol;
      m_pip_size = (pip_size > 0.0) ? pip_size : SymbolInfoDouble(symbol, SYMBOL_POINT) * 10.0;
      m_broker_utc_offset_sec = broker_utc_offset_sec;
      int safe_atr1 = MathMax(2, atr_m1_period);
      int safe_atr5 = MathMax(2, atr_m5_period);
      int safe_ema5 = MathMax(2, ema_m5_period);
      m_atr_m1_handle = iATR(m_symbol, PERIOD_M1, safe_atr1);
      m_atr_m5_handle = iATR(m_symbol, PERIOD_M5, safe_atr5);
      m_ema20_m5_handle = iMA(m_symbol, PERIOD_M5, safe_ema5, 0, MODE_EMA, PRICE_CLOSE);
      m_ema5_m5_handle = iMA(m_symbol, PERIOD_M5, 5, 0, MODE_EMA, PRICE_CLOSE);
      m_rsi14_m5_handle = iRSI(m_symbol, PERIOD_M5, 14, PRICE_CLOSE);
      ArrayResize(m_ticks, m_tick_cap);
      m_tick_head = 0;
      m_tick_count = 0;
      m_tick_buf_overflow = false;
      return (m_atr_m1_handle != INVALID_HANDLE && m_atr_m5_handle != INVALID_HANDLE
              && m_ema20_m5_handle != INVALID_HANDLE && m_ema5_m5_handle != INVALID_HANDLE
              && m_rsi14_m5_handle != INVALID_HANDLE);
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
      if(m_ema5_m5_handle != INVALID_HANDLE) IndicatorRelease(m_ema5_m5_handle);
      if(m_rsi14_m5_handle != INVALID_HANDLE) IndicatorRelease(m_rsi14_m5_handle);
   }

   void OnTickSample()
   {
      MqlTick tk;
      if(!SymbolInfoTick(m_symbol, tk)) return;
      long utc_ms = (long)tk.time_msc - (long)m_broker_utc_offset_sec * 1000;
      double mid = (tk.bid + tk.ask) * 0.5;

      // O(1) amortized eviction of ticks older than 65s from ring head
      long cutoff = utc_ms - 65000;
      while(m_tick_count > 0 && m_ticks[m_tick_head].ts_ms < cutoff)
      {
         m_tick_head++;
         if(m_tick_head >= m_tick_cap) m_tick_head = 0;
         m_tick_count--;
      }

      if(m_tick_count >= m_tick_cap)
      {
         // Only flag overflow when >8192 ticks arrive inside a single 65s window; overwrite oldest in O(1)
         m_tick_buf_overflow = true;
         m_ticks[m_tick_head].ts_ms = utc_ms;
         m_ticks[m_tick_head].mid = mid;
         m_tick_head++;
         if(m_tick_head >= m_tick_cap) m_tick_head = 0;
         return;
      }

      int tail = RingIndex(m_tick_count);
      m_ticks[tail].ts_ms = utc_ms;
      m_ticks[tail].mid = mid;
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
      PopulateExtendedAlphaFactors(out);
      return true;
   }

   // Build strictly causal (shift >= 1 closed bars only) dimensionless directional & microstructure extra factors JSON
   string BuildExtraFeaturesJson(const AlphaMarketFeatures &f) const
   {
      return StringFormat(
         "{\"ema_slope_m5_atr\":%.4f,\"rsi14_m5_norm\":%.4f,\"ret_5bar_m5_atr\":%.4f,\"atr_m1_m5_ratio\":%.4f,\"bar_body_ratio_m1\":%.4f,\"wick_rejection_m1\":%.4f,\"tick_vol_ratio_60\":%.4f%s}",
         f.ema_slope_m5_atr, f.rsi14_m5_norm, f.ret_5bar_m5_atr, f.atr_m1_m5_ratio,
         f.bar_body_ratio_m1, f.wick_rejection_m1, f.tick_vol_ratio_60,
         f.tick_buf_overflow ? ",\"tick_buf_overflow\":1" : ""
      );
   }

private:
   void PopulateExtendedAlphaFactors(AlphaMarketFeatures &out)
   {
      double ema5_buf[2];
      double ema20_buf[2];
      double atr5_buf[2];
      double rsi_buf[2];
      MqlRates m5_rates[7];
      MqlRates m1_rates[61];
      ArraySetAsSeries(ema5_buf, true);
      ArraySetAsSeries(ema20_buf, true);
      ArraySetAsSeries(atr5_buf, true);
      ArraySetAsSeries(rsi_buf, true);
      ArraySetAsSeries(m5_rates, true);
      ArraySetAsSeries(m1_rates, true);

      out.ema_slope_m5_atr = 0.0;
      out.rsi14_m5_norm = 0.0;
      out.ret_5bar_m5_atr = 0.0;
      out.atr_m1_m5_ratio = (out.atr_m5_pips > 1e-9) ? (out.atr_m1_pips / out.atr_m5_pips) : 0.0;
      out.bar_body_ratio_m1 = 0.0;
      out.wick_rejection_m1 = 0.0;
      out.tick_vol_ratio_60 = 1.0;

      if(CopyBuffer(m_ema5_m5_handle, 0, 1, 1, ema5_buf) >= 1
         && CopyBuffer(m_ema20_m5_handle, 0, 1, 1, ema20_buf) >= 1
         && CopyBuffer(m_atr_m5_handle, 0, 1, 1, atr5_buf) >= 1
         && atr5_buf[0] > 1e-9)
      {
         out.ema_slope_m5_atr = (ema5_buf[0] - ema20_buf[0]) / atr5_buf[0];
         if(CopyRates(m_symbol, PERIOD_M5, 1, 6, m5_rates) >= 6)
         {
            out.ret_5bar_m5_atr = (m5_rates[0].close - m5_rates[5].close) / atr5_buf[0];
         }
      }
      if(CopyBuffer(m_rsi14_m5_handle, 0, 1, 1, rsi_buf) >= 1)
      {
         out.rsi14_m5_norm = (rsi_buf[0] - 50.0) / 50.0;
      }
      if(CopyRates(m_symbol, PERIOD_M1, 1, 60, m1_rates) >= 60)
      {
         double rng = m1_rates[0].high - m1_rates[0].low;
         if(rng > 1e-9)
         {
            double body = m1_rates[0].close - m1_rates[0].open;
            double upper_wick = m1_rates[0].high - MathMax(m1_rates[0].open, m1_rates[0].close);
            double lower_wick = MathMin(m1_rates[0].open, m1_rates[0].close) - m1_rates[0].low;
            out.bar_body_ratio_m1 = body / rng;
            out.wick_rejection_m1 = (upper_wick - lower_wick) / rng;
         }
         double sum_vol = 0.0;
         for(int i = 0; i < 60; i++) sum_vol += (double)m1_rates[i].tick_volume;
         double avg_vol = sum_vol / 60.0;
         if(avg_vol > 1e-9) out.tick_vol_ratio_60 = (double)m1_rates[0].tick_volume / avg_vol;
      }
   }

private:
   double ComputeMoveWindow(const long now_ms, const long window_ms, const double current_mid)
   {
      long cutoff = now_ms - window_ms;
      for(int offset = m_tick_count - 1; offset >= 0; offset--)
      {
         int idx = RingIndex(offset);
         if(m_ticks[idx].ts_ms <= cutoff)
            return current_mid - m_ticks[idx].mid;
      }
      return (m_tick_count > 0) ? (current_mid - m_ticks[m_tick_head].mid) : 0.0;
   }

   double ComputeTickRateZScore(const long now_ms)
   {
      int recent_30s = 0;
      int prior_30s = 0;
      for(int offset = m_tick_count - 1; offset >= 0; offset--)
      {
         int idx = RingIndex(offset);
         long age = now_ms - m_ticks[idx].ts_ms;
         if(age <= 30000) recent_30s++;
         else if(age <= 60000) prior_30s++;
         else break;
      }
      double base = MathMax(1.0, (double)prior_30s);
      return ((double)recent_30s - base) / MathSqrt(base);
   }
};

#endif
