package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.Mt5StrategiesConfig;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.StrategyConfig;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TickProvenance;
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

    static final int DIR_BIAS_BOTH = 0;
    static final int DIR_BIAS_LONG_ONLY = 1;
    static final int DIR_BIAS_SHORT_ONLY = 2;

    record Resolution(String effectiveMode, String reason) {}

    /** Read-only risk guidance for MT5 Protocol v3 (riskBps in 0..150 => 0.00..1.50x, dirBias in {0,1,2}). */
    record RiskGuidance(int riskBps, int dirBias) {
        static final RiskGuidance ZERO = new RiskGuidance(0, DIR_BIAS_BOTH);
    }

    static RiskGuidance resolveRiskGuidance(
            StrategyConfig st,
            Mt5StrategiesConfig config,
            String effectiveMode,
            Map<String, MultiTimeframeSnapshot> latestSnapshotsBySymbol,
            AccountGuardContext acc
    ) {
        if (!MODE_ON.equals(effectiveMode)) {
            return RiskGuidance.ZERO;
        }
        double mult = 1.0;
        int dirBias = DIR_BIAS_BOTH;

        MultiTimeframeSnapshot snap = latestSnapshotsBySymbol.get(st.getSymbol());
        if (snap != null && snap.states() != null) {
            Timeframe refTf = parseTimeframe(st.getAlpharsixTimeframe());
            TimeframeAlpharsixState refState = snap.states().get(refTf);
            if (refState != null && refState.warmupComplete()) {
                double atrRatio = refState.atrRatio();
                if (Double.isFinite(atrRatio) && atrRatio > 0.0) {
                    mult *= Math.max(0.35, Math.min(1.35, 1.0 / Math.max(0.67, atrRatio)));
                }
                if (refState.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND) {
                    if (refState.direction() == MarketDirection.BULLISH) {
                        dirBias = DIR_BIAS_LONG_ONLY;
                    } else if (refState.direction() == MarketDirection.BEARISH) {
                        dirBias = DIR_BIAS_SHORT_ONLY;
                    }
                }
            }
        }

        // Intraday drawdown throttle: scale down linearly once >= 50% of daily loss budget is consumed
        if (acc != null) {
            double worstFrac = 0.0;
            double accDaily = acc.todayRealizedPnl() + acc.floatingPnl();
            if (config.getMaxDailyLossUsd() > 0 && accDaily < 0) {
                worstFrac = Math.max(worstFrac, (-accDaily) / config.getMaxDailyLossUsd());
            }
            if (st.getDailyLossLimitUsd() > 0 && acc.strategyDailyPnl() < 0) {
                worstFrac = Math.max(worstFrac, (-acc.strategyDailyPnl()) / st.getDailyLossLimitUsd());
            }
            if (worstFrac >= 0.50) {
                double ddScale = Math.max(0.40, 1.0 - 1.2 * (worstFrac - 0.50));
                mult *= ddScale;
            }
        }

        int bps = (int) Math.round(Math.max(0.0, Math.min(1.50, mult)) * 100.0);
        return new RiskGuidance(bps, dirBias);
    }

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
            MultiTimeframeSnapshot freshAuto,
            boolean marketDataStale,
            String marketDataStaleReason,
            AccountGuardContext acc
    ) {
        Resolution base = resolveBaseDesired(st, config, freshAuto, marketDataStale, marketDataStaleReason);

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
            MultiTimeframeSnapshot freshAuto,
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
        if (freshAuto == null) {
            return new Resolution(MODE_PAUSE_NEW, "行情联动待命（该品种暂无已验证的新鲜行情）");
        }
        Timeframe tf = parseTimeframe(st.getAlpharsixTimeframe());
        if (tf == Timeframe.MICRO && freshAuto.tickProvenance() != TickProvenance.REAL_MT5_TICKS) {
            return new Resolution(MODE_PAUSE_NEW, "MICRO: " + freshAuto.tickProvenance().microDegradedReason());
        }
        TimeframeAlpharsixState tfState = freshAuto.states() != null ? freshAuto.states().get(tf) : null;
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
