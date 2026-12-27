//+------------------------------------------------------------------+
//|                                                  AlphaParams.mqh |
//|        AlphaRsiX α-Rsi Evolvable Slot [L1 .set TARGET]           |
//|   Dimensionless parameters only. No absolute price thresholds.   |
//+------------------------------------------------------------------+
#ifndef __ALPHARSI_SLOTS_PARAMS_MQH__
#define __ALPHARSI_SLOTS_PARAMS_MQH__

input group "=== AlphaRsi Evolvable Filter Parameters (L1) ==="
input double InpMinAtrPctRank60m     = 0.15;   // Min 60m ATR percentile [0..1]
input double InpMaxAtrPctRank60m     = 0.95;   // Max 60m ATR percentile [0..1]
input double InpMaxSpreadAtrRatio    = 0.35;   // Max Spread / M1 ATR ratio
input double InpMaxMove5sAtrRatio    = 2.20;   // Max |5s move| / M1 ATR spike cap
input double InpMaxDistEma20Atr      = 2.50;   // Max |Price - EMA20_M5| / ATR_M5
input bool   InpBlockRolloverSession = true;   // Block UTC 21-22 rollover hour
input double AlphaStressSlippageMult = 1.00;   // Strategy Tester stress slippage multiplier (1.0 live)

#endif
