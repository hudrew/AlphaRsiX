//+------------------------------------------------------------------+
//|                                             AlphaEntryFilter.mqh |
//|        AlphaRsiX α-Rsi Evolvable Slot [L2/L3 TARGET]             |
//|   Pure predicate: NO OrderSend, NO DLL, NO absolute price rules. |
//+------------------------------------------------------------------+
#ifndef __ALPHARSI_SLOTS_ENTRY_FILTER_MQH__
#define __ALPHARSI_SLOTS_ENTRY_FILTER_MQH__

#include "../Core/FeatureExtractor.mqh"
#include "AlphaParams.mqh"

bool AlphaAllowEntry(const AlphaMarketFeatures &f, const string direction)
{
   if(InpBlockRolloverSession && f.session_bucket == "ROLLOVER")
      return false;
   if(f.atr_pct_rank_60m < InpMinAtrPctRank60m || f.atr_pct_rank_60m > InpMaxAtrPctRank60m)
      return false;
   if((f.spread_atr_ratio * MathMax(1.0, AlphaStressSlippageMult)) > InpMaxSpreadAtrRatio)
      return false;
   if(MathAbs(f.move_5s_atr_ratio) > InpMaxMove5sAtrRatio)
      return false;
   if(MathAbs(f.dist_ema20_atr) > InpMaxDistEma20Atr)
      return false;
   return true;
}

#endif
