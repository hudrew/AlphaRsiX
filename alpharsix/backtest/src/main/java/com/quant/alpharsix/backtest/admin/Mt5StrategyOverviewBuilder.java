package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.modeToCode;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.normalizeSymbol;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.round1;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.round2;

/**
 * Pure read-only overview, account summary, symbol badge, and MQL5 snippet builder extracted from
 * {@link Mt5StrategyControlService} (Architecture Refactoring Plan P2-1).
 */
final class Mt5StrategyOverviewBuilder {

    private Mt5StrategyOverviewBuilder() {}

    static Map<String, Object> buildOverviewLocked(
            long nowMs,
            String requestedAccountId,
            Mt5StrategyControlService.Mt5StrategiesConfig config,
            long configVersion,
            boolean tokenRequired,
            boolean marketDataStale,
            long marketDataAgeSec,
            String marketDataStaleReason,
            Map<String, Mt5StrategyControlService.AccountRuntimeState> accounts,
            Map<String, Boolean> dailyLossTriggeredByAccount,
            Map<String, MultiTimeframeSnapshot> latestSnapshotsBySymbol,
            Map<String, List<Mt5StrategyControlService.EquityPoint>> equityCurvesByAccount,
            Deque<Mt5StrategyControlService.AuditEntry> auditLog,
            BiFunction<Mt5StrategyControlService.StrategyConfig, Mt5StrategyControlService.AccountRuntimeState, Mt5StrategyControlService.EffectiveResolution> effectiveResolver) {
        List<Map<String, Object>> accountSummaries = new ArrayList<>();
        List<Mt5StrategyControlService.AccountRuntimeState> sortedAccounts = new ArrayList<>(accounts.values());
        sortedAccounts.sort(Comparator.comparing(a -> a.accountId));

        Mt5StrategyControlService.AccountRuntimeState activeAcc = null;
        for (Mt5StrategyControlService.AccountRuntimeState a : sortedAccounts) {
            Map<String, Object> sum = buildAccountSummary(a, nowMs, dailyLossTriggeredByAccount);
            accountSummaries.add(sum);
            if (requestedAccountId != null && !requestedAccountId.isBlank()
                    && requestedAccountId.equalsIgnoreCase(a.accountId)) {
                activeAcc = a;
            }
        }
        if (activeAcc == null && !sortedAccounts.isEmpty()) {
            activeAcc = sortedAccounts.stream().filter(a -> a.online).findFirst().orElse(sortedAccounts.get(0));
        }

        Map<Long, Mt5StrategyControlService.StrategyConfig> magicToStrategy = new HashMap<>();
        for (Mt5StrategyControlService.StrategyConfig st : config.getStrategies()) {
            magicToStrategy.put(st.getMagicNumber(), st);
        }

        Map<Long, List<Mt5StrategyControlService.PositionSnapshot>> posByMagic = new HashMap<>();
        Map<Long, List<Mt5StrategyControlService.ClosedDealSnapshot>> dealsByMagic = new HashMap<>();
        if (activeAcc != null) {
            for (Mt5StrategyControlService.PositionSnapshot p : activeAcc.positions) {
                posByMagic.computeIfAbsent(p.getMagicNumber(), k -> new ArrayList<>()).add(p);
            }
            for (Mt5StrategyControlService.ClosedDealSnapshot d : activeAcc.closedDealsToday) {
                dealsByMagic.computeIfAbsent(d.getMagicNumber(), k -> new ArrayList<>()).add(d);
            }
        }

        List<Map<String, Object>> strategyRows = new ArrayList<>();
        for (Mt5StrategyControlService.StrategyConfig st : config.getStrategies()) {
            Mt5StrategyControlService.EffectiveResolution res = effectiveResolver.apply(st, activeAcc);
            List<Mt5StrategyControlService.PositionSnapshot> stPos = posByMagic.getOrDefault(st.getMagicNumber(), List.of());
            List<Mt5StrategyControlService.ClosedDealSnapshot> stDeals = dealsByMagic.getOrDefault(st.getMagicNumber(), List.of());

            double buyLots = 0.0, sellLots = 0.0, floatPnl = 0.0;
            for (Mt5StrategyControlService.PositionSnapshot p : stPos) {
                if ("BUY".equalsIgnoreCase(p.getSide())) buyLots += p.getVolume();
                else sellLots += p.getVolume();
                floatPnl += p.netPnl();
            }
            double realizedToday = 0.0;
            int wins = 0;
            for (Mt5StrategyControlService.ClosedDealSnapshot d : stDeals) {
                double np = d.netPnl();
                realizedToday += np;
                if (np > 0.0001) wins++;
            }

            String actualMode = activeAcc != null && Mt5StrategyControlService.matchesAccount(st, activeAcc.accountId)
                    ? activeAcc.reportedActualModes.get(st.getMagicNumber()) : null;
            String syncStatus;
            if (activeAcc == null || !activeAcc.online) {
                syncStatus = "OFFLINE";
            } else if (actualMode == null) {
                syncStatus = "UNBOUND";
            } else if (activeAcc.controlConfirmed && actualMode.equals(res.effectiveMode())) {
                syncStatus = "SYNCED";
            } else {
                syncStatus = "SYNCING";
            }

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("strategyId", st.getStrategyId());
            row.put("name", st.getName());
            row.put("magicNumber", st.getMagicNumber());
            row.put("symbol", st.getSymbol());
            row.put("accountId", st.getAccountId());
            row.put("desiredMode", st.getDesiredMode());
            row.put("effectiveMode", res.effectiveMode());
            row.put("effectiveModeCode", modeToCode(res.effectiveMode()));
            row.put("effectiveReason", res.reason());
            row.put("actualMode", actualMode);
            row.put("syncStatus", syncStatus);
            row.put("haltAutoPause", st.isHaltAutoPause());
            row.put("alpharsixTimeframe", st.getAlpharsixTimeframe());
            row.put("allowedAlpharsixs", new ArrayList<>(st.getAllowedAlpharsixs()));
            row.put("dailyLossLimitUsd", st.getDailyLossLimitUsd());
            row.put("notes", st.getNotes());
            row.put("globalVarKey", "MR_MODE_" + st.getMagicNumber());
            row.put("openPositionsCount", stPos.size());
            row.put("buyLots", round2(buyLots));
            row.put("sellLots", round2(sellLots));
            row.put("netLots", round2(buyLots - sellLots));
            row.put("floatingPnl", round2(floatPnl));
            row.put("todayRealizedPnl", round2(realizedToday));
            row.put("todayTotalPnl", round2(realizedToday + floatPnl));
            row.put("todayTrades", stDeals.size());
            row.put("todayWinRate", stDeals.isEmpty() ? null : round2((wins * 100.0) / stDeals.size()));
            row.put("symbolAlpharsixs", buildSymbolAlpharsixBadges(st.getSymbol(), latestSnapshotsBySymbol));
            strategyRows.add(row);
        }

        List<Map<String, Object>> positionRows = new ArrayList<>();
        Map<String, double[]> exposureAgg = new LinkedHashMap<>();
        if (activeAcc != null) {
            for (Mt5StrategyControlService.PositionSnapshot p : activeAcc.positions) {
                Mt5StrategyControlService.StrategyConfig matched = magicToStrategy.get(p.getMagicNumber());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("ticket", p.getTicket());
                row.put("magicNumber", p.getMagicNumber());
                row.put("strategyId", matched != null ? matched.getStrategyId() : "");
                row.put("strategyName", matched != null ? matched.getName() : ("Magic " + p.getMagicNumber()));
                row.put("symbol", p.getSymbol());
                row.put("side", p.getSide());
                row.put("volume", round2(p.getVolume()));
                row.put("openPrice", p.getOpenPrice());
                row.put("currentPrice", p.getCurrentPrice());
                row.put("sl", p.getSl());
                row.put("tp", p.getTp());
                row.put("profit", round2(p.getProfit()));
                row.put("swap", round2(p.getSwap()));
                row.put("commission", round2(p.getCommission()));
                row.put("netPnl", round2(p.netPnl()));
                row.put("pips", round1(p.getPips()));
                row.put("openTimeUtcMs", p.getOpenTimeUtcMs());
                row.put("holdingSec", p.getOpenTimeUtcMs() > 0 ? Math.max(0L, (nowMs - p.getOpenTimeUtcMs()) / 1000L) : 0L);
                row.put("comment", p.getComment() == null ? "" : p.getComment());
                positionRows.add(row);

                double[] agg = exposureAgg.computeIfAbsent(p.getSymbol(), k -> new double[4]);
                if ("BUY".equalsIgnoreCase(p.getSide())) agg[0] += p.getVolume();
                else agg[1] += p.getVolume();
                agg[2] += p.netPnl();
                agg[3] += 1;
            }
        }
        positionRows.sort((a, b) -> Long.compare(
                ((Number) b.get("openTimeUtcMs")).longValue(),
                ((Number) a.get("openTimeUtcMs")).longValue()));

        List<Map<String, Object>> exposureRows = new ArrayList<>();
        for (Map.Entry<String, double[]> e : exposureAgg.entrySet()) {
            double[] v = e.getValue();
            Map<String, Object> er = new LinkedHashMap<>();
            er.put("symbol", e.getKey());
            er.put("buyLots", round2(v[0]));
            er.put("sellLots", round2(v[1]));
            er.put("netLots", round2(v[0] - v[1]));
            er.put("floatingPnl", round2(v[2]));
            er.put("positionCount", (int) v[3]);
            exposureRows.add(er);
        }

        List<Map<String, Object>> closedDealRows = new ArrayList<>();
        if (activeAcc != null) {
            for (Mt5StrategyControlService.ClosedDealSnapshot d : activeAcc.closedDealsToday) {
                Mt5StrategyControlService.StrategyConfig matched = magicToStrategy.get(d.getMagicNumber());
                Map<String, Object> dr = new LinkedHashMap<>();
                dr.put("dealTicket", d.getDealTicket());
                dr.put("positionId", d.getPositionId());
                dr.put("magicNumber", d.getMagicNumber());
                dr.put("strategyName", matched != null ? matched.getName() : ("Magic " + d.getMagicNumber()));
                dr.put("symbol", d.getSymbol());
                dr.put("side", d.getSide());
                dr.put("volume", round2(d.getVolume()));
                dr.put("openPrice", d.getOpenPrice());
                dr.put("closePrice", d.getClosePrice());
                dr.put("profit", round2(d.getProfit()));
                dr.put("swap", round2(d.getSwap()));
                dr.put("commission", round2(d.getCommission()));
                dr.put("netPnl", round2(d.netPnl()));
                dr.put("closeTimeUtcMs", d.getCloseTimeUtcMs());
                dr.put("comment", d.getComment() == null ? "" : d.getComment());
                closedDealRows.add(dr);
            }
        }

        List<Mt5StrategyControlService.EquityPoint> curve = activeAcc != null
                ? new ArrayList<>(equityCurvesByAccount.getOrDefault(activeAcc.accountId, List.of()))
                : List.of();

        Map<String, Object> cfgView = new LinkedHashMap<>();
        cfgView.put("globalMode", config.getGlobalMode());
        cfgView.put("controlRearmRequired", activeAcc != null && activeAcc.rearmRequired);
        cfgView.put("controlRearmAvailable", activeAcc != null && activeAcc.online
                && activeAcc.controlConfirmed && activeAcc.rearmRequired);
        cfgView.put("heartbeatTimeoutSec", config.getHeartbeatTimeoutSec());
        cfgView.put("maxDailyLossUsd", config.getMaxDailyLossUsd());
        cfgView.put("maxDailyLossPct", config.getMaxDailyLossPct());
        cfgView.put("autoPauseOnDailyLoss", config.isAutoPauseOnDailyLoss());
        cfgView.put("pauseOnStaleMarketData", config.isPauseOnStaleMarketData());
        cfgView.put("staleMarketDataSec", config.getStaleMarketDataSec());
        cfgView.put("marketDataStale", marketDataStale);
        cfgView.put("marketDataAgeSec", marketDataAgeSec >= 0 ? marketDataAgeSec : null);
        cfgView.put("marketDataStaleReason", marketDataStaleReason);
        cfgView.put("mockEnabled", config.isMockEnabled());
        cfgView.put("configVersion", configVersion);
        cfgView.put("tokenRequired", tokenRequired);

        Map<String, Object> bridgeInfo = new LinkedHashMap<>();
        bridgeInfo.put("heartbeatUrl", "http://127.0.0.1:8088/api/mt5/bridge/heartbeat");
        bridgeInfo.put("directApiUrl", "http://127.0.0.1:8089/api/mt5/bridge/heartbeat");
        bridgeInfo.put("tokenRequired", tokenRequired);
        bridgeInfo.put("bridgeScriptPath", "scripts/mql5/AlpharsixBridgeEA.mq5");
        bridgeInfo.put("includeHeaderPath", "scripts/mql5/AlpharsixSwitchClient.mqh");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serverUtcMs", nowMs);
        out.put("config", cfgView);
        out.put("accounts", accountSummaries);
        out.put("activeAccount", activeAcc != null ? buildAccountSummary(activeAcc, nowMs, dailyLossTriggeredByAccount) : null);
        out.put("strategies", strategyRows);
        out.put("positions", positionRows);
        out.put("symbolExposure", exposureRows);
        out.put("closedDealsToday", closedDealRows);
        out.put("equityCurve", curve);
        out.put("auditLog", new ArrayList<>(auditLog));
        out.put("bridgeInfo", bridgeInfo);
        return out;
    }

    static Map<String, Object> buildAccountSummary(
            Mt5StrategyControlService.AccountRuntimeState acc,
            long nowMs,
            Map<String, Boolean> dailyLossTriggeredByAccount) {
        double dailyTotal = round2(acc.todayRealizedPnl + acc.floatingPnl);
        double floatPct = acc.balance > 0 ? round2((acc.floatingPnl / acc.balance) * 100.0) : 0.0;
        double dailyPct = acc.balance > 0 ? round2((dailyTotal / acc.balance) * 100.0) : 0.0;
        double buyLots = 0.0, sellLots = 0.0;
        for (Mt5StrategyControlService.PositionSnapshot p : acc.positions) {
            if ("BUY".equalsIgnoreCase(p.getSide())) buyLots += p.getVolume();
            else sellLots += p.getVolume();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountId", acc.accountId);
        m.put("login", acc.login);
        m.put("server", acc.server);
        m.put("broker", acc.broker);
        m.put("accountMode", acc.accountMode);
        m.put("currency", acc.currency);
        m.put("balance", round2(acc.balance));
        m.put("equity", round2(acc.equity));
        m.put("margin", round2(acc.margin));
        m.put("freeMargin", round2(acc.freeMargin));
        m.put("marginLevel", round2(acc.marginLevel));
        m.put("floatingPnl", round2(acc.floatingPnl));
        m.put("floatingPnlPct", floatPct);
        m.put("todayRealizedPnl", round2(acc.todayRealizedPnl));
        m.put("todayTotalPnl", dailyTotal);
        m.put("todayTotalPnlPct", dailyPct);
        m.put("todayTrades", acc.todayTrades);
        m.put("todayWinCount", acc.todayWinCount);
        m.put("todayLossCount", acc.todayLossCount);
        m.put("todayWinRate", acc.todayTrades > 0 ? round2((acc.todayWinCount * 100.0) / acc.todayTrades) : null);
        m.put("openPositionsCount", acc.positions.size());
        m.put("totalLots", round2(buyLots + sellLots));
        m.put("buyLots", round2(buyLots));
        m.put("sellLots", round2(sellLots));
        m.put("netLots", round2(buyLots - sellLots));
        m.put("tradeAllowed", acc.tradeAllowed);
        m.put("online", acc.online);
        m.put("lastHeartbeatUtcMs", acc.lastHeartbeatUtcMs);
        m.put("heartbeatAgeSec", acc.lastHeartbeatUtcMs > 0 ? Math.max(0L, (nowMs - acc.lastHeartbeatUtcMs) / 1000L) : -1L);
        m.put("bridgeVersion", acc.bridgeVersion);
        m.put("dailyLossBreached", dailyLossTriggeredByAccount.getOrDefault(acc.accountId, false));
        return m;
    }

    static Map<String, Object> buildSymbolAlpharsixBadges(
            String symbol,
            Map<String, MultiTimeframeSnapshot> latestSnapshotsBySymbol) {
        Map<String, Object> badges = new LinkedHashMap<>();
        MultiTimeframeSnapshot snap = latestSnapshotsBySymbol.get(normalizeSymbol(symbol));
        if (snap == null || snap.states() == null) {
            return badges;
        }
        for (Timeframe tf : List.of(Timeframe.MICRO, Timeframe.M15, Timeframe.H1, Timeframe.H4)) {
            TimeframeAlpharsixState st = snap.states().get(tf);
            if (st != null && st.alpharsix() != null) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("alpharsix", st.alpharsix().name());
                m.put("direction", st.direction() != null ? st.direction().name() : "NEUTRAL");
                m.put("haltActive", snap.executionHaltActive() || st.alpharsix() == MarketAlpharsix.HALT);
                badges.put(tf.name(), m);
            }
        }
        return badges;
    }

    static Map<String, Object> buildMql5IntegrationSnippet(List<Mt5StrategyControlService.StrategyConfig> strategies) {
        StringBuilder vars = new StringBuilder();
        for (Mt5StrategyControlService.StrategyConfig st : strategies) {
            vars.append("// ").append(st.getName()).append(" (").append(st.getSymbol())
                    .append("): Magic=").append(st.getMagicNumber())
                    .append(" -> GlobalVariable \"MR_MODE_").append(st.getMagicNumber()).append("\"\n");
        }
        String snippet = """
                // 1. 将 scripts/mql5/AlpharsixSwitchClient.mqh 复制到 MT5 的 MQL5/Include/ 目录
                // 2. 在你的业务 EA (.mq5) 顶部引入头文件：
                #include <AlpharsixSwitchClient.mqh>

                // 3. 保持已有持仓保护独立运行，在开仓前检查权限：
                void OnTick()
                {
                   // ... 这里保留你原有的已有持仓止损 / 移动止盈管理逻辑 ...

                   // 开新仓之前校验是否允许开单（PAUSE_NEW / HALT 熔断 / 日亏保护时自动拦截）
                   if (!AlpharsixCanOpenNewTrade(InpMagic)) return;

                   // ... 原有开新仓逻辑 ...
                }
                """;
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("heartbeatUrl", "http://127.0.0.1:8088/api/mt5/bridge/heartbeat");
        res.put("allowedUrlEntry", "http://127.0.0.1:8088");
        res.put("strategyVarList", vars.toString());
        res.put("mql5Snippet", snippet);
        return res;
    }
}
