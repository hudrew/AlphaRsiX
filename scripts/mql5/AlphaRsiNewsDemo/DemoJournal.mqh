#ifndef AR_NEWS_JOURNAL
#define AR_NEWS_JOURNAL

void AuditSignal(const string reason)
{
   if(!DemoAccount() || active_event==0) return;
   int h=FileOpen("ar_news_"+InpSourceRef+"_events.csv",FILE_READ|FILE_WRITE|FILE_CSV|FILE_ANSI|FILE_COMMON|FILE_SHARE_READ,',');
   if(h==INVALID_HANDLE) { blocked=true; return; }
   FileSeek(h,0,SEEK_END);
   if(FileTell(h)==0) FileWrite(h,"calendar_value_id","calendar_event_id","scheduled_utc_ms","observed_quote_utc_ms","reason","move_bps");
   FileWrite(h,IntegerToString((long)active_event),IntegerToString((long)active_definition),
      IntegerToString(UtcMs(scheduled_ms)),IntegerToString(UtcMs(observed_ms)),reason,DoubleToString(move_bps,8));
   FileFlush(h); FileClose(h);
}
void ClearSignal()
{
   armed=false; active_event=0; active_definition=0; observed_ms=0; scheduled_ms=0; decision_ms=0; observed_local_clock=0;
   anchor_mid=0; move_bps=0; direction=0; requested_price=0; entry_spread=0;
}
bool SavePending()
{
   int h=FileOpen(pending_file,FILE_WRITE|FILE_CSV|FILE_ANSI|FILE_COMMON,',');
   if(h==INVALID_HANDLE) return false;
   uint n=FileWrite(h,IntegerToString(InpExpectedDemoLogin),_Symbol,IntegerToString((long)InpMagic),
      IntegerToString(InpServerUtcOffsetMinutes),IntegerToString((long)position_id),
      IntegerToString((long)active_event),IntegerToString((long)active_definition),IntegerToString(scheduled_ms),IntegerToString(observed_ms),
      IntegerToString(decision_ms),IntegerToString(direction),DoubleToString(anchor_mid,12),
      DoubleToString(move_bps,8),DoubleToString(requested_price,12),DoubleToString(entry_spread,8));
   FileFlush(h); FileClose(h);
   return n>0;
}
bool LoadPending()
{
   if(!FileIsExist(pending_file,FILE_COMMON)) return true;
   int h=FileOpen(pending_file,FILE_READ|FILE_CSV|FILE_ANSI|FILE_COMMON,',');
   if(h==INVALID_HANDLE) return false;
   long login=StringToInteger(FileReadString(h));
   string pending_symbol=FileReadString(h);
   ulong pending_magic=(ulong)StringToInteger(FileReadString(h));
   int pending_offset=(int)StringToInteger(FileReadString(h));
   position_id=(ulong)StringToInteger(FileReadString(h));
   active_event=(ulong)StringToInteger(FileReadString(h));
   active_definition=(ulong)StringToInteger(FileReadString(h));
   scheduled_ms=StringToInteger(FileReadString(h));
   observed_ms=StringToInteger(FileReadString(h));
   decision_ms=StringToInteger(FileReadString(h));
   direction=(int)StringToInteger(FileReadString(h));
   anchor_mid=StringToDouble(FileReadString(h));
   move_bps=StringToDouble(FileReadString(h));
   requested_price=StringToDouble(FileReadString(h));
   entry_spread=StringToDouble(FileReadString(h));
   FileClose(h);
   // A pending zero position ID means interrupted order submission. Require human reconciliation.
   return login==InpExpectedDemoLogin && pending_symbol==_Symbol && pending_magic==InpMagic &&
      pending_offset==InpServerUtcOffsetMinutes && position_id>0 && active_event>0 && active_definition>0 &&
      observed_ms>0 && decision_ms>=observed_ms && (direction==1||direction==-1) &&
      anchor_mid>0 && requested_price>0;
}
bool RecordClosed()
{
   if(position_id==0 || OwnedPosition()>0 || !DemoAccount() || !ClockOk()) return false;
   if(!HistorySelectByPosition(position_id)) return false;
   double vin=0,vout=0,pin=0,pout=0,net=0;
   long open_ms=0,close_ms=0; ulong last_out=0;
   for(int i=0;i<HistoryDealsTotal();i++)
   {
      ulong d=HistoryDealGetTicket(i);
      if(d==0) return false;
      if(HistoryDealGetString(d,DEAL_SYMBOL)!=_Symbol ||
         (ulong)HistoryDealGetInteger(d,DEAL_MAGIC)!=InpMagic) return false;
      long ent=HistoryDealGetInteger(d,DEAL_ENTRY);
      double vol=HistoryDealGetDouble(d,DEAL_VOLUME), price=HistoryDealGetDouble(d,DEAL_PRICE);
      long ts=HistoryDealGetInteger(d,DEAL_TIME_MSC);
      long type=HistoryDealGetInteger(d,DEAL_TYPE);
      net+=HistoryDealGetDouble(d,DEAL_PROFIT)+HistoryDealGetDouble(d,DEAL_COMMISSION)
         +HistoryDealGetDouble(d,DEAL_SWAP)+HistoryDealGetDouble(d,DEAL_FEE);
      if(ent==DEAL_ENTRY_IN && ((direction>0&&type==DEAL_TYPE_BUY)||(direction<0&&type==DEAL_TYPE_SELL)))
      {
         vin+=vol; pin+=price*vol;
         if(open_ms==0||ts<open_ms) open_ms=ts;
      }
      else if(ent==DEAL_ENTRY_OUT && ((direction>0&&type==DEAL_TYPE_SELL)||(direction<0&&type==DEAL_TYPE_BUY)))
      {
         vout+=vol; pout+=price*vol;
         if(ts>=close_ms) {close_ms=ts; last_out=d;}
      }
      else return false;
   }
   if(vin<=0 || MathAbs(vin-vout)>1e-8 || open_ms<=0 || close_ms<open_ms || last_out==0 ||
      !MathIsValidNumber(net)) return false;
   double avg_in=pin/vin,avg_out=pout/vout;
   double entry_slip_bps=direction*(avg_in-requested_price)/anchor_mid*10000.0;
   int h=FileOpen(closed_file,FILE_READ|FILE_WRITE|FILE_CSV|FILE_ANSI|FILE_COMMON|FILE_SHARE_READ,',');
   if(h==INVALID_HANDLE) return false;
   FileSeek(h,0,SEEK_END);
   if(FileTell(h)==0)
      FileWrite(h,"schema_version","run_mode","source_ref_id","signal_uid","deal_ticket","magic_number",
         "symbol","direction","signal_action","open_time_utc_ms","close_time_utc_ms","net_profit_usd",
         "calendar_value_id","calendar_event_id","scheduled_utc_ms","observed_utc_ms","decision_utc_ms","move_bps",
         "requested_price","entry_price","exit_price","entry_spread_bps","entry_slippage_bps","volume");
   string uid=InpSourceRef+"_"+IntegerToString((long)position_id);
   uint n=FileWrite(h,"v1","DEMO",InpSourceRef,uid,IntegerToString((long)last_out),IntegerToString((long)InpMagic),
      _Symbol,direction>0?"BUY":"SELL","EXECUTED",IntegerToString(UtcMs(open_ms)),IntegerToString(UtcMs(close_ms)),
      DoubleToString(net,8),IntegerToString((long)active_event),IntegerToString((long)active_definition),IntegerToString(UtcMs(scheduled_ms)),
      IntegerToString(UtcMs(observed_ms)),IntegerToString(UtcMs(decision_ms)),DoubleToString(move_bps,8),
      DoubleToString(requested_price,12),DoubleToString(avg_in,12),DoubleToString(avg_out,12),
      DoubleToString(entry_spread,8),DoubleToString(entry_slip_bps,8),DoubleToString(vin,8));
   FileFlush(h); FileClose(h);
   if(n==0) return false;
   if(!FileDelete(pending_file,FILE_COMMON)) return false;
   position_id=0; ClearSignal(); return true;
}

#endif
