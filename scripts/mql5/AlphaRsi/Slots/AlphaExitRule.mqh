//+------------------------------------------------------------------+
//|                                                AlphaExitRule.mqh |
//|        AlphaRsiX α-Rsi Evolvable Slot [L2/L3 TARGET]             |
//|   Returns exit decision only. Execution remains in Core/.        |
//+------------------------------------------------------------------+
#ifndef __ALPHARSI_SLOTS_EXIT_RULE_MQH__
#define __ALPHARSI_SLOTS_EXIT_RULE_MQH__

#include "../Core/FeatureExtractor.mqh"

enum ENUM_ALPHA_EXIT_ACTION
{
   ALPHA_EXIT_HOLD = 0,
   ALPHA_EXIT_TRAIL_BE = 1,
   ALPHA_EXIT_CLOSE_NOW = 2
};

ENUM_ALPHA_EXIT_ACTION AlphaEvalExit(
   const AlphaMarketFeatures &f,
   const double unrealized_r,
   const long hold_duration_sec)
{
   if(unrealized_r >= 1.5 && f.spread_atr_ratio > 0.50)
      return ALPHA_EXIT_TRAIL_BE;
   return ALPHA_EXIT_HOLD;
}

#endif
