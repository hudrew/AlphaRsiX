#ifndef AR_NEWS_CONFIG
#define AR_NEWS_CONFIG

input bool   InpEnableDemoOrders = false;
input long   InpExpectedDemoLogin = 0;
input string InpSourceRef = "";             // unique pseudonymous source, letters/digits/_/-
input string InpSymbol = "";                // exact broker symbol, required
input ulong  InpMagic = 26024001;
input string InpCalendarEventIds = "";       // exact allowlisted high-impact USD event IDs, comma separated
input bool   InpConfirmClock = false;
input int    InpServerUtcOffsetMinutes = 0;  // verify against account and DST
input int    InpObserveMs = 3000;
input int    InpMaxCalendarAgeSec = 3;
input int    InpMaxQuoteAgeMs = 1000;
input double InpMinMoveBps = 0.0;            // must be explicitly configured
input double InpMaxSpreadBps = 0.0;
input double InpLots = 0.0;                  // must be explicitly configured; max 0.01 demo lots
input double InpStopBps = 0.0;               // server-side protection, required
input double InpTakeBps = 0.0;
input int    InpHoldSeconds = 30;
input int    InpDeviationPoints = 10;

#endif
