#ifndef AR_NEWS_EXECUTION
#define AR_NEWS_EXECUTION

void ConsiderEntry()
{
   if(!armed||position_id!=0) return;
   MqlTick q; if(!FreshQuote(q)) return;
   if(GetTickCount64()-observed_local_clock<(ulong)InpObserveMs || q.time_msc<observed_ms+InpObserveMs) return;
   armed=false;
   if(GetTickCount64()-observed_local_clock>(ulong)(InpObserveMs+InpMaxQuoteAgeMs) ||
      q.time_msc>observed_ms+InpObserveMs+InpMaxQuoteAgeMs || !ClockOk() || !MayTrade() || SymbolBusy())
   { AuditSignal("STALE_OR_DISABLED_OR_BUSY"); ClearSignal(); return; }
   decision_ms=q.time_msc; move_bps=(Mid(q)-anchor_mid)/anchor_mid*10000.0;
   entry_spread=SpreadBps(q);
   if(MathAbs(move_bps)<InpMinMoveBps || entry_spread>InpMaxSpreadBps)
   { AuditSignal("THRESHOLD_OR_SPREAD"); ClearSignal(); return; }
   direction=move_bps>0?1:-1;
   requested_price=direction>0?q.ask:q.bid;
   double ticksize=SymbolInfoDouble(_Symbol,SYMBOL_TRADE_TICK_SIZE);
   if(ticksize<=0) { AuditSignal("INVALID_TICK_SIZE"); ClearSignal(); return; }
   double stop=requested_price*(1-direction*InpStopBps/10000.0);
   double take=requested_price*(1+direction*InpTakeBps/10000.0);
   stop=direction>0?MathFloor(stop/ticksize)*ticksize:MathCeil(stop/ticksize)*ticksize;
   take=direction>0?MathCeil(take/ticksize)*ticksize:MathFloor(take/ticksize)*ticksize;
   double minDist=SymbolInfoInteger(_Symbol,SYMBOL_TRADE_STOPS_LEVEL)*_Point;
   if((direction>0 && (q.bid-stop<minDist || take-q.ask<minDist)) ||
      (direction<0 && (stop-q.ask<minDist || q.bid-take<minDist)) || stop<=0 || take<=0)
   { AuditSignal("INVALID_STOP_DISTANCE"); ClearSignal(); return; }
   // Durable write BEFORE order. Uncertain submission blocks all new trades until reconciled.
   if(!SavePending()) {blocked=true; return;}
   if(!MayTrade()) {blocked=true; return;}
   bool sent=direction>0?trade.Buy(InpLots,_Symbol,0,stop,take,"AR News Demo")
                         :trade.Sell(InpLots,_Symbol,0,stop,take,"AR News Demo");
   ulong deal=trade.ResultDeal();
   if(!sent || deal==0 || !HistoryDealSelect(deal))
   { blocked=true; Print("Uncertain demo submission: ",trade.ResultRetcode()); return; }
   position_id=(ulong)HistoryDealGetInteger(deal,DEAL_POSITION_ID);
   if(position_id==0 || !SavePending()) {blocked=true; return;}
   AuditSignal("DEMO_POSITION_RECORDED");
   Print("Demo position recorded; duration controlled, SL/TP remain on server.");
}
void ManagePosition()
{
   if(position_id==0 || !DemoAccount()) return;
   ulong ticket=OwnedPosition();
   if(ticket==0)
   {
      if(!RecordClosed()) Print("Awaiting complete close history for ",position_id);
      return;
   }
   long opened=PositionGetInteger(POSITION_TIME_MSC);
   long now=(long)TimeTradeServer()*1000;
   // Exclusively close our own demo position; never touch an unrelated account/position.
   if(opened>0 && now-opened>=InpHoldSeconds*1000 && DemoAccount() &&
      TerminalInfoInteger(TERMINAL_TRADE_ALLOWED) && MQLInfoInteger(MQL_TRADE_ALLOWED))
      trade.PositionClose(ticket,InpDeviationPoints);
}

#endif
