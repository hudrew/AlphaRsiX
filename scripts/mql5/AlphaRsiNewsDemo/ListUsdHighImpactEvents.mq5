// Read-only discovery helper; never submits a trade.
#property script_show_inputs
void OnStart()
{
   MqlCalendarEvent events[];
   int n=CalendarEventByCurrency("USD",events);
   if(n<0) { Print("Calendar unavailable, error=",GetLastError()); return; }
   for(int i=0;i<n;i++)
      if(events[i].importance==CALENDAR_IMPORTANCE_HIGH)
         Print("event_id=",events[i].id," | ",events[i].event_code," | ",events[i].name);
}
