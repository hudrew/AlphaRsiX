//+------------------------------------------------------------------+
//|                                           AlpharsixSwitchClient.mqh |
//|     市场行情控制面 - 业务 EA 策略开关读取头文件 (零 DLL 依赖)     |
//|     复制到 MT5 的 MQL5/Include/ 目录并在业务 .mq5 中 #include     |
//+------------------------------------------------------------------+
#ifndef __ALPHARSIX_SWITCH_CLIENT_MQH__
#define __ALPHARSIX_SWITCH_CLIENT_MQH__

// 开关状态编码约定（与 Java 后端 Mt5StrategyControlService 严格一致）：
//   2 = ON        (允许开新仓 + 正常管理已有仓位)
//   1 = PAUSE_NEW (只平不开：禁止开新仓，已有持仓继续走止损/移盈/平仓逻辑)
//   0 = OFF       (暂停策略信号与开新仓，保留已有持仓保护)
#define ALPHARSIX_MODE_OFF       0
#define ALPHARSIX_MODE_PAUSE_NEW 1
#define ALPHARSIX_MODE_ON        2

#define ALPHARSIX_DIR_BOTH       0
#define ALPHARSIX_DIR_LONG_ONLY  1
#define ALPHARSIX_DIR_SHORT_ONLY 2

#define ALPHARSIX_GV_GLOBAL_MODE "MR_GLOBAL_MODE"
#define ALPHARSIX_GV_PREFIX      "MR_MODE_"
#define ALPHARSIX_GV_RISK_PREFIX "MR_RISK_MULT_"
#define ALPHARSIX_GV_BIAS_PREFIX "MR_DIR_BIAS_"
#define ALPHARSIX_GV_COMMIT      "MR_BRIDGE_COMMIT_V2"
#define ALPHARSIX_GV_SYNC_START  "MR_BRIDGE_SYNC_START_V2"
#define ALPHARSIX_GV_DEADLINE    "MR_BRIDGE_DEADLINE_V2"
#define ALPHARSIX_GV_LOGIN       "MR_BRIDGE_LOGIN_V2"
#define ALPHARSIX_GV_OWNER       "MR_BRIDGE_OWNER_V2"

bool AlpharsixReadLease(double &commit, const int maxStaleSec = 0)
{
   double start, deadline, login;
   double now = (double)GetTickCount64();
   return GlobalVariableCheck(ALPHARSIX_GV_OWNER)
       && GlobalVariableGet(ALPHARSIX_GV_COMMIT, commit) && commit > 0
       && GlobalVariableGet(ALPHARSIX_GV_LOGIN, login)
       && login > 0 && login == (double)AccountInfoInteger(ACCOUNT_LOGIN)
       && GlobalVariableGet(ALPHARSIX_GV_SYNC_START, start)
       && GlobalVariableGet(ALPHARSIX_GV_DEADLINE, deadline)
       && start <= now && now < deadline
       && (maxStaleSec <= 0 || now - start < 1000.0 * maxStaleSec);
}

//+------------------------------------------------------------------+
//| 读取指定 MagicNumber 当前生效的开关编码 (0=OFF, 1=PAUSE_NEW, 2=ON) |
//| 未绑定、未确认、过期均禁止开新仓。maxStaleSec 仅可缩短有效期。       |
//+------------------------------------------------------------------+
int AlpharsixGetEffectiveMode(const long magicNumber,
                           const int defaultModeIfUnbound = ALPHARSIX_MODE_PAUSE_NEW,
                           const int maxStaleSec = 0)
{
   int fallback = (defaultModeIfUnbound == ALPHARSIX_MODE_OFF) ? ALPHARSIX_MODE_OFF : ALPHARSIX_MODE_PAUSE_NEW;
   double commit, finalCommit, globalMode, stratMode;
   string key = ALPHARSIX_GV_PREFIX + IntegerToString(magicNumber);
   if(!AlpharsixReadLease(commit, maxStaleSec)
      || !GlobalVariableGet(ALPHARSIX_GV_GLOBAL_MODE, globalMode)
      || !GlobalVariableGet(key, stratMode)
      || !AlpharsixReadLease(finalCommit, maxStaleSec) || finalCommit != commit)
      return fallback;

   if((globalMode != 0 && globalMode != 1 && globalMode != 2)
      || (stratMode != 0 && stratMode != 1 && stratMode != 2))
      return fallback;
   return (int)MathMin(globalMode, stratMode);
}

//+------------------------------------------------------------------+
//| 判断是否计算策略信号。已有持仓管理独立执行。                      |
//+------------------------------------------------------------------+
bool AlpharsixIsStrategyEnabled(const long magicNumber,
                             const int defaultModeIfUnbound = ALPHARSIX_MODE_PAUSE_NEW)
{
   return AlpharsixGetEffectiveMode(magicNumber, defaultModeIfUnbound, 0) > ALPHARSIX_MODE_OFF;
}

//+------------------------------------------------------------------+
//| 判断策略当前是否允许开新仓（PAUSE_NEW 或 OFF 时返回 false）        |
//| 建议放在开单条件前调用；已有持仓的止损/移盈管理放在本函数之前执行   |
//+------------------------------------------------------------------+
bool AlpharsixCanOpenNewTrade(const long magicNumber,
                           const int defaultModeIfUnbound = ALPHARSIX_MODE_PAUSE_NEW,
                           const int maxStaleSec = 0)
{
   return AlpharsixGetEffectiveMode(magicNumber, defaultModeIfUnbound, maxStaleSec) >= ALPHARSIX_MODE_ON;
}

//+------------------------------------------------------------------+
//| 读取策略只读波动率/回撤仓位乘数 (0.0 ~ 1.5)。                      |
//| 租约过期、未授权或非 ON 状态强制返回 0.0。                         |
//+------------------------------------------------------------------+
double AlpharsixGetRiskMultiplier(const long magicNumber,
                                  const double defaultMult = 1.0,
                                  const int maxStaleSec = 0)
{
   if(AlpharsixGetEffectiveMode(magicNumber, ALPHARSIX_MODE_PAUSE_NEW, maxStaleSec) < ALPHARSIX_MODE_ON)
      return 0.0;
   double commit, finalCommit, mult;
   string key = ALPHARSIX_GV_RISK_PREFIX + IntegerToString(magicNumber);
   if(!AlpharsixReadLease(commit, maxStaleSec)
      || !GlobalVariableGet(key, mult)
      || !AlpharsixReadLease(finalCommit, maxStaleSec) || finalCommit != commit)
      return MathMax(0.0, MathMin(1.5, defaultMult));
   if(mult < 0.0 || mult > 1.5)
      return 0.0;
   return mult;
}

//+------------------------------------------------------------------+
//| 判断指定方向 (+1=BUY, -1=SELL) 是否被大周期方向偏置放行。          |
//| 非 ON 或租约过期强制返回 false；BOTH(0) 双向放行。                 |
//+------------------------------------------------------------------+
bool AlpharsixIsDirectionAllowed(const long magicNumber,
                                 const int directionSign,
                                 const int maxStaleSec = 0)
{
   if(directionSign == 0) return false;
   if(AlpharsixGetEffectiveMode(magicNumber, ALPHARSIX_MODE_PAUSE_NEW, maxStaleSec) < ALPHARSIX_MODE_ON)
      return false;
   double commit, finalCommit, bias;
   string key = ALPHARSIX_GV_BIAS_PREFIX + IntegerToString(magicNumber);
   if(!AlpharsixReadLease(commit, maxStaleSec)
      || !GlobalVariableGet(key, bias)
      || !AlpharsixReadLease(finalCommit, maxStaleSec) || finalCommit != commit)
      return true;
   int code = (int)bias;
   if(code == ALPHARSIX_DIR_LONG_ONLY)  return directionSign > 0;
   if(code == ALPHARSIX_DIR_SHORT_ONLY) return directionSign < 0;
   return code == ALPHARSIX_DIR_BOTH;
}

//+------------------------------------------------------------------+
//| 返回可读模式名称（便于打印日志或图表 Comment）                     |
//+------------------------------------------------------------------+
string AlpharsixModeLabel(const int modeCode)
{
   if(modeCode >= ALPHARSIX_MODE_ON)        return "ON";
   if(modeCode == ALPHARSIX_MODE_PAUSE_NEW) return "PAUSE_NEW";
   return "OFF";
}

#endif
