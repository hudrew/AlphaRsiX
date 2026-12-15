package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.ClosedDealSnapshot;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.HeartbeatPayload;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.PositionSnapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Isolated built-in demo simulator generating synthetic MT5 bridge heartbeats with 1-tick mode confirmation.
 */
final class Mt5MockHeartbeatSimulator {

    private final Map<Long, Integer> actualModes = new ConcurrentHashMap<>();
    private final Map<Long, Integer> pendingModes = new ConcurrentHashMap<>();
    private double xauPrice = 2662.40;
    private double usdjpyPrice = 152.380;

    void clearModes() {
        actualModes.clear();
        pendingModes.clear();
    }

    HeartbeatPayload nextHeartbeat(String mockAccountId, Long issuedControlId, Integer issuedGlobalCode) {
        long nowMs = System.currentTimeMillis();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        xauPrice = round2(xauPrice + (rnd.nextDouble() - 0.495) * 0.45);
        usdjpyPrice = round3(usdjpyPrice + (rnd.nextDouble() - 0.5) * 0.025);

        // Apply previously pending modes as now-confirmed actual modes (simulating 1-tick bridge sync)
        actualModes.putAll(pendingModes);

        HeartbeatPayload hb = new HeartbeatPayload();
        hb.setAccountId(mockAccountId);
        hb.setLogin(88001L);
        hb.setServer("Demo-Local-Simulator");
        hb.setBroker("MT5 Built-in Simulator");
        hb.setAccountMode("DEMO");
        hb.setCurrency("USD");
        hb.setBalance(10000.00);
        hb.setMargin(485.20);
        hb.setTradeAllowed(true);
        hb.setBridgeVersion("MOCK-1.0");

        List<PositionSnapshot> positions = buildDemoPositions(nowMs);
        double floatSum = positions.stream().mapToDouble(PositionSnapshot::netPnl).sum();
        hb.setPositions(positions);
        hb.setFloatingPnl(round2(floatSum));
        hb.setEquity(round2(10000.00 + floatSum));
        hb.setFreeMargin(round2(hb.getEquity() - hb.getMargin()));
        hb.setMarginLevel(round2((hb.getEquity() / hb.getMargin()) * 100.0));

        List<ClosedDealSnapshot> deals = List.of(
                mockDeal(800201L, 1001L, "XAUUSD", "BUY", 0.20, 2644.20, 2652.90, 174.00, -1.40, nowMs - 4 * 3600_000L),
                mockDeal(800202L, 1002L, "XAUUSD", "SELL", 0.10, 2655.40, 2659.10, -37.00, -0.70, nowMs - 3 * 3600_000L),
                mockDeal(800203L, 2001L, "USDJPY", "BUY", 0.20, 151.850, 152.260, 53.85, -1.40, nowMs - 2 * 3600_000L)
        );
        hb.setClosedDealsToday(deals);

        Map<String, Object> reported = new LinkedHashMap<>();
        for (Map.Entry<Long, Integer> e : actualModes.entrySet()) {
            reported.put(String.valueOf(e.getKey()), e.getValue());
        }
        hb.setReportedModes(reported);
        if (issuedControlId != null) {
            hb.setControlAck(issuedControlId);
            hb.setReportedGlobalMode(issuedGlobalCode);
        }
        return hb;
    }

    void recordEffectiveResponse(Map<String, Object> resp) {
        Object effObj = resp.get("effectiveModes");
        if (effObj instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                try {
                    long magic = Long.parseLong(String.valueOf(e.getKey()));
                    int code = ((Number) e.getValue()).intValue();
                    pendingModes.put(magic, code);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private List<PositionSnapshot> buildDemoPositions(long nowMs) {
        List<PositionSnapshot> positions = new ArrayList<>(3);
        positions.add(mockPosition(900101L, 1001L, "XAUUSD", "BUY", 0.20, 2656.80, xauPrice,
                2648.00, 2678.00, round2((xauPrice - 2656.80) * 20.0), -1.20, -1.40,
                round1((xauPrice - 2656.80) * 10.0), nowMs - 42 * 60_000L, "xau-trend-breakout"));
        positions.add(mockPosition(900102L, 1002L, "XAUUSD", "SELL", 0.10, 2660.10, xauPrice,
                2669.50, 2651.00, round2((2660.10 - xauPrice) * 10.0), 0.0, -0.70,
                round1((2660.10 - xauPrice) * 10.0), nowMs - 17 * 60_000L, "xau-range-reversion"));
        positions.add(mockPosition(900103L, 2001L, "USDJPY", "BUY", 0.30, 152.120, usdjpyPrice,
                151.650, 153.100, round2(((usdjpyPrice - 152.120) / usdjpyPrice) * 30000.0), 0.85, -2.10,
                round1((usdjpyPrice - 152.120) * 100.0), nowMs - 95 * 60_000L, "usdjpy-h1-swing"));
        return positions;
    }

    private static PositionSnapshot mockPosition(
            long ticket, long magic, String symbol, String side, double vol, double open, double current,
            double sl, double tp, double profit, double swap, double comm, double pips, long openMs, String comment
    ) {
        PositionSnapshot p = new PositionSnapshot();
        p.setTicket(ticket);
        p.setMagicNumber(magic);
        p.setSymbol(symbol);
        p.setSide(side);
        p.setVolume(vol);
        p.setOpenPrice(open);
        p.setCurrentPrice(current);
        p.setSl(sl);
        p.setTp(tp);
        p.setProfit(profit);
        p.setSwap(swap);
        p.setCommission(comm);
        p.setPips(pips);
        p.setOpenTimeUtcMs(openMs);
        p.setComment(comment);
        return p;
    }

    private static ClosedDealSnapshot mockDeal(
            long ticket, long magic, String symbol, String side, double vol,
            double open, double close, double profit, double comm, long closeMs
    ) {
        ClosedDealSnapshot d = new ClosedDealSnapshot();
        d.setDealTicket(ticket);
        d.setPositionId(ticket);
        d.setMagicNumber(magic);
        d.setSymbol(symbol);
        d.setSide(side);
        d.setVolume(vol);
        d.setOpenPrice(open);
        d.setClosePrice(close);
        d.setProfit(profit);
        d.setCommission(comm);
        d.setSwap(0.0);
        d.setCloseTimeUtcMs(closeMs);
        d.setComment("sim-closed");
        return d;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
