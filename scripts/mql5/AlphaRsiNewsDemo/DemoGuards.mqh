#ifndef AR_NEWS_GUARDS
#define AR_NEWS_GUARDS

bool DemoAccount()
{
   return !MQLInfoInteger(MQL_TESTER)
       && AccountInfoInteger(ACCOUNT_TRADE_MODE)==ACCOUNT_TRADE_MODE_DEMO
       && AccountInfoInteger(ACCOUNT_LOGIN)==InpExpectedDemoLogin
       && AccountInfoString(ACCOUNT_CURRENCY)=="USD";
}

bool MayTrade()
{
   return InpEnableDemoOrders && DemoAccount() && !blocked
       && TerminalInfoInteger(TERMINAL_CONNECTED)
       && TerminalInfoInteger(TERMINAL_TRADE_ALLOWED)
       && MQLInfoInteger(MQL_TRADE_ALLOWED);
}

bool SafeSource(const string s)
{
   if(StringLen(s)<3 || StringLen(s)>32) return false;
   for(int i=0;i<StringLen(s);i++)
   {
      ushort c=StringGetCharacter(s,i);
      if(!((c>='a'&&c<='z')||(c>='A'&&c<='Z')||(c>='0'&&c<='9')||c=='_'||c=='-'))
         return false;
   }
   return true;
}
bool IsAllowed(const ulong id)
{
   for(int i=0;i<ArraySize(event_ids);i++) if(event_ids[i]==id) return true;
   return false;
}
bool ReadIds()
{
   string parts[];
   int n=StringSplit(InpCalendarEventIds,',',parts);
   if(n<=0) return false;
   for(int i=0;i<n;i++)
   {
      StringTrimLeft(parts[i]); StringTrimRight(parts[i]);
      if(StringLen(parts[i])==0) return false;
      for(int j=0;j<StringLen(parts[i]);j++)
      {
         ushort c=StringGetCharacter(parts[i],j);
         if(c<'0'||c>'9') return false;
      }
      long id=StringToInteger(parts[i]);
      if(id<=0) return false;
      ArrayResize(event_ids,i+1); event_ids[i]=(ulong)id;
   }
   return true;
}
bool ClockOk()
{
   if(!InpConfirmClock || MathAbs(InpServerUtcOffsetMinutes)>840) return false;
   return MathAbs((long)TimeTradeServer()-(long)TimeGMT()-InpServerUtcOffsetMinutes*60)<=120;
}
long UtcMs(const long server_ms) { return server_ms-(long)InpServerUtcOffsetMinutes*60000; }
bool FreshQuote(MqlTick &q)
{
   if(!SymbolInfoTick(_Symbol,q) || q.bid<=0 || q.ask<q.bid || q.time_msc<=0) return false;
   long diff=(long)TimeTradeServer()*1000-q.time_msc;
   return diff>=-1000 && diff<=InpMaxQuoteAgeMs;
}
double Mid(const MqlTick &q) { return (q.ask+q.bid)/2.0; }
double SpreadBps(const MqlTick &q) { return (q.ask-q.bid)/Mid(q)*10000.0; }
bool SymbolBusy()
{
   // Do not interact with another EA's positions or pending orders, even on a demo account.
   for(int i=0;i<PositionsTotal();i++)
      if(PositionGetTicket(i)>0 && PositionGetString(POSITION_SYMBOL)==_Symbol) return true;
   for(int i=0;i<OrdersTotal();i++)
      if(OrderGetTicket(i)>0 && OrderGetString(ORDER_SYMBOL)==_Symbol) return true;
   return false;
}
ulong OwnedPosition()
{
   for(int i=0;i<PositionsTotal();i++)
   {
      ulong ticket=PositionGetTicket(i);
      if(ticket>0 && PositionGetString(POSITION_SYMBOL)==_Symbol
         && (ulong)PositionGetInteger(POSITION_MAGIC)==InpMagic
         && (ulong)PositionGetInteger(POSITION_IDENTIFIER)==position_id)
         return ticket;
   }
   return 0;
}

#endif
