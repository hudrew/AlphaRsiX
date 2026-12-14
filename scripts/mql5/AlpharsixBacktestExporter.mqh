//+------------------------------------------------------------------+
//|                                       AlpharsixBacktestExporter.mqh |
//|     Optional 2-line MQL5 hook to auto-export Strategy Tester     |
//|     metrics & deals to MQL5/Files/alpharsix_bt_outbox/ for instant  |
//|     auto-archiving into market-alpharsix-web. Zero DLL required.    |
//+------------------------------------------------------------------+
#ifndef __ALPHARSIX_BACKTEST_EXPORTER_MQH__
#define __ALPHARSIX_BACKTEST_EXPORTER_MQH__

string AlpharsixJsonEscape(string s)
{
   StringReplace(s, "\\", "\\\\");
   StringReplace(s, "\"", "\\\"");
   StringReplace(s, "\r", " ");
   StringReplace(s, "\n", " ");
   return s;
}

void AlpharsixExportBacktestResult(string eaDisplayName = "")
{
   if(!MQLInfoInteger(MQL_TESTER))
      return;

   string eaName = (StringLen(eaDisplayName) > 0) ? eaDisplayName : MQLInfoString(MQL_PROGRAM_NAME);
   string sym = _Symbol;
   string tf  = EnumToString(_Period);
   StringReplace(tf, "PERIOD_", "");

   FolderCreate("alpharsix_bt_outbox");
   string fname = StringFormat("alpharsix_bt_outbox\\bt_%s_%s_%s_%I64d.json",
                               eaName, sym, tf, (long)TimeLocal());
   int fh = FileOpen(fname, FILE_WRITE | FILE_TXT | FILE_ANSI, 0, CP_UTF8);
   if(fh == INVALID_HANDLE)
      return;

   double dep      = TesterStatistics(STAT_INITIAL_DEPOSIT);
   double netP     = TesterStatistics(STAT_PROFIT);
   double grossP   = TesterStatistics(STAT_GROSS_PROFIT);
   double grossL   = TesterStatistics(STAT_GROSS_LOSS);
   double pf       = TesterStatistics(STAT_PROFIT_FACTOR);
   double ep       = TesterStatistics(STAT_EXPECTED_PAYOFF);
   double rf       = TesterStatistics(STAT_RECOVERY_FACTOR);
   double sharpe   = TesterStatistics(STAT_SHARPE_RATIO);
   double balDd    = TesterStatistics(STAT_BALANCE_DD);
   double balDdPct = TesterStatistics(STAT_BALANCE_DDREL_PERCENT);
   double eqDd     = TesterStatistics(STAT_EQUITY_DD);
   double eqDdPct  = TesterStatistics(STAT_EQUITY_DDREL_PERCENT);
   int    trades   = (int)TesterStatistics(STAT_TRADES);
   int    wins     = (int)TesterStatistics(STAT_PROFIT_TRADES);

   FileWriteString(fh, "{\n");
   FileWriteString(fh, StringFormat("  \"eaName\": \"%s\",\n", AlpharsixJsonEscape(eaName)));
   FileWriteString(fh, StringFormat("  \"symbol\": \"%s\",\n", AlpharsixJsonEscape(sym)));
   FileWriteString(fh, StringFormat("  \"timeframe\": \"%s\",\n", AlpharsixJsonEscape(tf)));
   FileWriteString(fh, StringFormat("  \"currency\": \"%s\",\n", AlpharsixJsonEscape(AccountInfoString(ACCOUNT_CURRENCY))));
   FileWriteString(fh, "  \"metrics\": {\n");
   FileWriteString(fh, StringFormat("    \"initialDeposit\": %.2f,\n", dep));
   FileWriteString(fh, StringFormat("    \"netProfit\": %.2f,\n", netP));
   FileWriteString(fh, StringFormat("    \"grossProfit\": %.2f,\n", grossP));
   FileWriteString(fh, StringFormat("    \"grossLoss\": %.2f,\n", grossL));
   FileWriteString(fh, StringFormat("    \"profitFactor\": %.4f,\n", pf));
   FileWriteString(fh, StringFormat("    \"expectedPayoff\": %.4f,\n", ep));
   FileWriteString(fh, StringFormat("    \"recoveryFactor\": %.4f,\n", rf));
   FileWriteString(fh, StringFormat("    \"sharpeRatio\": %.4f,\n", sharpe));
   FileWriteString(fh, StringFormat("    \"maxBalanceDrawdown\": %.2f,\n", balDd));
   FileWriteString(fh, StringFormat("    \"maxBalanceDrawdownPct\": %.2f,\n", balDdPct));
   FileWriteString(fh, StringFormat("    \"maxEquityDrawdown\": %.2f,\n", eqDd));
   FileWriteString(fh, StringFormat("    \"maxEquityDrawdownPct\": %.2f,\n", eqDdPct));
   FileWriteString(fh, StringFormat("    \"totalTrades\": %d,\n", trades));
   FileWriteString(fh, StringFormat("    \"winningTrades\": %d\n", wins));
   FileWriteString(fh, "  },\n");
   FileWriteString(fh, "  \"trades\": [\n");

   HistorySelect(0, TimeCurrent() + 86400);
   int totalDeals = HistoryDealsTotal();
   bool first = true;
   double runningBal = dep;
   for(int i = 0; i < totalDeals; i++)
   {
      ulong ticket = HistoryDealGetTicket(i);
      if(ticket == 0) continue;
      long entry = HistoryDealGetInteger(ticket, DEAL_ENTRY);
      long dtype = HistoryDealGetInteger(ticket, DEAL_TYPE);
      if(entry != DEAL_ENTRY_OUT && entry != DEAL_ENTRY_OUT_BY) continue;
      if(dtype != DEAL_TYPE_BUY && dtype != DEAL_TYPE_SELL) continue;

      string side = (dtype == DEAL_TYPE_SELL) ? "BUY" : "SELL"; // closing SELL means original BUY
      double vol  = HistoryDealGetDouble(ticket, DEAL_VOLUME);
      double px   = HistoryDealGetDouble(ticket, DEAL_PRICE);
      double comm = HistoryDealGetDouble(ticket, DEAL_COMMISSION);
      double swap = HistoryDealGetDouble(ticket, DEAL_SWAP);
      double prof = HistoryDealGetDouble(ticket, DEAL_PROFIT);
      double net  = prof + comm + swap;
      runningBal += net;
      long closeMs = (long)HistoryDealGetInteger(ticket, DEAL_TIME_MSC);
      string cmt = AlpharsixJsonEscape(HistoryDealGetString(ticket, DEAL_COMMENT));

      if(!first) FileWriteString(fh, ",\n");
      first = false;
      FileWriteString(fh, StringFormat(
         "    {\"ticket\":%I64u,\"symbol\":\"%s\",\"side\":\"%s\",\"volume\":%.2f,\"openTimeUtcMs\":%I64d,\"closeTimeUtcMs\":%I64d,\"openPrice\":%.5f,\"closePrice\":%.5f,\"commission\":%.2f,\"swap\":%.2f,\"profit\":%.2f,\"netProfit\":%.2f,\"balanceAfter\":%.2f,\"comment\":\"%s\"}",
         ticket, AlpharsixJsonEscape(HistoryDealGetString(ticket, DEAL_SYMBOL)), side, vol,
         closeMs, closeMs, px, px, comm, swap, prof, net, runningBal, cmt));
   }

   FileWriteString(fh, "\n  ]\n}\n");
   FileClose(fh);
}

#endif
