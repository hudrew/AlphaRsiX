//+------------------------------------------------------------------+
//|                                               AlpharsixBridgeEA.mq5 |
//|   市场行情控制面 - MT5 轻量级心跳与只读行情桥接 EA (零 DLL，仅 WebRequest)|
//|   职责：1) 每秒上报账户净值/持仓/今日平仓盈亏                        |
//|        2) 拉取网页端策略开关并写入终端 GlobalVariable                |
//|        3) (可选)定时只读推送 M1/H1/D1 K线与 MT5 原生财经日历作为免墙源 |
//|   安全边界：本 EA 不执行任何下单/平仓操作，仅做只读上报与开关同步     |
//+------------------------------------------------------------------+
#property copyright "market-alpharsix-web"
#property version   "1.30"
#property strict

#include "AlpharsixSwitchClient.mqh"

input string               InpHeartbeatUrl       = "http://127.0.0.1:8088/api/mt5/bridge/heartbeat"; // 后台心跳接口
input string               InpBridgeToken        = "";                  // 可选令牌（与 MT5_BRIDGE_TOKEN 一致，本机可留空）
input string               InpAccountIdOverride  = "";                  // 可选自定义账户标识（留空则自动 DEMO_/LIVE_+账号）
input int                  InpPollIntervalSec    = 1;                   // 心跳间隔（秒，建议 1~2）
input int                  InpHttpTimeoutMs      = 2500;                // HTTP 超时（毫秒）
input int                  InpFailSafeSec        = 30;                  // 本机开仓许可上限（同时受后端超时约束）
input bool                 InpShowChartComment   = true;                // 是否在图表左上角显示同步状态
input bool                 InpPushMarketBars     = true;                // 开启免代理只读 K 线推送（兜底数据源）
input string               InpMarketIngestUrl    = "http://127.0.0.1:8088/api/kline/mt5-ingest"; // K线与日历上报接口
input string               InpMarketSymbols      = "XAUUSD,EURUSD,USDJPY,GBPJPY"; // 上报品种（自动匹配经纪商后缀）
input int                  InpPushBarsIntervalSec = 60;                 // K 线推送周期（秒，建议 30~60）
input bool                 InpPushMt5Calendar    = true;                // 开启 MT5 原生财经日历兜底推送

datetime g_lastSuccessTime     = 0;
long     g_controlAck          = 0;
bool     g_ownsControl         = false;
long     g_lastConfigVer       = 0;
string   g_lastGlobalMode      = "UNKNOWN";
string   g_lastErrorText       = "";
int      g_syncedCount         = 0;
bool     g_sending             = false;
datetime g_lastBarsPushTime    = 0;
datetime g_lastCalPushTime     = 0;
bool     g_initialBarsPushed   = false;
string   g_lastBarsStatus      = "PENDING";

//+------------------------------------------------------------------+
int OnInit()
{
   if(!GlobalVariableTemp(ALPHARSIX_GV_OWNER))
      return INIT_FAILED;
   g_ownsControl = true;
   GlobalVariableTemp(ALPHARSIX_GV_COMMIT);
   GlobalVariableTemp(ALPHARSIX_GV_SYNC_START);
   GlobalVariableTemp(ALPHARSIX_GV_DEADLINE);
   GlobalVariableTemp(ALPHARSIX_GV_LOGIN);
   int sec = MathMax(1, MathMin(30, InpPollIntervalSec));
   if(!InvalidateControl() || !EventSetTimer(sec))
      return INIT_FAILED;
   SendHeartbeatNow();
   return(INIT_SUCCEEDED);
}

void OnDeinit(const int reason)
{
   EventKillTimer();
   if(g_ownsControl)
   {
      InvalidateControl();
      GlobalVariableDel(ALPHARSIX_GV_OWNER);
   }
   if(InpShowChartComment) Comment("");
}

void OnTimer()
{
   SendHeartbeatNow();
   MaybePushMarketData();
}

void OnTradeTransaction(const MqlTradeTransaction &trans,
                        const MqlTradeRequest &request,
                        const MqlTradeResult &result)
{
   if(trans.type == TRADE_TRANSACTION_DEAL_ADD ||
      trans.type == TRADE_TRANSACTION_POSITION ||
      trans.type == TRADE_TRANSACTION_ORDER_DELETE)
   {
      SendHeartbeatNow();
   }
}

//+------------------------------------------------------------------+
string EscapeJson(const string s)
{
   string out = s;
   StringReplace(out, "\\", "\\\\");
   StringReplace(out, "\"", "\\\"");
   StringReplace(out, "\r", " ");
   StringReplace(out, "\n", " ");
   return out;
}

long ServerTimeToUtcMs(const datetime serverTs)
{
   if(serverTs <= 0) return 0;
   long offsetSec = (long)(TimeCurrent() - TimeGMT());
   return ((long)serverTs - offsetSec) * 1000;
}

double CalcPositionPips(const string symbol, const ENUM_POSITION_TYPE ptype,
                        const double openPrice, const double curPrice)
{
   double point = SymbolInfoDouble(symbol, SYMBOL_POINT);
   int digits   = (int)SymbolInfoInteger(symbol, SYMBOL_DIGITS);
   if(point <= 0.0) return 0.0;
   double pipFactor = (digits == 3 || digits == 5 || digits == 2) ? 10.0 : 1.0;
   double diff = (ptype == POSITION_TYPE_BUY) ? (curPrice - openPrice) : (openPrice - curPrice);
   return diff / (point * pipFactor);
}

string BuildPositionsJson(double &outFloatSum)
{
   outFloatSum = 0.0;
   int total = PositionsTotal();
   string json = "[";
   bool first = true;

   for(int i = 0; i < total; i++)
   {
      ulong ticket = PositionGetTicket(i);
      if(ticket == 0 || !PositionSelectByTicket(ticket)) continue;

      string sym     = PositionGetString(POSITION_SYMBOL);
      long   magic   = PositionGetInteger(POSITION_MAGIC);
      ENUM_POSITION_TYPE ptype = (ENUM_POSITION_TYPE)PositionGetInteger(POSITION_TYPE);
      double vol     = PositionGetDouble(POSITION_VOLUME);
      double openPx  = PositionGetDouble(POSITION_PRICE_OPEN);
      double curPx   = PositionGetDouble(POSITION_PRICE_CURRENT);
      double sl      = PositionGetDouble(POSITION_SL);
      double tp      = PositionGetDouble(POSITION_TP);
      double profit  = PositionGetDouble(POSITION_PROFIT);
      double swap    = PositionGetDouble(POSITION_SWAP);
      datetime oTime = (datetime)PositionGetInteger(POSITION_TIME);
      string comment = PositionGetString(POSITION_COMMENT);
      int digits     = (int)SymbolInfoInteger(sym, SYMBOL_DIGITS);
      double pips    = CalcPositionPips(sym, ptype, openPx, curPx);

      outFloatSum += (profit + swap);

      if(!first) json += ",";
      first = false;
      json += StringFormat(
         "{\"ticket\":%I64u,\"magicNumber\":%I64d,\"symbol\":\"%s\",\"side\":\"%s\","
         "\"volume\":%.2f,\"openPrice\":%s,\"currentPrice\":%s,\"sl\":%s,\"tp\":%s,"
         "\"profit\":%.2f,\"swap\":%.2f,\"commission\":0.00,\"pips\":%.1f,"
         "\"openTimeUtcMs\":%I64d,\"comment\":\"%s\"}",
         ticket,
         magic,
         EscapeJson(sym),
         (ptype == POSITION_TYPE_BUY ? "BUY" : "SELL"),
         vol,
         DoubleToString(openPx, digits),
         DoubleToString(curPx, digits),
         DoubleToString(sl, digits),
         DoubleToString(tp, digits),
         profit,
         swap,
         pips,
         ServerTimeToUtcMs(oTime),
         EscapeJson(comment)
      );
   }
   json += "]";
   return json;
}

string BuildClosedDealsTodayJson(double &outRealizedSum, int &outTrades, int &outWins)
{
   outRealizedSum = 0.0;
   outTrades = 0;
   outWins = 0;

   MqlDateTime dt;
   TimeCurrent(dt);
   dt.hour = 0; dt.min = 0; dt.sec = 0;
   datetime dayStart = StructToTime(dt);

   string json = "[";
   bool first = true;
   if(HistorySelect(dayStart, TimeCurrent() + 60))
   {
      int total = HistoryDealsTotal();
      for(int i = 0; i < total; i++)
      {
         ulong dealTicket = HistoryDealGetTicket(i);
         if(dealTicket == 0) continue;
         long entry = HistoryDealGetInteger(dealTicket, DEAL_ENTRY);
         if(entry != DEAL_ENTRY_OUT && entry != DEAL_ENTRY_INOUT) continue;

         long dType = HistoryDealGetInteger(dealTicket, DEAL_TYPE);
         if(dType != DEAL_TYPE_BUY && dType != DEAL_TYPE_SELL) continue;

         ulong  posId   = HistoryDealGetInteger(dealTicket, DEAL_POSITION_ID);
         long   magic   = HistoryDealGetInteger(dealTicket, DEAL_MAGIC);
         string sym     = HistoryDealGetString(dealTicket, DEAL_SYMBOL);
         double vol     = HistoryDealGetDouble(dealTicket, DEAL_VOLUME);
         double closePx = HistoryDealGetDouble(dealTicket, DEAL_PRICE);
         double profit  = HistoryDealGetDouble(dealTicket, DEAL_PROFIT);
         double swap    = HistoryDealGetDouble(dealTicket, DEAL_SWAP);
         double comm    = HistoryDealGetDouble(dealTicket, DEAL_COMMISSION);
         datetime cTime = (datetime)HistoryDealGetInteger(dealTicket, DEAL_TIME);
         string comment = HistoryDealGetString(dealTicket, DEAL_COMMENT);
         int digits     = (int)SymbolInfoInteger(sym, SYMBOL_DIGITS);

         // Close deal type is opposite to original position side
         string posSide = (dType == DEAL_TYPE_SELL) ? "BUY" : "SELL";
         double net = profit + swap + comm;
         outRealizedSum += net;
         outTrades++;
         if(net > 0.0001) outWins++;

         if(!first) json += ",";
         first = false;
         json += StringFormat(
            "{\"dealTicket\":%I64u,\"positionId\":%I64u,\"magicNumber\":%I64d,\"symbol\":\"%s\","
            "\"side\":\"%s\",\"volume\":%.2f,\"openPrice\":0,\"closePrice\":%s,"
            "\"profit\":%.2f,\"swap\":%.2f,\"commission\":%.2f,"
            "\"closeTimeUtcMs\":%I64d,\"comment\":\"%s\"}",
            dealTicket,
            posId,
            magic,
            EscapeJson(sym),
            posSide,
            vol,
            DoubleToString(closePx, digits),
            profit,
            swap,
            comm,
            ServerTimeToUtcMs(cTime),
            EscapeJson(comment)
         );
      }
   }
   json += "]";
   return json;
}

string BuildReportedModesJson()
{
   string json = "{";
   bool first = true;
   int total = GlobalVariablesTotal();
   int prefixLen = StringLen(ALPHARSIX_GV_PREFIX);
   for(int i = 0; i < total; i++)
   {
      string name = GlobalVariableName(i);
      if(StringFind(name, ALPHARSIX_GV_PREFIX) != 0) continue;
      string magicStr = StringSubstr(name, prefixLen);
      if(StringLen(magicStr) == 0) continue;
      double actual;
      if(!GlobalVariableGet(name, actual) || (actual != 0 && actual != 1 && actual != 2)) return "";
      int code = (int)actual;
      if(!first) json += ",";
      first = false;
      json += "\"" + magicStr + "\":" + IntegerToString(code);
   }
   json += "}";
   return json;
}

bool ParseUnsigned(const string field, long &value)
{
   if(StringLen(field) == 0 || StringLen(field) > 19) return false;
   value = StringToInteger(field);
   return value >= 0 && IntegerToString(value) == field;
}

bool InvalidateControl()
{
   g_controlAck = 0;
   double commit;
   return GlobalVariableGet(ALPHARSIX_GV_COMMIT, commit)
       && GlobalVariableSet(ALPHARSIX_GV_COMMIT, -MathAbs(commit)) != 0;
}

bool ApplyServerResponse(const string response, const long login, const ulong requestStart, const long sentAck)
{
   string fields[];
   long controlId, cfgVer, ttl, globalCode, count;
   if(StringSplit(response, '|', fields) != 8
      || (fields[0] != "MR2" && fields[0] != "MR3") || fields[7] != "END"
      || !ParseUnsigned(fields[1], controlId) || controlId <= sentAck
      || !ParseUnsigned(fields[2], cfgVer) || cfgVer == 0
      || !ParseUnsigned(fields[3], ttl) || ttl < 4 || ttl > 120
      || !ParseUnsigned(fields[4], globalCode) || globalCode > ALPHARSIX_MODE_ON
      || !ParseUnsigned(fields[5], count) || (sentAck == 0 && globalCode == ALPHARSIX_MODE_ON))
      return false;

   bool isV3 = (fields[0] == "MR3");
   string pairs[];
   if(count == 0 ? fields[6] != "-" : StringSplit(fields[6], ';', pairs) != count)
      return false;
   string canonical = "";
   long magics[];
   long modes[];
   long riskBps[];
   long dirBiases[];
   if(count > 0 && (ArrayResize(magics, (int)count) != count || ArrayResize(modes, (int)count) != count
      || ArrayResize(riskBps, (int)count) != count || ArrayResize(dirBiases, (int)count) != count))
      return false;
   for(int i = 0; i < count; i++)
   {
      string pair[];
      if(StringSplit(pairs[i], '=', pair) != 2 || !ParseUnsigned(pair[0], magics[i]) || magics[i] == 0)
         return false;
      if(isV3)
      {
         string vals[];
         if(StringSplit(pair[1], ':', vals) != 3
            || !ParseUnsigned(vals[0], modes[i]) || modes[i] > globalCode
            || !ParseUnsigned(vals[1], riskBps[i]) || riskBps[i] > 150
            || !ParseUnsigned(vals[2], dirBiases[i]) || dirBiases[i] > ALPHARSIX_DIR_SHORT_ONLY)
            return false;
         if(modes[i] < ALPHARSIX_MODE_ON && riskBps[i] != 0) return false;
         if(pairs[i] != pair[0] + "=" + vals[0] + ":" + vals[1] + ":" + vals[2]) return false;
      }
      else
      {
         if(!ParseUnsigned(pair[1], modes[i]) || modes[i] > globalCode) return false;
         if(pairs[i] != pair[0] + "=" + pair[1]) return false;
         riskBps[i] = (modes[i] >= ALPHARSIX_MODE_ON) ? 100 : 0;
         dirBiases[i] = ALPHARSIX_DIR_BOTH;
      }
      for(int j = 0; j < i; j++)
      {
         if(magics[i] == magics[j]) return false;
      }
      if(i != 0) canonical += ";";
      canonical += pairs[i];
   }
   if(count > 0 && canonical != fields[6]) return false;
   if(response != fields[0] + "|" + fields[1] + "|" + fields[2] + "|" + fields[3] + "|"
                   + fields[4] + "|" + fields[5] + "|" + fields[6] + "|" + fields[7])
      return false;

   double commit;
   double deadline = (double)requestStart + 1000.0 * MathMin(ttl, MathMax(1, InpFailSafeSec));
   if(login <= 0 || login != AccountInfoInteger(ACCOUNT_LOGIN) || (double)GetTickCount64() >= deadline
      || (sentAck > 0 && !AlpharsixReadLease(commit))
      || !GlobalVariableGet(ALPHARSIX_GV_COMMIT, commit) || !InvalidateControl())
      return false;

   // Publish the generation last. Other EAs reject reads during the update.
   for(int i = GlobalVariablesTotal() - 1; i >= 0; i--)
   {
      string name = GlobalVariableName(i);
      if((StringFind(name, ALPHARSIX_GV_PREFIX) == 0
          || StringFind(name, ALPHARSIX_GV_RISK_PREFIX) == 0
          || StringFind(name, ALPHARSIX_GV_BIAS_PREFIX) == 0) && !GlobalVariableDel(name))
         return false;
   }
   for(int i = 0; i < count; i++)
   {
      string mKey = IntegerToString(magics[i]);
      if(GlobalVariableSet(ALPHARSIX_GV_PREFIX + mKey, (double)modes[i]) == 0
         || GlobalVariableSet(ALPHARSIX_GV_RISK_PREFIX + mKey, (double)riskBps[i] / 100.0) == 0
         || GlobalVariableSet(ALPHARSIX_GV_BIAS_PREFIX + mKey, (double)dirBiases[i]) == 0)
         return false;
   }
   if(GlobalVariableSet(ALPHARSIX_GV_GLOBAL_MODE, (double)globalCode) == 0
      || GlobalVariableSet(ALPHARSIX_GV_LOGIN, (double)login) == 0
      || GlobalVariableSet(ALPHARSIX_GV_SYNC_START, (double)requestStart) == 0
      || GlobalVariableSet(ALPHARSIX_GV_DEADLINE, deadline) == 0
      || (double)GetTickCount64() >= deadline
      || GlobalVariableSet(ALPHARSIX_GV_COMMIT, MathAbs(commit) + 1.0) == 0)
      return false;

   g_controlAck      = controlId;
   g_lastConfigVer   = cfgVer;
   g_lastGlobalMode  = AlpharsixModeLabel((int)globalCode);
   g_syncedCount     = (int)count;
   g_lastSuccessTime = TimeLocal();
   g_lastErrorText   = "";
   return true;
}

void SendHeartbeatNow()
{
   if(g_sending) return;
   g_sending = true;

   long   login    = AccountInfoInteger(ACCOUNT_LOGIN);
   long   modeEnum = AccountInfoInteger(ACCOUNT_TRADE_MODE);
   string accMode  = (modeEnum == ACCOUNT_TRADE_MODE_REAL) ? "LIVE" : "DEMO";
   string accId    = (StringLen(InpAccountIdOverride) > 0)
                     ? InpAccountIdOverride
                     : (accMode + "_" + IntegerToString(login));
   string server   = AccountInfoString(ACCOUNT_SERVER);
   string broker   = AccountInfoString(ACCOUNT_COMPANY);
   string currency = AccountInfoString(ACCOUNT_CURRENCY);

   double balance    = AccountInfoDouble(ACCOUNT_BALANCE);
   double equity     = AccountInfoDouble(ACCOUNT_EQUITY);
   double margin     = AccountInfoDouble(ACCOUNT_MARGIN);
   double freeMargin = AccountInfoDouble(ACCOUNT_MARGIN_FREE);
   double marginLvl  = AccountInfoDouble(ACCOUNT_MARGIN_LEVEL);
   bool   allowed    = (bool)AccountInfoInteger(ACCOUNT_TRADE_ALLOWED) && (bool)TerminalInfoInteger(TERMINAL_TRADE_ALLOWED);

   double floatSum = 0.0;
   string posJson = BuildPositionsJson(floatSum);
   double realizedSum = 0.0;
   int todayTrades = 0, todayWins = 0;
   string dealsJson = BuildClosedDealsTodayJson(realizedSum, todayTrades, todayWins);
   double commit, reportedGlobal = ALPHARSIX_MODE_PAUSE_NEW;
   long sentAck = AlpharsixReadLease(commit) && GlobalVariableGet(ALPHARSIX_GV_GLOBAL_MODE, reportedGlobal)
                  ? g_controlAck : 0;
   string reportedJson = sentAck > 0 ? BuildReportedModesJson() : "{}";
   if(reportedJson == "" || (reportedGlobal != 0 && reportedGlobal != 1 && reportedGlobal != 2))
   {
      InvalidateControl();
      sentAck = 0;
      reportedJson = "{}";
   }
   int globalRep = sentAck > 0 ? (int)reportedGlobal : ALPHARSIX_MODE_PAUSE_NEW;

   string body = StringFormat(
      "{\"accountId\":\"%s\",\"login\":%I64d,\"server\":\"%s\",\"broker\":\"%s\","
      "\"accountMode\":\"%s\",\"currency\":\"%s\",\"balance\":%.2f,\"equity\":%.2f,"
      "\"margin\":%.2f,\"freeMargin\":%.2f,\"marginLevel\":%.2f,\"floatingPnl\":%.2f,"
      "\"todayRealizedPnl\":%.2f,\"todayTrades\":%d,\"todayWinCount\":%d,"
      "\"tradeAllowed\":%s,\"bridgeVersion\":\"MQL5-1.30\","
      "\"controlAck\":%I64d,\"reportedGlobalMode\":%d,\"reportedModes\":%s,"
      "\"positions\":%s,\"closedDealsToday\":%s}",
      EscapeJson(accId), login, EscapeJson(server), EscapeJson(broker),
      accMode, EscapeJson(currency), balance, equity,
      margin, freeMargin, marginLvl, floatSum,
      realizedSum, todayTrades, todayWins,
      (allowed ? "true" : "false"),
      sentAck, globalRep, reportedJson,
      posJson, dealsJson
   );

   uchar postData[];
   int bodyLen = StringToCharArray(body, postData, 0, WHOLE_ARRAY, CP_UTF8);
   if(bodyLen > 0 && postData[bodyLen - 1] == 0)
      ArrayResize(postData, bodyLen - 1);

   string headers = "Content-Type: application/json\r\nX-MT5-Control-Protocol: 3\r\n";
   if(StringLen(InpBridgeToken) > 0)
      headers += "X-MT5-Bridge-Token: " + InpBridgeToken + "\r\n";

   uchar result[];
   string respHeaders = "";
   ResetLastError();
   ulong requestStart = GetTickCount64();
   int code = WebRequest("POST", InpHeartbeatUrl, headers, InpHttpTimeoutMs, postData, result, respHeaders);

   if(code == 200)
   {
      string respText = CharArrayToString(result, 0, ArraySize(result), CP_UTF8);
      if(StringLen(respText) != ArraySize(result) || server != AccountInfoString(ACCOUNT_SERVER)
         || !ApplyServerResponse(respText, login, requestStart, sentAck))
      {
         InvalidateControl();
         g_lastErrorText = "无效或过期的开关响应";
      }
   }
   else
   {
      int err = GetLastError();
      g_lastErrorText = StringFormat("HTTP %d (err=%d) - 请确认 MT5 已将 %s 加入允许 WebRequest 列表",
                                     code, err, "http://127.0.0.1:8088");
      InvalidateControl();
   }

   if(InpShowChartComment)
   {
      string statusLine = (StringLen(g_lastErrorText) == 0)
         ? StringFormat("ONLINE | 全局=%s | 策略=%d | Ver=%I64d | 同步=%s",
                        g_lastGlobalMode, g_syncedCount, g_lastConfigVer, TimeToString(g_lastSuccessTime, TIME_SECONDS))
         : ("ERROR: " + g_lastErrorText);
      Comment("Alpharsix Control MT5 Bridge\n",
              "Account: ", accId, " (", accMode, ")\n",
              "Status : ", statusLine, "\n",
              "Market : ", g_lastBarsStatus, "\n",
              "Positions: ", PositionsTotal(), " | Float: ", DoubleToString(floatSum, 2), " ", currency);
   }

   g_sending = false;
}

//+------------------------------------------------------------------+
//| 只读 K 线 (M1/H1/D1) 与 MT5 原生财经日历兜底推送                   |
//+------------------------------------------------------------------+
string ResolveBrokerSymbol(const string canonical)
{
   string target = canonical;
   StringTrimLeft(target);
   StringTrimRight(target);
   if(StringLen(target) == 0) return "";
   if(SymbolSelect(target, true)) return target;

   string upperTarget = target;
   StringToUpper(upperTarget);
   int total = SymbolsTotal(false);
   for(int i = 0; i < total; i++)
   {
      string name = SymbolName(i, false);
      string upperName = name;
      StringToUpper(upperName);
      if(StringFind(upperName, upperTarget) == 0 && StringLen(upperName) <= StringLen(upperTarget) + 5)
      {
         if(SymbolSelect(name, true)) return name;
      }
   }
   return "";
}

string BuildRatesArrayJson(const string brokerSym, const ENUM_TIMEFRAMES tf, const int count, const int digits, const long offsetSec)
{
   MqlRates rates[];
   ArraySetAsSeries(rates, false);
   int copied = CopyRates(brokerSym, tf, 0, count, rates);
   if(copied <= 0) return "[]";

   string json = "[";
   bool first = true;
   for(int i = 0; i < copied; i++)
   {
      long openUtcSec = (long)rates[i].time - offsetSec;
      if(openUtcSec <= 0 || rates[i].close <= 0.0) continue;
      if(!first) json += ",";
      first = false;
      json += StringFormat("[%I64d,%s,%s,%s,%s,%I64d]",
         openUtcSec,
         DoubleToString(rates[i].open, digits),
         DoubleToString(rates[i].high, digits),
         DoubleToString(rates[i].low, digits),
         DoubleToString(rates[i].close, digits),
         rates[i].tick_volume);
   }
   json += "]";
   return json;
}

string BuildMt5CalendarJson(const long offsetSec)
{
   if(!InpPushMt5Calendar) return "[]";
   datetime nowSrv = TimeCurrent();
   datetime fromSrv = nowSrv - 86400;
   datetime toSrv   = nowSrv + 14 * 86400;

   MqlCalendarValue values[];
   int total = CalendarValueHistory(values, fromSrv, toSrv);
   if(total <= 0) return "[]";

   string json = "[";
   bool first = true;
   int emitted = 0;
   for(int i = 0; i < total && emitted < 250; i++)
   {
      MqlCalendarEvent ev;
      if(!CalendarEventById(values[i].event_id, ev)) continue;
      if(ev.importance < CALENDAR_IMPORTANCE_MODERATE) continue;

      MqlCalendarCountry country;
      string ccy = "USD";
      string ccode = "US";
      if(CalendarCountryById(ev.country_id, country))
      {
         if(StringLen(country.currency) > 0) ccy = country.currency;
         if(StringLen(country.code) > 0) ccode = country.code;
      }
      string impStr = (ev.importance >= CALENDAR_IMPORTANCE_HIGH) ? "HIGH" : "MEDIUM";
      long utcMs = ((long)values[i].time - offsetSec) * 1000;
      string actStr  = (values[i].actual_value   != LONG_MIN) ? DoubleToString(values[i].GetActualValue(), 2) : "";
      string fcstStr = (values[i].forecast_value != LONG_MIN) ? DoubleToString(values[i].GetForecastValue(), 2) : "";
      string prevStr = (values[i].prev_value     != LONG_MIN) ? DoubleToString(values[i].GetPreviousValue(), 2) : "";

      if(!first) json += ",";
      first = false;
      emitted++;
      json += StringFormat(
         "{\"eventId\":\"MT5_%I64u\",\"eventUtcMs\":%I64d,\"currency\":\"%s\",\"country\":\"%s\","
         "\"importance\":\"%s\",\"title\":\"%s\",\"actual\":\"%s\",\"forecast\":\"%s\",\"previous\":\"%s\"}",
         values[i].id, utcMs, EscapeJson(ccy), EscapeJson(ccode), impStr,
         EscapeJson(ev.name), EscapeJson(actStr), EscapeJson(fcstStr), EscapeJson(prevStr));
   }
   json += "]";
   return json;
}

void MaybePushMarketData()
{
   if(!InpPushMarketBars || g_sending) return;
   datetime now = TimeCurrent();
   int interval = MathMax(15, MathMin(300, InpPushBarsIntervalSec));
   if(g_initialBarsPushed && (now - g_lastBarsPushTime) < interval) return;

   g_sending = true;
   long offsetSec = (long)(TimeCurrent() - TimeGMT());
   int m1Count = g_initialBarsPushed ? 15 : 780;
   int h1Count = g_initialBarsPushed ? 4  : 240;
   int d1Count = g_initialBarsPushed ? 2  : 60;

   string syms[];
   int n = StringSplit(InpMarketSymbols, ',', syms);
   string symbolsJson = "[";
   bool firstSym = true;
   int pushedSyms = 0;

   for(int i = 0; i < n; i++)
   {
      string canonical = syms[i];
      StringTrimLeft(canonical);
      StringTrimRight(canonical);
      StringToUpper(canonical);
      if(StringLen(canonical) == 0) continue;

      string brokerSym = ResolveBrokerSymbol(canonical);
      if(StringLen(brokerSym) == 0) continue;

      int digits = (int)SymbolInfoInteger(brokerSym, SYMBOL_DIGITS);
      double bid = SymbolInfoDouble(brokerSym, SYMBOL_BID);
      double ask = SymbolInfoDouble(brokerSym, SYMBOL_ASK);
      double sp  = (ask > bid && bid > 0.0) ? (ask - bid) : 0.0;

      string m1Json = BuildRatesArrayJson(brokerSym, PERIOD_M1, m1Count, digits, offsetSec);
      string h1Json = BuildRatesArrayJson(brokerSym, PERIOD_H1, h1Count, digits, offsetSec);
      string d1Json = BuildRatesArrayJson(brokerSym, PERIOD_D1, d1Count, digits, offsetSec);

      if(!firstSym) symbolsJson += ",";
      firstSym = false;
      pushedSyms++;
      symbolsJson += StringFormat(
         "{\"symbol\":\"%s\",\"brokerSymbol\":\"%s\",\"bid\":%s,\"ask\":%s,\"spreadPrice\":%s,"
         "\"m1\":%s,\"h1\":%s,\"d1\":%s}",
         EscapeJson(canonical), EscapeJson(brokerSym),
         DoubleToString(bid, digits), DoubleToString(ask, digits), DoubleToString(sp, digits),
         m1Json, h1Json, d1Json);
   }
   symbolsJson += "]";

   bool includeCal = InpPushMt5Calendar && (!g_initialBarsPushed || (now - g_lastCalPushTime) >= 1800);
   string calJson = includeCal ? BuildMt5CalendarJson(offsetSec) : "[]";

   long login = AccountInfoInteger(ACCOUNT_LOGIN);
   string accMode = (AccountInfoInteger(ACCOUNT_TRADE_MODE) == ACCOUNT_TRADE_MODE_REAL) ? "LIVE" : "DEMO";
   string accId = (StringLen(InpAccountIdOverride) > 0) ? InpAccountIdOverride : (accMode + "_" + IntegerToString(login));
   string server = AccountInfoString(ACCOUNT_SERVER);

   string body = StringFormat(
      "{\"accountId\":\"%s\",\"server\":\"%s\",\"symbols\":%s,\"calendarEvents\":%s}",
      EscapeJson(accId), EscapeJson(server), symbolsJson, calJson);

   uchar postData[];
   int bodyLen = StringToCharArray(body, postData, 0, WHOLE_ARRAY, CP_UTF8);
   if(bodyLen > 0 && postData[bodyLen - 1] == 0) ArrayResize(postData, bodyLen - 1);

   string headers = "Content-Type: application/json\r\n";
   if(StringLen(InpBridgeToken) > 0) headers += "X-MT5-Bridge-Token: " + InpBridgeToken + "\r\n";

   uchar result[];
   string respHeaders = "";
   ResetLastError();
   int code = WebRequest("POST", InpMarketIngestUrl, headers, MathMax(3000, InpHttpTimeoutMs), postData, result, respHeaders);
   if(code == 200)
   {
      g_lastBarsPushTime = now;
      g_initialBarsPushed = true;
      if(includeCal) g_lastCalPushTime = now;
      g_lastBarsStatus = StringFormat("PUSHED %d syms @ %s", pushedSyms, TimeToString(now, TIME_SECONDS));
   }
   else
   {
      g_lastBarsStatus = StringFormat("PUSH ERR HTTP %d (err=%d)", code, GetLastError());
   }
   g_sending = false;
}
//+------------------------------------------------------------------+
