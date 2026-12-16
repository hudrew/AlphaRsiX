package com.quant.alpharsix.indicator.alert;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.IndicatorSnapshot;
import com.quant.alpharsix.common.model.KeyLevelItem;
import com.quant.alpharsix.common.model.KeyLevelZone;
import com.quant.alpharsix.common.model.KeyLevelsSnapshot;
import com.quant.alpharsix.common.model.OrderFlowBarSnapshot;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Strictly causal technical indicator alert evaluator with MarketAlpharsix context filtering
 * and per-(symbol, timeframe, alertType) cooldown deduplication.
 */
public final class AlertRuleEvaluator {
    private final IndicatorConfig cfg;
    private final Set<String> monitoredSymbols;
    private final Set<String> monitoredTfs;
    private final int minSeverityRank;
    private final Map<String, Long> lastFiredUtcMs = new HashMap<>();

    public AlertRuleEvaluator(IndicatorConfig cfg) {
        this.cfg = cfg;
        this.monitoredSymbols = new HashSet<>();
        for (String sym : cfg.getAlerts().getMonitoredSymbols()) {
            if (sym != null && !sym.isBlank()) {
                monitoredSymbols.add(sym.trim().toUpperCase(Locale.ROOT));
            }
        }
        this.monitoredTfs = new HashSet<>();
        for (String tf : cfg.getAlerts().getMonitoredTimeframes()) {
            if (tf != null && !tf.isBlank()) {
                monitoredTfs.add(tf.trim().toUpperCase(Locale.ROOT));
            }
        }
        this.minSeverityRank = severityRank(cfg.getAlerts().getMinSeverity());
    }

    public List<AlertSignal> evaluate(
            IndicatorSnapshot prev,
            IndicatorSnapshot curr,
            MarketAlpharsix alpharsixContext,
            MarketDirection alpharsixDir
    ) {
        return evaluate(prev, curr, null, alpharsixContext, alpharsixDir);
    }

    public List<AlertSignal> evaluate(
            IndicatorSnapshot prev,
            IndicatorSnapshot curr,
            OrderFlowBarSnapshot orderFlow,
            MarketAlpharsix alpharsixContext,
            MarketDirection alpharsixDir
    ) {
        return evaluate(prev, curr, null, null, orderFlow, alpharsixContext, alpharsixDir);
    }

    public List<AlertSignal> evaluate(
            IndicatorSnapshot prev,
            IndicatorSnapshot curr,
            Bar closedBar,
            KeyLevelsSnapshot prevKeyLevels,
            OrderFlowBarSnapshot orderFlow,
            MarketAlpharsix alpharsixContext,
            MarketDirection alpharsixDir
    ) {
        return evaluate(prev, curr, closedBar, prevKeyLevels, orderFlow, alpharsixContext, alpharsixDir, false);
    }

    public List<AlertSignal> evaluate(
            IndicatorSnapshot prev,
            IndicatorSnapshot curr,
            Bar closedBar,
            KeyLevelsSnapshot prevKeyLevels,
            OrderFlowBarSnapshot orderFlow,
            MarketAlpharsix alpharsixContext,
            MarketDirection alpharsixDir,
            boolean executionHaltActive
    ) {
        if (executionHaltActive || alpharsixContext == MarketAlpharsix.HALT) return List.of();
        if (!cfg.isEnabled() || !cfg.getAlerts().isEnabled() || prev == null || curr == null || !curr.warmedUp()) {
            return List.of();
        }
        if (!monitoredSymbols.isEmpty() && !monitoredSymbols.contains(curr.symbol().trim().toUpperCase(Locale.ROOT))) {
            return List.of();
        }
        if (!monitoredTfs.isEmpty() && !monitoredTfs.contains(curr.timeframe().name())) {
            return List.of();
        }

        IndicatorConfig.AlertConfig ac = cfg.getAlerts();
        List<AlertSignal> out = new ArrayList<>();
        String tfLbl = curr.timeframe() == Timeframe.MICRO ? "M1" : curr.timeframe().name();

        if (ac.isEnableEmaCross()) {
            evaluateEmaCross(out, prev, curr, alpharsixContext, alpharsixDir, tfLbl);
        }
        if (ac.isEnableMacdCross()) {
            evaluateMacdCross(out, prev, curr, alpharsixContext, alpharsixDir, tfLbl);
        }
        evaluateOscillators(out, ac, prev, curr, alpharsixContext, tfLbl);
        evaluateVolatilityAndVolume(out, ac, prev, curr, alpharsixContext, alpharsixDir, tfLbl);
        evaluateResonanceAndOrderFlow(out, ac, prev, curr, orderFlow, alpharsixContext, alpharsixDir, tfLbl);
        if (ac.isEnableKeyLevelBreakout() && prevKeyLevels != null && prevKeyLevels.confluenceZones() != null) {
            evaluateKeyLevelBreakout(out, ac, prev, curr, prevKeyLevels, alpharsixContext, alpharsixDir, tfLbl);
        }
        if (ac.isEnableLiquiditySweep() && closedBar != null && prevKeyLevels != null && prevKeyLevels.sweepZones() != null) {
            evaluateLiquiditySweep(out, prev, curr, closedBar, prevKeyLevels, orderFlow, alpharsixContext, alpharsixDir, tfLbl);
        }
        return out;
    }

    private void evaluateEmaCross(
            List<AlertSignal> out, IndicatorSnapshot prev, IndicatorSnapshot curr,
            MarketAlpharsix alpharsixContext, MarketDirection alpharsixDir, String tfLbl
    ) {
        if (prev.ema9() <= prev.ema21() && curr.ema9() > curr.ema21()) {
            boolean aligned = isTrendAligned(alpharsixContext, alpharsixDir, MarketDirection.BULLISH);
            maybeEmit(out, curr, "EMA_GOLDEN_CROSS", "TREND", aligned ? "HIGH" : "MEDIUM",
                    MarketDirection.BULLISH, alpharsixContext, aligned,
                    curr.symbol() + " " + tfLbl + " EMA 金叉",
                    String.format(Locale.US, "EMA%d(%.5g) 上穿 EMA%d(%.5g)，均线呈 %s，当前行情 %s",
                            cfg.getEma().getFastPeriod(), curr.ema9(), cfg.getEma().getMidPeriod(), curr.ema21(),
                            curr.emaAlignment(), alpharsixContext));
        } else if (prev.ema9() >= prev.ema21() && curr.ema9() < curr.ema21()) {
            boolean aligned = isTrendAligned(alpharsixContext, alpharsixDir, MarketDirection.BEARISH);
            maybeEmit(out, curr, "EMA_DEATH_CROSS", "TREND", aligned ? "HIGH" : "MEDIUM",
                    MarketDirection.BEARISH, alpharsixContext, aligned,
                    curr.symbol() + " " + tfLbl + " EMA 死叉",
                    String.format(Locale.US, "EMA%d(%.5g) 下穿 EMA%d(%.5g)，均线呈 %s，当前行情 %s",
                            cfg.getEma().getFastPeriod(), curr.ema9(), cfg.getEma().getMidPeriod(), curr.ema21(),
                            curr.emaAlignment(), alpharsixContext));
        }
    }

    private void evaluateMacdCross(
            List<AlertSignal> out, IndicatorSnapshot prev, IndicatorSnapshot curr,
            MarketAlpharsix alpharsixContext, MarketDirection alpharsixDir, String tfLbl
    ) {
        if (prev.macdLine() <= prev.macdSignal() && curr.macdLine() > curr.macdSignal()) {
            boolean aligned = isTrendAligned(alpharsixContext, alpharsixDir, MarketDirection.BULLISH);
            maybeEmit(out, curr, "MACD_GOLDEN_CROSS", "MOMENTUM", aligned ? "HIGH" : "MEDIUM",
                    MarketDirection.BULLISH, alpharsixContext, aligned,
                    curr.symbol() + " " + tfLbl + " MACD 金叉",
                    String.format(Locale.US, "MACD DIF(%.5f) 上穿 DEA(%.5f)，红柱转正 (+%.5f)",
                            curr.macdLine(), curr.macdSignal(), curr.macdHist()));
        } else if (prev.macdLine() >= prev.macdSignal() && curr.macdLine() < curr.macdSignal()) {
            boolean aligned = isTrendAligned(alpharsixContext, alpharsixDir, MarketDirection.BEARISH);
            maybeEmit(out, curr, "MACD_DEATH_CROSS", "MOMENTUM", aligned ? "HIGH" : "MEDIUM",
                    MarketDirection.BEARISH, alpharsixContext, aligned,
                    curr.symbol() + " " + tfLbl + " MACD 死叉",
                    String.format(Locale.US, "MACD DIF(%.5f) 下穿 DEA(%.5f)，绿柱放大 (%.5f)",
                            curr.macdLine(), curr.macdSignal(), curr.macdHist()));
        }
    }

    private void evaluateOscillators(
            List<AlertSignal> out, IndicatorConfig.AlertConfig ac,
            IndicatorSnapshot prev, IndicatorSnapshot curr, MarketAlpharsix alpharsixContext, String tfLbl
    ) {
        boolean meanRevAlpharsix = alpharsixContext == MarketAlpharsix.HIGH_VOL_CHOP
                || alpharsixContext == MarketAlpharsix.LOW_VOL_RANGE;

        if (ac.isEnableRsiExtreme()) {
            double ob = cfg.getRsi().getOverbought();
            double os = cfg.getRsi().getOversold();
            double eOb = cfg.getRsi().getExtremeOverbought();
            double eOs = cfg.getRsi().getExtremeOversold();
            if (prev.rsi14() < ob && curr.rsi14() >= ob) {
                String sev = curr.rsi14() >= eOb || meanRevAlpharsix ? "HIGH" : "MEDIUM";
                maybeEmit(out, curr, "RSI_OVERBOUGHT", "OSCILLATOR", sev,
                        MarketDirection.BEARISH, alpharsixContext, meanRevAlpharsix,
                        curr.symbol() + " " + tfLbl + " RSI 超买",
                        String.format(Locale.US, "RSI(%d)=%.1f 突破超买线 %.0f，注意高位回落风险（当前行情 %s）",
                                cfg.getRsi().getPeriod(), curr.rsi14(), ob, alpharsixContext));
            } else if (prev.rsi14() > os && curr.rsi14() <= os) {
                String sev = curr.rsi14() <= eOs || meanRevAlpharsix ? "HIGH" : "MEDIUM";
                maybeEmit(out, curr, "RSI_OVERSOLD", "OSCILLATOR", sev,
                        MarketDirection.BULLISH, alpharsixContext, meanRevAlpharsix,
                        curr.symbol() + " " + tfLbl + " RSI 超卖",
                        String.format(Locale.US, "RSI(%d)=%.1f 跌破超卖线 %.0f，关注低位反弹机会（当前行情 %s）",
                                cfg.getRsi().getPeriod(), curr.rsi14(), os, alpharsixContext));
            }
        }

        if (ac.isEnableKdjCross()) {
            if (prev.kdjK() <= prev.kdjD() && curr.kdjK() > curr.kdjD() && curr.kdjJ() <= cfg.getKdj().getOversold() + 10.0) {
                maybeEmit(out, curr, "KDJ_OVERSOLD_GOLDEN_CROSS", "OSCILLATOR", meanRevAlpharsix ? "HIGH" : "MEDIUM",
                        MarketDirection.BULLISH, alpharsixContext, meanRevAlpharsix,
                        curr.symbol() + " " + tfLbl + " KDJ 低位金叉",
                        String.format(Locale.US, "K(%.1f) 上穿 D(%.1f)，J=%.1f 处于低位超卖区",
                                curr.kdjK(), curr.kdjD(), curr.kdjJ()));
            } else if (prev.kdjK() >= prev.kdjD() && curr.kdjK() < curr.kdjD() && curr.kdjJ() >= cfg.getKdj().getOverbought() - 10.0) {
                maybeEmit(out, curr, "KDJ_OVERBOUGHT_DEATH_CROSS", "OSCILLATOR", meanRevAlpharsix ? "HIGH" : "MEDIUM",
                        MarketDirection.BEARISH, alpharsixContext, meanRevAlpharsix,
                        curr.symbol() + " " + tfLbl + " KDJ 高位死叉",
                        String.format(Locale.US, "K(%.1f) 下穿 D(%.1f)，J=%.1f 处于高位超买区",
                                curr.kdjK(), curr.kdjD(), curr.kdjJ()));
            }
        }
    }

    private void evaluateVolatilityAndVolume(
            List<AlertSignal> out, IndicatorConfig.AlertConfig ac,
            IndicatorSnapshot prev, IndicatorSnapshot curr,
            MarketAlpharsix alpharsixContext, MarketDirection alpharsixDir, String tfLbl
    ) {
        if (ac.isEnableBollBreakout()) {
            if (prev.closePrice() <= prev.bollUpper() && curr.closePrice() > curr.bollUpper()) {
                boolean trendUp = isTrendAligned(alpharsixContext, alpharsixDir, MarketDirection.BULLISH);
                maybeEmit(out, curr, "BOLL_UPPER_BREAK", "VOLATILITY", trendUp ? "HIGH" : "INFO",
                        trendUp ? MarketDirection.BULLISH : MarketDirection.BEARISH, alpharsixContext, trendUp,
                        curr.symbol() + " " + tfLbl + " 突破布林上轨",
                        String.format(Locale.US, "收盘价 %.5g 刺穿 BOLL 上轨 %.5g（带宽 %.2f%%）",
                                curr.closePrice(), curr.bollUpper(), curr.bollWidthPct()));
            } else if (prev.closePrice() >= prev.bollLower() && curr.closePrice() < curr.bollLower()) {
                boolean trendDown = isTrendAligned(alpharsixContext, alpharsixDir, MarketDirection.BEARISH);
                maybeEmit(out, curr, "BOLL_LOWER_BREAK", "VOLATILITY", trendDown ? "HIGH" : "INFO",
                        trendDown ? MarketDirection.BEARISH : MarketDirection.BULLISH, alpharsixContext, trendDown,
                        curr.symbol() + " " + tfLbl + " 跌破布林下轨",
                        String.format(Locale.US, "收盘价 %.5g 跌破 BOLL 下轨 %.5g（带宽 %.2f%%）",
                                curr.closePrice(), curr.bollLower(), curr.bollWidthPct()));
            }
        }
        if (ac.isEnableBollSqueeze() && !prev.bollSqueeze() && curr.bollSqueeze()) {
            maybeEmit(out, curr, "BOLL_SQUEEZE", "VOLATILITY", "INFO",
                    MarketDirection.NEUTRAL, alpharsixContext, alpharsixContext == MarketAlpharsix.LOW_VOL_RANGE,
                    curr.symbol() + " " + tfLbl + " 布林带极度收口",
                    String.format(Locale.US, "BOLL 带宽收窄至 %.2f%% <= %.2f%%，变盘前兆",
                            curr.bollWidthPct(), cfg.getBoll().getSqueezeWidthPct()));
        }
        if (ac.isEnablePocBreakout() && Double.isFinite(curr.pocPrice()) && Double.isFinite(prev.pocPrice())) {
            if (prev.closePrice() <= prev.pocPrice() && curr.closePrice() > curr.pocPrice()) {
                maybeEmit(out, curr, "VPVR_POC_BREAK_UP", "VOLUME", "MEDIUM",
                        MarketDirection.BULLISH, alpharsixContext, alpharsixDir == MarketDirection.BULLISH,
                        curr.symbol() + " " + tfLbl + " 站上成交密集区 POC",
                        String.format(Locale.US, "收盘 %.5g 突破筹码控制点 POC(%.5g)，价值区 [%.5g, %.5g]",
                                curr.closePrice(), curr.pocPrice(), curr.valPrice(), curr.vahPrice()));
            } else if (prev.closePrice() >= prev.pocPrice() && curr.closePrice() < curr.pocPrice()) {
                maybeEmit(out, curr, "VPVR_POC_BREAK_DOWN", "VOLUME", "MEDIUM",
                        MarketDirection.BEARISH, alpharsixContext, alpharsixDir == MarketDirection.BEARISH,
                        curr.symbol() + " " + tfLbl + " 跌破成交密集区 POC",
                        String.format(Locale.US, "收盘 %.5g 跌破筹码控制点 POC(%.5g)，价值区 [%.5g, %.5g]",
                                curr.closePrice(), curr.pocPrice(), curr.valPrice(), curr.vahPrice()));
            }
        }
        if (ac.isEnableVolumeSpike()
                && prev.volumeRatio() < cfg.getVolumeProfile().getVolumeSpikeRatio()
                && curr.volumeRatio() >= cfg.getVolumeProfile().getVolumeSpikeRatio()) {
            MarketDirection spikeDir = curr.closePrice() >= prev.closePrice() ? MarketDirection.BULLISH : MarketDirection.BEARISH;
            maybeEmit(out, curr, "VOLUME_SPIKE", "VOLUME", "MEDIUM",
                    spikeDir, alpharsixContext, alpharsixContext == MarketAlpharsix.HIGH_VOL_TREND,
                    curr.symbol() + " " + tfLbl + " 放量异动",
                    String.format(Locale.US, "当前量比 %.2fx >= %.1fx 均量，伴随价格 %.5g",
                            curr.volumeRatio(), cfg.getVolumeProfile().getVolumeSpikeRatio(), curr.closePrice()));
        }
    }

    private void evaluateResonanceAndOrderFlow(
            List<AlertSignal> out, IndicatorConfig.AlertConfig ac,
            IndicatorSnapshot prev, IndicatorSnapshot curr, OrderFlowBarSnapshot orderFlow,
            MarketAlpharsix alpharsixContext, MarketDirection alpharsixDir, String tfLbl
    ) {
        if (ac.isEnableAlpharsixResonance() && alpharsixContext == MarketAlpharsix.HIGH_VOL_TREND) {
            if (alpharsixDir == MarketDirection.BULLISH
                    && "BULL_ALIGNED".equals(curr.emaAlignment())
                    && curr.macdHist() > 0 && prev.macdHist() <= 0) {
                maybeEmit(out, curr, "ALPHARSIX_BULL_RESONANCE", "RESONANCE", "HIGH",
                        MarketDirection.BULLISH, alpharsixContext, true,
                        curr.symbol() + " " + tfLbl + " 趋势+指标多头共振",
                        String.format(Locale.US, "HIGH_VOL_TREND(多) + EMA多头排列 + MACD柱翻红，强势共振价 %.5g", curr.closePrice()));
            } else if (alpharsixDir == MarketDirection.BEARISH
                    && "BEAR_ALIGNED".equals(curr.emaAlignment())
                    && curr.macdHist() < 0 && prev.macdHist() >= 0) {
                maybeEmit(out, curr, "ALPHARSIX_BEAR_RESONANCE", "RESONANCE", "HIGH",
                        MarketDirection.BEARISH, alpharsixContext, true,
                        curr.symbol() + " " + tfLbl + " 趋势+指标空头共振",
                        String.format(Locale.US, "HIGH_VOL_TREND(空) + EMA空头排列 + MACD柱翻绿，强势共振价 %.5g", curr.closePrice()));
            }
        }
        if (ac.isEnableCapitalBomb() && orderFlow != null && orderFlow.hasBomb()) {
            boolean isBull = "BULLISH".equals(orderFlow.bombDirection());
            MarketDirection dir = isBull ? MarketDirection.BULLISH : MarketDirection.BEARISH;
            boolean aligned = isTrendAligned(alpharsixContext, alpharsixDir, dir);
            String sev = (orderFlow.bombIntensity() >= 2.8 || aligned) ? "HIGH" : "MEDIUM";
            maybeEmit(out, curr,
                    isBull ? "CAPITAL_BOMB_BULL" : "CAPITAL_BOMB_BEAR",
                    "ORDER_FLOW", sev, dir, alpharsixContext, aligned,
                    curr.symbol() + " " + tfLbl + (isBull ? " 多头资金炸弹" : " 空头资金炸弹"),
                    String.format(Locale.US, "%s [%s]，收盘 %.5g，CVD %.1f",
                            orderFlow.bombReason(), orderFlow.sourceMode(), curr.closePrice(), orderFlow.cvd()));
        }
    }

    private void evaluateKeyLevelBreakout(
            List<AlertSignal> out, IndicatorConfig.AlertConfig ac,
            IndicatorSnapshot prev, IndicatorSnapshot curr, KeyLevelsSnapshot prevKeyLevels,
            MarketAlpharsix alpharsixContext, MarketDirection alpharsixDir, String tfLbl
    ) {
        int minStr = ac.getKeyLevelMinStrength();
        KeyLevelZone brokenUp = null;
        KeyLevelZone brokenDown = null;
        for (KeyLevelZone zone : prevKeyLevels.confluenceZones()) {
            if (zone == null || zone.strength() < minStr) continue;
            if (prev.closePrice() <= zone.highPrice() && curr.closePrice() > zone.highPrice()) {
                if (brokenUp == null || zone.strength() > brokenUp.strength()) {
                    brokenUp = zone;
                }
            } else if (prev.closePrice() >= zone.lowPrice() && curr.closePrice() < zone.lowPrice()) {
                if (brokenDown == null || zone.strength() > brokenDown.strength()) {
                    brokenDown = zone;
                }
            }
        }
        if (brokenUp != null) {
            boolean aligned = isTrendAligned(alpharsixContext, alpharsixDir, MarketDirection.BULLISH);
            String sev = (aligned && brokenUp.strength() >= Math.min(100, minStr + 20)) ? "HIGH" : "MEDIUM";
            maybeEmit(out, curr, "KEY_LEVEL_BREAK_UP", "KEY_LEVEL", sev,
                    MarketDirection.BULLISH, alpharsixContext, aligned,
                    curr.symbol() + " " + tfLbl + " 向上突破强共振位",
                    String.format(Locale.US, "收盘 %.5g 突破强度 %d 共振带 [%.5g ~ %.5g] (%s)",
                            curr.closePrice(), brokenUp.strength(), brokenUp.lowPrice(), brokenUp.highPrice(), brokenUp.summary()));
        }
        if (brokenDown != null) {
            boolean aligned = isTrendAligned(alpharsixContext, alpharsixDir, MarketDirection.BEARISH);
            String sev = (aligned && brokenDown.strength() >= Math.min(100, minStr + 20)) ? "HIGH" : "MEDIUM";
            maybeEmit(out, curr, "KEY_LEVEL_BREAK_DOWN", "KEY_LEVEL", sev,
                    MarketDirection.BEARISH, alpharsixContext, aligned,
                    curr.symbol() + " " + tfLbl + " 向下跌破强共振位",
                    String.format(Locale.US, "收盘 %.5g 跌破强度 %d 共振带 [%.5g ~ %.5g] (%s)",
                            curr.closePrice(), brokenDown.strength(), brokenDown.lowPrice(), brokenDown.highPrice(), brokenDown.summary()));
        }
    }

    private void evaluateLiquiditySweep(
            List<AlertSignal> out, IndicatorSnapshot prev, IndicatorSnapshot curr,
            Bar closedBar, KeyLevelsSnapshot prevKeyLevels, OrderFlowBarSnapshot orderFlow,
            MarketAlpharsix alpharsixContext, MarketDirection alpharsixDir, String tfLbl
    ) {
        double barRange = Math.max(closedBar.high() - closedBar.low(), 1e-12);
        double upperWickRatio = (closedBar.high() - Math.max(closedBar.open(), closedBar.close())) / barRange;
        double lowerWickRatio = (Math.min(closedBar.open(), closedBar.close()) - closedBar.low()) / barRange;
        KeyLevelItem bearSweep = null;
        KeyLevelItem bullSweep = null;
        for (KeyLevelItem item : prevKeyLevels.sweepZones()) {
            if (item == null || !Double.isFinite(item.price())) continue;
            double lvl = item.price();
            if ("SWEEP_HIGH".equals(item.role()) && prev.closePrice() <= lvl && closedBar.high() > lvl && closedBar.close() < lvl && upperWickRatio >= 0.30) {
                if (bearSweep == null || item.weight() > bearSweep.weight()) {
                    bearSweep = item;
                }
            } else if ("SWEEP_LOW".equals(item.role()) && prev.closePrice() >= lvl && closedBar.low() < lvl && closedBar.close() > lvl && lowerWickRatio >= 0.30) {
                if (bullSweep == null || item.weight() > bullSweep.weight()) {
                    bullSweep = item;
                }
            }
        }
        boolean meanRev = alpharsixContext == MarketAlpharsix.HIGH_VOL_CHOP
                || alpharsixContext == MarketAlpharsix.LOW_VOL_RANGE;
        if (bearSweep != null) {
            boolean alignedBear = meanRev || alpharsixDir == MarketDirection.BEARISH;
            boolean ofConfirm = orderFlow != null && (orderFlow.barDelta() < 0
                    || "BEARISH".equals(orderFlow.bombDirection()));
            String sev = (ofConfirm || upperWickRatio >= 0.50 || alignedBear) ? "HIGH" : "MEDIUM";
            maybeEmit(out, curr, "LIQUIDITY_SWEEP_BEAR_REVERSAL", "KEY_LEVEL", sev,
                    MarketDirection.BEARISH, alpharsixContext, alignedBear,
                    curr.symbol() + " " + tfLbl + " 上方扫损假突破反转",
                    String.format(Locale.US, "上影刺穿 %s(%.5g) 最高 %.5g 后收回 %.5g (上影 %.0f%%)%s",
                            bearSweep.label(), bearSweep.price(), closedBar.high(), closedBar.close(),
                            upperWickRatio * 100.0, ofConfirm ? " · 订单流吸收确认" : ""));
        }
        if (bullSweep != null) {
            boolean alignedBull = meanRev || alpharsixDir == MarketDirection.BULLISH;
            boolean ofConfirm = orderFlow != null && (orderFlow.barDelta() > 0
                    || "BULLISH".equals(orderFlow.bombDirection()));
            String sev = (ofConfirm || lowerWickRatio >= 0.50 || alignedBull) ? "HIGH" : "MEDIUM";
            maybeEmit(out, curr, "LIQUIDITY_SWEEP_BULL_REVERSAL", "KEY_LEVEL", sev,
                    MarketDirection.BULLISH, alpharsixContext, alignedBull,
                    curr.symbol() + " " + tfLbl + " 下方扫损假跌破反转",
                    String.format(Locale.US, "下影刺穿 %s(%.5g) 最低 %.5g 后收回 %.5g (下影 %.0f%%)%s",
                            bullSweep.label(), bullSweep.price(), closedBar.low(), closedBar.close(),
                            lowerWickRatio * 100.0, ofConfirm ? " · 订单流吸收确认" : ""));
        }
    }

    private boolean isTrendAligned(MarketAlpharsix alpharsix, MarketDirection alpharsixDir, MarketDirection signalDir) {
        return (alpharsix == MarketAlpharsix.HIGH_VOL_TREND || alpharsix == MarketAlpharsix.NORMAL_MOMENTUM)
                && alpharsixDir == signalDir;
    }

    private void maybeEmit(
            List<AlertSignal> out,
            IndicatorSnapshot curr,
            String alertType,
            String category,
            String severity,
            MarketDirection direction,
            MarketAlpharsix alpharsixContext,
            boolean alpharsixAligned,
            String title,
            String message
    ) {
        if (severityRank(severity) < minSeverityRank) {
            return;
        }
        String cooldownKey = curr.symbol() + "|" + curr.timeframe().name() + "|" + alertType;
        long cooldownMs = cfg.getAlerts().getCooldownSec() * 1000L;
        Long prevTs = lastFiredUtcMs.get(cooldownKey);
        if (prevTs != null && (curr.utcTimestampMs() - prevTs) < cooldownMs) {
            return;
        }
        lastFiredUtcMs.put(cooldownKey, curr.utcTimestampMs());
        String id = curr.symbol() + "_" + curr.timeframe().name() + "_" + alertType + "_" + curr.utcTimestampMs();
        out.add(new AlertSignal(
                id,
                curr.symbol(),
                curr.timeframe(),
                curr.utcTimestampMs(),
                alertType,
                category,
                severity,
                direction,
                curr.closePrice(),
                alpharsixContext,
                alpharsixAligned,
                title,
                message
        ));
    }

    private static int severityRank(String severity) {
        if (severity == null) return 0;
        return switch (severity.trim().toUpperCase(Locale.ROOT)) {
            case "HIGH" -> 2;
            case "MEDIUM" -> 1;
            default -> 0;
        };
    }
}
