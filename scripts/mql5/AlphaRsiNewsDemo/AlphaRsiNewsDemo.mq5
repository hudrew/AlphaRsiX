// Research example: USD macro news, three-second momentum, demo account only.
// No live orders, no Tester calendar emulation, no network/file sharing outside FILE_COMMON.
#property strict
#property version "1.00"
#include <Trade/Trade.mqh>

#include "DemoConfig.mqh"
#include "DemoState.mqh"
#include "DemoGuards.mqh"
#include "DemoJournal.mqh"
#include "CalendarGate.mqh"
#include "MomentumExecution.mqh"

int OnInit()
{
   if(!DemoAccount() || !SafeSource(InpSourceRef) || InpSymbol!=_Symbol || !ReadIds() ||
      InpMagic==0 || InpObserveMs<3000 || InpObserveMs>30000 ||
      InpMaxCalendarAgeSec<1 || InpMaxCalendarAgeSec>10 ||
      InpMaxQuoteAgeMs<100 || InpMaxQuoteAgeMs>2000 || InpHoldSeconds<1 || InpHoldSeconds>300 ||
      InpMinMoveBps<=0 || InpMaxSpreadBps<=0 || InpStopBps<=0 || InpTakeBps<=0 ||
      InpLots<=0 || InpLots>0.01 || !MathIsValidNumber(InpLots) ||
      !MathIsValidNumber(InpMinMoveBps) || !MathIsValidNumber(InpMaxSpreadBps) ||
      !MathIsValidNumber(InpStopBps) || !MathIsValidNumber(InpTakeBps) ||
      InpStopBps>=10000 || InpTakeBps>=10000 || InpDeviationPoints<0 || InpDeviationPoints>100 || !ClockOk())
   {
      Print("News demo: explicit isolated USD demo account, symbol, calendar IDs, clock and bounded parameters required.");
      return INIT_PARAMETERS_INCORRECT;
   }
   double minlot=SymbolInfoDouble(_Symbol,SYMBOL_VOLUME_MIN);
   double step=SymbolInfoDouble(_Symbol,SYMBOL_VOLUME_STEP);
   if(step<=0 || InpLots<minlot || MathAbs(InpLots/step-MathRound(InpLots/step))>1e-8)
      return INIT_PARAMETERS_INCORRECT;
   lock_name="ARNews_"+IntegerToString(InpExpectedDemoLogin)+"_"+IntegerToString((long)InpMagic);
   if(!GlobalVariableCheck(lock_name) && !GlobalVariableTemp(lock_name)) return INIT_FAILED;
   if(!GlobalVariableSetOnCondition(lock_name,1.0,0.0)) return INIT_FAILED;
   lock_owned=true;
   pending_file="ar_news_"+InpSourceRef+"_pending.csv";
   closed_file="ar_news_"+InpSourceRef+"_closed.csv";
   if(!LoadPending())
   {
      blocked=true; Print("Unresolved order journal. No new orders; reconcile on the demo terminal.");
      return INIT_FAILED;
   }
   if(position_id==0 && SymbolBusy())
   {
      Print("Existing position/order for symbol; use a separate demo account.");
      return INIT_FAILED;
   }
   trade.SetExpertMagicNumber(InpMagic);
   trade.SetDeviationInPoints(InpDeviationPoints);
   trade.SetAsyncMode(false);
   if(!trade.SetTypeFillingBySymbol(_Symbol)) return INIT_FAILED;
   // Initialize from now: never trade a prior day's release on startup.
   MqlCalendarValue values[];
   if(CalendarValueLast(change_id,values,NULL,"USD")<0 || change_id==0)
      return INIT_FAILED;
   if(!EventSetMillisecondTimer(250)) return INIT_FAILED;
   return INIT_SUCCEEDED;
}
void OnDeinit(const int reason)
{
   EventKillTimer();
   if(lock_owned && lock_name!="") GlobalVariableSet(lock_name,0.0);
}
void OnTick()
{
   if(!DemoAccount()) return;
   ManagePosition();
   ConsiderEntry();
}
void OnTimer()
{
   if(!DemoAccount()) return;
   ManagePosition();
   PollNews();
}
