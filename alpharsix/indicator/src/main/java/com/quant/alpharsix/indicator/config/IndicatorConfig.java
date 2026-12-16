package com.quant.alpharsix.indicator.config;

import java.util.ArrayList;
import java.util.List;

/**
 * Externalized configuration for the pure Java 25 technical indicator & real-time alert engine.
 * Loaded from config/indicators-default.yaml.
 */
public final class IndicatorConfig {
    private boolean enabled = true;
    private EmaConfig ema = new EmaConfig();
    private MacdConfig macd = new MacdConfig();
    private RsiConfig rsi = new RsiConfig();
    private KdjConfig kdj = new KdjConfig();
    private BollConfig boll = new BollConfig();
    private VolumeProfileConfig volumeProfile = new VolumeProfileConfig();
    private KeyLevelsConfig keyLevels = new KeyLevelsConfig();
    private OrderFlowConfig orderFlow = new OrderFlowConfig();
    private AlertConfig alerts = new AlertConfig();

    public static IndicatorConfig defaults() {
        return new IndicatorConfig();
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public EmaConfig getEma() { return ema; }
    public void setEma(EmaConfig ema) { this.ema = ema != null ? ema : new EmaConfig(); }
    public MacdConfig getMacd() { return macd; }
    public void setMacd(MacdConfig macd) { this.macd = macd != null ? macd : new MacdConfig(); }
    public RsiConfig getRsi() { return rsi; }
    public void setRsi(RsiConfig rsi) { this.rsi = rsi != null ? rsi : new RsiConfig(); }
    public KdjConfig getKdj() { return kdj; }
    public void setKdj(KdjConfig kdj) { this.kdj = kdj != null ? kdj : new KdjConfig(); }
    public BollConfig getBoll() { return boll; }
    public void setBoll(BollConfig boll) { this.boll = boll != null ? boll : new BollConfig(); }
    public VolumeProfileConfig getVolumeProfile() { return volumeProfile; }
    public void setVolumeProfile(VolumeProfileConfig volumeProfile) { this.volumeProfile = volumeProfile != null ? volumeProfile : new VolumeProfileConfig(); }
    public KeyLevelsConfig getKeyLevels() { return keyLevels; }
    public void setKeyLevels(KeyLevelsConfig keyLevels) { this.keyLevels = keyLevels != null ? keyLevels : new KeyLevelsConfig(); }
    public OrderFlowConfig getOrderFlow() { return orderFlow; }
    public void setOrderFlow(OrderFlowConfig orderFlow) { this.orderFlow = orderFlow != null ? orderFlow : new OrderFlowConfig(); }
    public AlertConfig getAlerts() { return alerts; }
    public void setAlerts(AlertConfig alerts) { this.alerts = alerts != null ? alerts : new AlertConfig(); }

    public static final class EmaConfig {
        private int fastPeriod = 9;
        private int midPeriod = 21;
        private int slowPeriod = 55;
        private int trendPeriod = 200;

        public int getFastPeriod() { return fastPeriod; }
        public void setFastPeriod(int fastPeriod) { this.fastPeriod = Math.max(2, fastPeriod); }
        public int getMidPeriod() { return midPeriod; }
        public void setMidPeriod(int midPeriod) { this.midPeriod = Math.max(3, midPeriod); }
        public int getSlowPeriod() { return slowPeriod; }
        public void setSlowPeriod(int slowPeriod) { this.slowPeriod = Math.max(5, slowPeriod); }
        public int getTrendPeriod() { return trendPeriod; }
        public void setTrendPeriod(int trendPeriod) { this.trendPeriod = Math.max(10, trendPeriod); }
    }

    public static final class MacdConfig {
        private int fastPeriod = 12;
        private int slowPeriod = 26;
        private int signalPeriod = 9;

        public int getFastPeriod() { return fastPeriod; }
        public void setFastPeriod(int fastPeriod) { this.fastPeriod = Math.max(2, fastPeriod); }
        public int getSlowPeriod() { return slowPeriod; }
        public void setSlowPeriod(int slowPeriod) { this.slowPeriod = Math.max(3, slowPeriod); }
        public int getSignalPeriod() { return signalPeriod; }
        public void setSignalPeriod(int signalPeriod) { this.signalPeriod = Math.max(2, signalPeriod); }
    }

    public static final class RsiConfig {
        private int period = 14;
        private double overbought = 70.0;
        private double oversold = 30.0;
        private double extremeOverbought = 80.0;
        private double extremeOversold = 20.0;

        public int getPeriod() { return period; }
        public void setPeriod(int period) { this.period = Math.max(2, period); }
        public double getOverbought() { return overbought; }
        public void setOverbought(double overbought) { this.overbought = overbought; }
        public double getOversold() { return oversold; }
        public void setOversold(double oversold) { this.oversold = oversold; }
        public double getExtremeOverbought() { return extremeOverbought; }
        public void setExtremeOverbought(double extremeOverbought) { this.extremeOverbought = extremeOverbought; }
        public double getExtremeOversold() { return extremeOversold; }
        public void setExtremeOversold(double extremeOversold) { this.extremeOversold = extremeOversold; }
    }

    public static final class KdjConfig {
        private int period = 9;
        private int kSmooth = 3;
        private int dSmooth = 3;
        private double overbought = 80.0;
        private double oversold = 20.0;

        public int getPeriod() { return period; }
        public void setPeriod(int period) { this.period = Math.max(2, period); }
        public int getKSmooth() { return kSmooth; }
        public void setKSmooth(int kSmooth) { this.kSmooth = Math.max(1, kSmooth); }
        public int getDSmooth() { return dSmooth; }
        public void setDSmooth(int dSmooth) { this.dSmooth = Math.max(1, dSmooth); }
        public double getOverbought() { return overbought; }
        public void setOverbought(double overbought) { this.overbought = overbought; }
        public double getOversold() { return oversold; }
        public void setOversold(double oversold) { this.oversold = oversold; }
    }

    public static final class BollConfig {
        private int period = 20;
        private double stdDevMultiplier = 2.0;
        private boolean relativeSqueeze = true;
        private double squeezePercentile = 0.15;
        public boolean isRelativeSqueeze() { return relativeSqueeze; }
        public void setRelativeSqueeze(boolean value) { relativeSqueeze = value; }
        public double getSqueezePercentile() { return squeezePercentile; }
        public void setSqueezePercentile(double value) {
            if (!(value > 0 && value <= 1)) throw new IllegalArgumentException("Invalid squeeze percentile");
            squeezePercentile = value;
        }
        private double squeezeWidthPct = 0.35;

        public int getPeriod() { return period; }
        public void setPeriod(int period) { this.period = Math.max(5, period); }
        public double getStdDevMultiplier() { return stdDevMultiplier; }
        public void setStdDevMultiplier(double stdDevMultiplier) { this.stdDevMultiplier = Math.max(0.5, stdDevMultiplier); }
        public double getSqueezeWidthPct() { return squeezeWidthPct; }
        public void setSqueezeWidthPct(double squeezeWidthPct) { this.squeezeWidthPct = Math.max(0.05, squeezeWidthPct); }
    }

    public static final class VolumeProfileConfig {
        private int lookbackBars = 120;
        private int binCount = 28;
        private double valueAreaRatio = 0.70;
        private double volumeSpikeRatio = 2.0;

        public int getLookbackBars() { return lookbackBars; }
        public void setLookbackBars(int lookbackBars) { this.lookbackBars = Math.max(20, lookbackBars); }
        public int getBinCount() { return binCount; }
        public void setBinCount(int binCount) { this.binCount = Math.max(8, Math.min(80, binCount)); }
        public double getValueAreaRatio() { return valueAreaRatio; }
        public void setValueAreaRatio(double valueAreaRatio) { this.valueAreaRatio = Math.max(0.5, Math.min(0.95, valueAreaRatio)); }
        public double getVolumeSpikeRatio() { return volumeSpikeRatio; }
        public void setVolumeSpikeRatio(double volumeSpikeRatio) { this.volumeSpikeRatio = Math.max(1.2, volumeSpikeRatio); }
    }

    public static final class KeyLevelsConfig {
        private boolean enabled = true;
        private double clusterAtrFraction = 0.22;
        private double sweepToleranceAtrFraction = 0.16;
        private int swingLookbackBars = 48;
        private double maxDisplayDistanceAtr = 6.0;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public double getClusterAtrFraction() { return clusterAtrFraction; }
        public void setClusterAtrFraction(double clusterAtrFraction) { this.clusterAtrFraction = Math.max(0.05, Math.min(1.0, clusterAtrFraction)); }
        public double getSweepToleranceAtrFraction() { return sweepToleranceAtrFraction; }
        public void setSweepToleranceAtrFraction(double sweepToleranceAtrFraction) { this.sweepToleranceAtrFraction = Math.max(0.04, Math.min(0.6, sweepToleranceAtrFraction)); }
        public int getSwingLookbackBars() { return swingLookbackBars; }
        public void setSwingLookbackBars(int swingLookbackBars) { this.swingLookbackBars = Math.max(12, Math.min(200, swingLookbackBars)); }
        public double getMaxDisplayDistanceAtr() { return maxDisplayDistanceAtr; }
        public void setMaxDisplayDistanceAtr(double maxDisplayDistanceAtr) { this.maxDisplayDistanceAtr = Math.max(1.5, Math.min(20.0, maxDisplayDistanceAtr)); }
    }

    public static final class OrderFlowConfig {
        private boolean enabled = true;
        private double bombVolumeRatio = 2.6;
        private double bombRangeAtrRatio = 1.65;
        private double bombMinBodyRatio = 0.45;
        private double absorptionWickRatio = 0.55;
        private int maxStoredAlerts = 2000;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public double getBombVolumeRatio() { return bombVolumeRatio; }
        public void setBombVolumeRatio(double bombVolumeRatio) { this.bombVolumeRatio = Math.max(1.3, bombVolumeRatio); }
        public double getBombRangeAtrRatio() { return bombRangeAtrRatio; }
        public void setBombRangeAtrRatio(double bombRangeAtrRatio) { this.bombRangeAtrRatio = Math.max(1.1, bombRangeAtrRatio); }
        public double getBombMinBodyRatio() { return bombMinBodyRatio; }
        public void setBombMinBodyRatio(double bombMinBodyRatio) { this.bombMinBodyRatio = Math.max(0.15, Math.min(0.95, bombMinBodyRatio)); }
        public double getAbsorptionWickRatio() { return absorptionWickRatio; }
        public void setAbsorptionWickRatio(double absorptionWickRatio) { this.absorptionWickRatio = Math.max(0.35, Math.min(0.90, absorptionWickRatio)); }
        public int getMaxStoredAlerts() { return maxStoredAlerts; }
        public void setMaxStoredAlerts(int maxStoredAlerts) { this.maxStoredAlerts = Math.max(100, maxStoredAlerts); }
    }

    public static final class AlertConfig {
        private boolean enabled = true;
        private int cooldownSec = 300;
        private String minSeverity = "INFO";
        private List<String> monitoredSymbols = new ArrayList<>();
        private List<String> monitoredTimeframes = new ArrayList<>(List.of("MICRO", "M5", "M15", "M30", "H1", "H4"));
        private boolean enableEmaCross = true;
        private boolean enableMacdCross = true;
        private boolean enableRsiExtreme = true;
        private boolean enableKdjCross = true;
        private boolean enableBollBreakout = true;
        private boolean enableBollSqueeze = true;
        private boolean enablePocBreakout = true;
        private boolean enableVolumeSpike = true;
        private boolean enableAlpharsixResonance = true;
        private boolean enableCapitalBomb = true;
        private boolean enableKeyLevelBreakout = true;
        private boolean enableLiquiditySweep = true;
        private int keyLevelMinStrength = 45;
        private boolean quietHoursEnabled = false;
        private int quietHoursStartBjt = 1;
        private int quietHoursEndBjt = 7;
        private boolean quietHoursAllowHigh = true;
        private boolean webhookEnabled = false;
        private String webhookUrl = "";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getCooldownSec() { return cooldownSec; }
        public void setCooldownSec(int cooldownSec) { this.cooldownSec = Math.max(0, cooldownSec); }
        public String getMinSeverity() { return minSeverity; }
        public void setMinSeverity(String minSeverity) {
            if (minSeverity == null || minSeverity.isBlank()) {
                this.minSeverity = "INFO";
            } else {
                String norm = minSeverity.trim().toUpperCase(java.util.Locale.ROOT);
                this.minSeverity = ("HIGH".equals(norm) || "MEDIUM".equals(norm)) ? norm : "INFO";
            }
        }
        public List<String> getMonitoredSymbols() { return monitoredSymbols; }
        public void setMonitoredSymbols(List<String> monitoredSymbols) {
            List<String> cleaned = new ArrayList<>();
            if (monitoredSymbols != null) {
                for (String sym : monitoredSymbols) {
                    if (sym != null && !sym.isBlank()) {
                        String norm = sym.trim().toUpperCase(java.util.Locale.ROOT);
                        if (!cleaned.contains(norm)) {
                            cleaned.add(norm);
                        }
                    }
                }
            }
            this.monitoredSymbols = cleaned;
        }
        public boolean isSymbolMonitored(String symbol) {
            if (symbol == null || symbol.isBlank()) return false;
            if (monitoredSymbols == null || monitoredSymbols.isEmpty()) return true;
            return monitoredSymbols.contains(symbol.trim().toUpperCase(java.util.Locale.ROOT));
        }
        public List<String> getMonitoredTimeframes() { return monitoredTimeframes; }
        public void setMonitoredTimeframes(List<String> monitoredTimeframes) {
            this.monitoredTimeframes = monitoredTimeframes != null ? new ArrayList<>(monitoredTimeframes) : new ArrayList<>();
        }
        public boolean isEnableEmaCross() { return enableEmaCross; }
        public void setEnableEmaCross(boolean enableEmaCross) { this.enableEmaCross = enableEmaCross; }
        public boolean isEnableMacdCross() { return enableMacdCross; }
        public void setEnableMacdCross(boolean enableMacdCross) { this.enableMacdCross = enableMacdCross; }
        public boolean isEnableRsiExtreme() { return enableRsiExtreme; }
        public void setEnableRsiExtreme(boolean enableRsiExtreme) { this.enableRsiExtreme = enableRsiExtreme; }
        public boolean isEnableKdjCross() { return enableKdjCross; }
        public void setEnableKdjCross(boolean enableKdjCross) { this.enableKdjCross = enableKdjCross; }
        public boolean isEnableBollBreakout() { return enableBollBreakout; }
        public void setEnableBollBreakout(boolean enableBollBreakout) { this.enableBollBreakout = enableBollBreakout; }
        public boolean isEnableBollSqueeze() { return enableBollSqueeze; }
        public void setEnableBollSqueeze(boolean enableBollSqueeze) { this.enableBollSqueeze = enableBollSqueeze; }
        public boolean isEnablePocBreakout() { return enablePocBreakout; }
        public void setEnablePocBreakout(boolean enablePocBreakout) { this.enablePocBreakout = enablePocBreakout; }
        public boolean isEnableVolumeSpike() { return enableVolumeSpike; }
        public void setEnableVolumeSpike(boolean enableVolumeSpike) { this.enableVolumeSpike = enableVolumeSpike; }
        public boolean isEnableAlpharsixResonance() { return enableAlpharsixResonance; }
        public void setEnableAlpharsixResonance(boolean enableAlpharsixResonance) { this.enableAlpharsixResonance = enableAlpharsixResonance; }
        public boolean isEnableCapitalBomb() { return enableCapitalBomb; }
        public void setEnableCapitalBomb(boolean enableCapitalBomb) { this.enableCapitalBomb = enableCapitalBomb; }
        public boolean isEnableKeyLevelBreakout() { return enableKeyLevelBreakout; }
        public void setEnableKeyLevelBreakout(boolean enableKeyLevelBreakout) { this.enableKeyLevelBreakout = enableKeyLevelBreakout; }
        public boolean isEnableLiquiditySweep() { return enableLiquiditySweep; }
        public void setEnableLiquiditySweep(boolean enableLiquiditySweep) { this.enableLiquiditySweep = enableLiquiditySweep; }
        public int getKeyLevelMinStrength() { return keyLevelMinStrength; }
        public void setKeyLevelMinStrength(int keyLevelMinStrength) { this.keyLevelMinStrength = Math.max(0, Math.min(100, keyLevelMinStrength)); }
        public boolean isQuietHoursEnabled() { return quietHoursEnabled; }
        public void setQuietHoursEnabled(boolean quietHoursEnabled) { this.quietHoursEnabled = quietHoursEnabled; }
        public int getQuietHoursStartBjt() { return quietHoursStartBjt; }
        public void setQuietHoursStartBjt(int quietHoursStartBjt) { this.quietHoursStartBjt = Math.max(0, Math.min(23, quietHoursStartBjt)); }
        public int getQuietHoursEndBjt() { return quietHoursEndBjt; }
        public void setQuietHoursEndBjt(int quietHoursEndBjt) { this.quietHoursEndBjt = Math.max(0, Math.min(23, quietHoursEndBjt)); }
        public boolean isQuietHoursAllowHigh() { return quietHoursAllowHigh; }
        public void setQuietHoursAllowHigh(boolean quietHoursAllowHigh) { this.quietHoursAllowHigh = quietHoursAllowHigh; }
        public boolean isWebhookEnabled() { return webhookEnabled; }
        public void setWebhookEnabled(boolean webhookEnabled) { this.webhookEnabled = webhookEnabled; }
        public String getWebhookUrl() { return webhookUrl; }
        public void setWebhookUrl(String webhookUrl) { this.webhookUrl = webhookUrl != null ? webhookUrl : ""; }
    }
}
