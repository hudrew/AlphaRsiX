#property strict
#property script_show_inputs

// History export only. All four input times use the terminal API's verified clock.
input string RunId = "";
input datetime TrainStart = 0;
input datetime TrainEnd = 0;
input datetime DealsStart = 0;
input datetime DealsEnd = 0;
input int ChunkMinutes = 60;
input int ThrottleSleepMs = 150;
input bool FlushEachChunk = true;

const string BROKER_SERVER = "Bybit-Live-2";
const string BROKER_SYMBOL = "XAUUSD.s";

bool SameSource(const long login)
{
   return TerminalInfoInteger(TERMINAL_CONNECTED) && AccountInfoInteger(ACCOUNT_LOGIN) == login
       && AccountInfoString(ACCOUNT_SERVER) == BROKER_SERVER;
}

bool ValidRunId(const string id)
{
   int n = StringLen(id);
   if(n < 1 || n > 64) return false;
   for(int i = 0; i < n; i++)
   {
      ushort c = StringGetCharacter(id, i);
      if(!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
           || c == '-' || c == '_')) return false;
   }
   return true;
}

bool WriteTick(const int file, const MqlTick &tick)
{
   string date = TimeToString(tick.time, TIME_DATE);
   string time = TimeToString(tick.time, TIME_SECONDS) + StringFormat(".%03d", (int)(tick.time_msc % 1000));
   return FileWrite(file, date, time, DoubleToString(tick.bid, 16), DoubleToString(tick.ask, 16),
                    DoubleToString(tick.last, 16), tick.volume, tick.flags, tick.time_msc,
                    DoubleToString(tick.volume_real, 16)) > 0;
}

bool ExportTicks(const int file, const long login, long &rows, long &empty_chunks)
{
   if(FileWrite(file, "<DATE>", "<TIME>", "<BID>", "<ASK>", "<LAST>", "<VOLUME>",
                "<FLAGS>", "time_msc", "volume_real") == 0) return false;
   ulong end = (ulong)TrainEnd * 1000;
   ulong chunk_ms = (ulong)ChunkMinutes * 60000;
   long previous = 0;
   MqlTick ticks[];
   for(ulong start = (ulong)TrainStart * 1000; start < end && !IsStopped();)
   {
      if(!SameSource(login)) return false;
      ulong next = start + chunk_ms;
      if(next > end) next = end;
      ResetLastError();
      int count = CopyTicksRange(BROKER_SYMBOL, ticks, COPY_TICKS_ALL, start, next - 1);
      int error = GetLastError();
      if(count < 0 || error != 0 || !SameSource(login))
      {
         Print("TRAIN quote history incomplete. Window start ", start, ", MT5 error ", error);
         return false;
      }
      if(count == 0) empty_chunks++;
      for(int i = 0; i < count; i++)
      {
         long ms = ticks[i].time_msc;
         if(IsStopped() || ms < (long)start || ms >= (long)next || ms < previous
            || (long)ticks[i].time != ms / 1000 || !WriteTick(file, ticks[i])) return false;
         previous = ms;
         rows++;
      }
      if(FlushEachChunk)
      {
         ResetLastError();
         FileFlush(file);
         if(GetLastError() != 0) return false;
      }
      if(ThrottleSleepMs > 0 && !IsStopped()) Sleep(ThrottleSleepMs);
      start = next;
   }
   return !IsStopped() && rows > 0;
}

bool WriteDeal(const int file, const ulong ticket, const string side, const long time_ms)
{
   ulong order = (ulong)HistoryDealGetInteger(ticket, DEAL_ORDER);
   long setup_ms = HistoryOrderGetInteger(order, ORDER_TIME_SETUP_MSC);
   // Retain the broker's order reference for review. It is not an independently recorded request price.
   string order_price = "";
   if(setup_ms >= (long)DealsStart * 1000 && setup_ms <= time_ms
      && HistoryOrderGetString(order, ORDER_SYMBOL) == BROKER_SYMBOL)
   {
      double price = HistoryOrderGetDouble(order, ORDER_PRICE_OPEN);
      if(MathIsValidNumber(price) && price > 0) order_price = DoubleToString(price, 16);
   }
   return FileWrite(file, ticket, order, time_ms, BROKER_SYMBOL, side,
                    HistoryDealGetInteger(ticket, DEAL_ENTRY), HistoryDealGetDouble(ticket, DEAL_VOLUME),
                    DoubleToString(HistoryDealGetDouble(ticket, DEAL_PRICE), 16), order_price,
                    HistoryDealGetDouble(ticket, DEAL_PROFIT), HistoryDealGetDouble(ticket, DEAL_SWAP),
                    HistoryDealGetDouble(ticket, DEAL_COMMISSION), HistoryDealGetDouble(ticket, DEAL_FEE)) > 0;
}

bool ExportDeals(const int file, const long login, long &rows)
{
   if(!SameSource(login) || !HistorySelect(DealsStart, DealsEnd - 1) || !SameSource(login))
   {
      Print("MT5 could not select the calibration history. Error ", GetLastError());
      return false;
   }
   if(FileWrite(file, "deal_ticket", "order_ticket", "server_time_msc", "symbol", "side", "entry_kind",
                "volume", "fill_price", "mt5_order_price_open", "profit", "swap", "commission", "fee") == 0)
      return false;
   int total = HistoryDealsTotal();
   for(int i = 0; i < total && !IsStopped(); i++)
   {
      ulong ticket = HistoryDealGetTicket(i);
      if(ticket == 0) return false;
      if(HistoryDealGetString(ticket, DEAL_SYMBOL) != BROKER_SYMBOL) continue;
      long type = HistoryDealGetInteger(ticket, DEAL_TYPE);
      if(type != DEAL_TYPE_BUY && type != DEAL_TYPE_SELL) continue;
      long ms = HistoryDealGetInteger(ticket, DEAL_TIME_MSC);
      if(ms < (long)DealsStart * 1000 || ms >= (long)DealsEnd * 1000) return false;
      if(!WriteDeal(file, ticket, type == DEAL_TYPE_BUY ? "BUY" : "SELL", ms)) return false;
      rows++;
   }
   return !IsStopped() && SameSource(login);
}

bool WriteManifest(const int file, const long ticks, const long deals, const long empty_chunks)
{
   return FileWrite(file, "schema", "MT5_TRAIN_READONLY_EXPORT_V1") > 0
       && FileWrite(file, "server", BROKER_SERVER) > 0
       && FileWrite(file, "symbol", BROKER_SYMBOL) > 0
       && FileWrite(file, "train_start_server", (long)TrainStart) > 0
       && FileWrite(file, "train_end_server", (long)TrainEnd) > 0
       && FileWrite(file, "deals_start_server", (long)DealsStart) > 0
       && FileWrite(file, "deals_end_server", (long)DealsEnd) > 0
       && FileWrite(file, "tick_rows", ticks) > 0
       && FileWrite(file, "deal_rows", deals) > 0
       && (ChunkMinutes != 60 || FileWrite(file, "empty_tick_hours", empty_chunks) > 0)
       && FileWrite(file, "empty_tick_chunks", empty_chunks) > 0
       && FileWrite(file, "chunk_minutes", ChunkMinutes) > 0
       && FileWrite(file, "throttle_sleep_ms", ThrottleSleepMs) > 0
       && FileWrite(file, "flush_each_chunk", FlushEachChunk ? 1 : 0) > 0
       && FileWrite(file, "digits", SymbolInfoInteger(BROKER_SYMBOL, SYMBOL_DIGITS)) > 0
       && FileWrite(file, "point", SymbolInfoDouble(BROKER_SYMBOL, SYMBOL_POINT)) > 0
       && FileWrite(file, "trade_tick_size", SymbolInfoDouble(BROKER_SYMBOL, SYMBOL_TRADE_TICK_SIZE)) > 0
       && FileWrite(file, "contract_size", SymbolInfoDouble(BROKER_SYMBOL, SYMBOL_TRADE_CONTRACT_SIZE)) > 0
       && FileWrite(file, "volume_min", SymbolInfoDouble(BROKER_SYMBOL, SYMBOL_VOLUME_MIN)) > 0
       && FileWrite(file, "volume_step", SymbolInfoDouble(BROKER_SYMBOL, SYMBOL_VOLUME_STEP)) > 0
       && FileWrite(file, "deal_account_currency", AccountInfoString(ACCOUNT_CURRENCY)) > 0
       && FileWrite(file, "profit_currency", SymbolInfoString(BROKER_SYMBOL, SYMBOL_CURRENCY_PROFIT)) > 0;
}

void OnStart()
{
   long login = AccountInfoInteger(ACCOUNT_LOGIN);
   if(MQLInfoInteger(MQL_TESTER) || login <= 0 || !SameSource(login)
      || !SymbolInfoInteger(BROKER_SYMBOL, SYMBOL_SELECT))
   {
      Print("Use a connected Bybit-Live-2 terminal with XAUUSD.s already selected in Market Watch.");
      return;
   }
   if(!ValidRunId(RunId) || DealsStart <= 0 || DealsStart >= DealsEnd || DealsEnd > TrainStart
      || TrainStart >= TrainEnd || TrainEnd > TimeCurrent())
   {
      Print("Provide a new RunId and explicit historical windows in the verified terminal API clock.");
      return;
   }
   if(ChunkMinutes < 5 || ChunkMinutes > 240 || ThrottleSleepMs < 0 || ThrottleSleepMs > 5000)
   {
      Print("ChunkMinutes must be 5..240 and ThrottleSleepMs must be 0..5000.");
      return;
   }
   string root = "AlphaRsiXTrain\\" + RunId + "\\";
   if(FileIsExist(root + "ticks.csv") || FileIsExist(root + "deals-server.csv")
      || FileIsExist(root + "export.tsv") || FileIsExist(root + "export.partial.tsv"))
   {
      Print("RunId already used, including any incomplete export. Choose a new RunId.");
      return;
   }

   long tick_rows = 0, deal_rows = 0, empty_chunks = 0;
   int ticks = FileOpen(root + "ticks.csv", FILE_WRITE | FILE_CSV | FILE_ANSI, '\t', CP_UTF8);
   if(ticks == INVALID_HANDLE) return;
   bool quotes_ok = ExportTicks(ticks, login, tick_rows, empty_chunks);
   FileClose(ticks);
   if(!quotes_ok) return;

   int deals = FileOpen(root + "deals-server.csv", FILE_WRITE | FILE_CSV | FILE_ANSI, ',', CP_UTF8);
   if(deals == INVALID_HANDLE) return;
   bool deals_ok = ExportDeals(deals, login, deal_rows);
   FileClose(deals);
   if(!deals_ok) return;

   int manifest = FileOpen(root + "export.partial.tsv", FILE_WRITE | FILE_CSV | FILE_ANSI, '\t', CP_UTF8);
   if(manifest == INVALID_HANDLE) return;
   bool complete = WriteManifest(manifest, tick_rows, deal_rows, empty_chunks);
   FileClose(manifest);
   if(complete && !IsStopped() && SameSource(login)
      && FileMove(root + "export.partial.tsv", 0, root + "export.tsv", 0))
      Print("TRAIN export complete under MQL5\\Files\\", root, " ticks=", tick_rows, " deals=", deal_rows);
}
