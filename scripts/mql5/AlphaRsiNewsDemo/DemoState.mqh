#ifndef AR_NEWS_STATE
#define AR_NEWS_STATE

CTrade trade;
ulong change_id=0, active_event=0, position_id=0;
long observed_ms=0, scheduled_ms=0, decision_ms=0;
ulong observed_local_clock=0, active_definition=0;
double anchor_mid=0, move_bps=0, requested_price=0, entry_spread=0;
int direction=0;
string pending_file, closed_file, lock_name;
bool armed=false, blocked=false, lock_owned=false;
ulong event_ids[];

#endif
