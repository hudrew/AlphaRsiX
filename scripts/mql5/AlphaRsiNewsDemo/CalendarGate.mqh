#ifndef AR_NEWS_CALENDAR
#define AR_NEWS_CALENDAR

void PollNews()
{
   MqlCalendarValue values[];
   ulong previous_change=change_id;
   int n=CalendarValueLast(change_id,values,NULL,"USD");
   if(n<0) {change_id=previous_change; return;}
   if(n==0||position_id!=0||blocked||!ClockOk()) return;
   MqlTick q; if(!FreshQuote(q)) return;
   int selected=-1, count=0;
   for(int i=0;i<n;i++)
   {
      if(!values[i].HasActualValue() || !IsAllowed(values[i].event_id)) continue;
      MqlCalendarEvent ev;
      if(!CalendarEventById(values[i].event_id,ev) || ev.importance!=CALENDAR_IMPORTANCE_HIGH) continue;
      long age=q.time_msc-(long)values[i].time*1000;
      if(age<0||age>InpMaxCalendarAgeSec*1000) continue;
      string key="ARN_"+IntegerToString(InpExpectedDemoLogin)+"_"+IntegerToString((long)InpMagic)+"_"+IntegerToString((long)values[i].id);
      if(GlobalVariableCheck(key)) continue;
      if(GlobalVariableSet(key,1.0)==0) { blocked=true; return; }
      count++; selected=i;
   }
   GlobalVariablesFlush();
   if(count==0) return;
   if(count!=1 || armed) { AuditSignal("OVERLAPPING_RELEASE"); ClearSignal(); return; }  // Overlapping observed releases: skip.
   active_event=values[selected].id;
   active_definition=values[selected].event_id;
   observed_local_clock=GetTickCount64();
   scheduled_ms=(long)values[selected].time*1000;
   observed_ms=q.time_msc;
   anchor_mid=Mid(q);
   armed=true;
   AuditSignal("OBSERVED");
   Print("Observed allowed release value ",active_event,"; waiting for three-second window");
}

#endif
