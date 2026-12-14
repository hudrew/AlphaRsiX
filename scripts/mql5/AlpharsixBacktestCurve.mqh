#ifndef __ALPHARSIX_BACKTEST_CURVE_MQH__
#define __ALPHARSIX_BACKTEST_CURVE_MQH__

// The Tester Agent supplies these inputs for an opted-in local backtest.
input string MrBacktestCurveJobId = "";
input int MrBacktestCurveSampleSec = 60;

int alpharsix_curve_file = INVALID_HANDLE;
long alpharsix_curve_seq = 0;
datetime alpharsix_curve_last_time = 0;
double alpharsix_curve_last_balance = 0;
double alpharsix_curve_last_equity = 0;
ulong alpharsix_curve_last_flush = 0;

void AlpharsixBacktestCurveOpen()
{
   if(!MQLInfoInteger(MQL_TESTER) || MQLInfoInteger(MQL_OPTIMIZATION)
      || MQLInfoInteger(MQL_FORWARD) || StringFind(MrBacktestCurveJobId, "mt5bt_") != 0
      || StringLen(MrBacktestCurveJobId) > 48)
      return;
   for(int i = 0; i < StringLen(MrBacktestCurveJobId); i++)
   {
      ushort ch = StringGetCharacter(MrBacktestCurveJobId, i);
      if(ch != '_' && (ch < 'a' || ch > 'z') && (ch < '0' || ch > '9'))
         return;
   }
   alpharsix_curve_file = FileOpen(MrBacktestCurveJobId + ".curve.csv",
                                FILE_WRITE | FILE_TXT | FILE_ANSI | FILE_COMMON | FILE_SHARE_READ, 0, CP_UTF8);
   if(alpharsix_curve_file == INVALID_HANDLE)
      Print("Alpharsix backtest curve: cannot open sample file (", GetLastError(), ")");
}

void AlpharsixBacktestCurveSample(bool force = false)
{
   if(alpharsix_curve_file == INVALID_HANDLE)
      return;
   datetime simulated_time = TimeCurrent();
   if(simulated_time <= 0 || (!force && alpharsix_curve_last_time != 0
      && simulated_time - alpharsix_curve_last_time < MathMax(1, MrBacktestCurveSampleSec)))
      return;

   double balance = AccountInfoDouble(ACCOUNT_BALANCE);
   double equity = AccountInfoDouble(ACCOUNT_EQUITY);
   if(!MathIsValidNumber(balance) || !MathIsValidNumber(equity)
      || (simulated_time == alpharsix_curve_last_time && balance == alpharsix_curve_last_balance
          && equity == alpharsix_curve_last_equity))
      return;

   string line = StringFormat("%I64d,%I64d,%.8f,%.8f\n", alpharsix_curve_seq + 1,
                              (long)simulated_time, balance, equity);
   if(FileWriteString(alpharsix_curve_file, line) == 0)
   {
      Print("Alpharsix backtest curve: sample write failed (", GetLastError(), ")");
      FileClose(alpharsix_curve_file);
      alpharsix_curve_file = INVALID_HANDLE;
      return;
   }
   alpharsix_curve_seq++;
   alpharsix_curve_last_time = simulated_time;
   alpharsix_curve_last_balance = balance;
   alpharsix_curve_last_equity = equity;
   ulong wall_time = GetTickCount64();
   if(alpharsix_curve_seq == 1 || force || wall_time - alpharsix_curve_last_flush >= 1000)
   {
      FileFlush(alpharsix_curve_file);
      alpharsix_curve_last_flush = wall_time;
   }
}

void AlpharsixBacktestCurveClose()
{
   if(alpharsix_curve_file == INVALID_HANDLE)
      return;
   AlpharsixBacktestCurveSample(true);
   if(alpharsix_curve_file != INVALID_HANDLE)
      FileClose(alpharsix_curve_file);
   alpharsix_curve_file = INVALID_HANDLE;
}

#endif
