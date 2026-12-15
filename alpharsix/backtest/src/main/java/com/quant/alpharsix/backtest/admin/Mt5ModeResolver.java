package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.Mt5StrategiesConfig;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.StrategyConfig;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;

import java.util.Locale;
import java.util.Map;

import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.MODE_AUTO_ALPHARSIX;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.MODE_OFF;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.MODE_ON;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.MODE_PAUSE_NEW;

/**
 * 4-level priority resolver for MT5 strategy effective open-permission mode:
 * Global master switch -> MICRO HALT shield -> Daily loss guardrails / bridge rearm -> Strategy desired / AUTO_ALPHARSIX.
 */
final class Mt5ModeResolver {

    record Resolution(String effectiveMode, String reason) {}

    record AccountGuardContext(
            double balance,
            double todayRealizedPnl,
            double floatingPnl,
            boolean rearmRequired,
            double strategyDailyPnl
    ) {}

    private Mt5ModeResolver() {}

    static Resolution resolve(
            StrategyConfig st,
            Mt5StrategiesConfig config,
            Map<String, MultiTimeframeSnapshot> latestSnapshotsBySymbol,
            boolean marketDataStale,
            String marketDataStaleReason,
            AccountGuardContext acc
    ) {
        Resolution base = resolveBaseDesired(st, config, latestSnapshotsBySymbol, marketDataStale, marketDataStaleReason);

        // Level 1: Global master switch override
        String global = config.getGlobalMode();
        if (MODE_OFF.equals(global)) {
            return new Resolution(MODE_OFF, "全局总开关已关闭");
        }
        if (MODE_PAUSE_NEW.equals(global) && MODE_ON.equals(base.effectiveMode())) {
            return new Resolution(MODE_PAUSE_NEW, "全局总开关处于只平不开");
        }

        // Level 2: MICRO HALT auto-pause guardrail
        if (st.isHaltAutoPause() && MODE_ON.equals(base.effectiveMode())) {
            MultiTimeframeSnapshot snap = latestSnapshotsBySymbol.get(st.getSymbol());
            if (isMicroHaltActive(snap)) {
                return new Resolution(MODE_PAUSE_NEW, "MICRO HALT 熔断自动暂停开新仓");
            }
        }

        // Level 3: Daily loss guardrails & bridge rearm guard
        if (acc != null && MODE_ON.equals(base.effectiveMode())) {
            if (config.isAutoPauseOnDailyLoss()) {
                double accDailyTotal = acc.todayRealizedPnl() + acc.floatingPnl();
                if (isAccountDailyLossBreached(config, acc.balance(), accDailyTotal)) {
                    return new Resolution(MODE_PAUSE_NEW, "触及账户日内亏损红线，自动只平不开");
                }
                if (st.getDailyLossLimitUsd() > 0 && acc.strategyDailyPnl() <= -st.getDailyLossLimitUsd()) {
                    return new Resolution(MODE_PAUSE_NEW,
                            String.format(Locale.ROOT, "触及单策略日亏上限 (%.2f <= -%.2f)",
                                    acc.strategyDailyPnl(), st.getDailyLossLimitUsd()));
                }
            }
            if (acc.rearmRequired()) {
                return new Resolution(MODE_PAUSE_NEW, "桥接等待在线重新授权");
            }
        }

        return base;
    }

    private static Resolution resolveBaseDesired(
            StrategyConfig st,
            Mt5StrategiesConfig config,
            Map<String, MultiTimeframeSnapshot> latestSnapshotsBySymbol,
            boolean marketDataStale,
            String marketDataStaleReason
    ) {
        String desired = Mt5StrategyControlService.normalizeStrategyMode(st.getDesiredMode());
        if (MODE_OFF.equals(desired)) {
            return new Resolution(MODE_OFF, "人工关闭策略");
        }
        if (MODE_PAUSE_NEW.equals(desired)) {
            return new Resolution(MODE_PAUSE_NEW, "人工设为只平不开");
        }
        if (!MODE_AUTO_ALPHARSIX.equals(desired)) {
            return new Resolution(MODE_ON, "人工开启");
        }
        if (config.isPauseOnStaleMarketData() && marketDataStale) {
            String detail = (marketDataStaleReason == null || marketDataStaleReason.isBlank()) ? "数据滞后" : marketDataStaleReason;
            return new Resolution(MODE_PAUSE_NEW, "行情源陈旧保护（" + detail + "）");
        }
        MultiTimeframeSnapshot snap = latestSnapshotsBySymbol.get(st.getSymbol());
        if (snap == null) {
            return new Resolution(MODE_PAUSE_NEW, "行情联动待命（暂无最新快照）");
        }
        Timeframe tf = parseTimeframe(st.getAlpharsixTimeframe());
        TimeframeAlpharsixState tfState = snap.states() != null ? snap.states().get(tf) : null;
        if (tfState == null || tfState.alpharsix() == null) {
            return new Resolution(MODE_PAUSE_NEW, "行情联动待命（" + tf.name() + " 周期未就绪）");
        }
        String regName = tfState.alpharsix().name();
        if (st.getAllowedAlpharsixs().contains(regName)) {
            return new Resolution(MODE_ON, "行情联动放行（" + tf.name() + ":" + regName + "）");
        }
        return new Resolution(MODE_PAUSE_NEW, "行情联动抑制（" + tf.name() + ":" + regName + "）");
    }

    private static boolean isMicroHaltActive(MultiTimeframeSnapshot snap) {
        if (snap == null) return false;
        TimeframeAlpharsixState micro = snap.states() != null ? snap.states().get(Timeframe.MICRO) : null;
        return snap.executionHaltActive() || (micro != null && micro.alpharsix() == MarketAlpharsix.HALT);
    }

    static boolean isAccountDailyLossBreached(Mt5StrategiesConfig config, double balance, double dailyTotalPnl) {
        if (config.getMaxDailyLossUsd() > 0 && dailyTotalPnl <= -config.getMaxDailyLossUsd()) {
            return true;
        }
        if (config.getMaxDailyLossPct() > 0 && balance > 0) {
            double pctLoss = (-dailyTotalPnl / balance) * 100.0;
            return pctLoss >= config.getMaxDailyLossPct();
        }
        return false;
    }

    private static Timeframe parseTimeframe(String raw) {
        if (raw == null || raw.isBlank()) return Timeframe.H1;
        try {
            return Timeframe.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (Exception ex) {
            return Timeframe.H1;
        }
    }
}
