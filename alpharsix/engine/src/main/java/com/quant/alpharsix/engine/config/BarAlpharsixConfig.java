package com.quant.alpharsix.engine.config;

public class BarAlpharsixConfig {
    private int warmupBars = 20;
    private int minDwellBars = 1;
    private int intradayVolPctWindow = 100;
    private int macroVolPctWindow = 60;
    private boolean enableIntradayProvisionalUpdate = true;

    private double trendEnterAtrRatio = 1.25;
    private double trendEnterVolPct = 0.80;
    private double trendEnterEr10 = 0.42;
    private double trendEnterChopMax = 45.0;

    private double bulldozerEnterAtrRatio = 1.00;
    private double bulldozerEnterEr10 = 0.60;
    private double bulldozerEnterChopMax = 35.0;

    private double trendConfirmAdxStrong = 28.0;
    private double trendConfirmAdxAccel = 20.0;
    private double trendDonchianUpper = 0.80;
    private double trendDonchianLower = 0.20;

    private double trendHoldAtrRatio = 0.95;
    private double trendHoldVolPct = 0.65;
    private double trendHoldEr10 = 0.30;
    private double trendHoldAdxMin = 18.0;

    private double chopEnterAtrRatio = 1.25;
    private double chopEnterVolPct = 0.80;
    private double chopEnterChopMin = 58.0;
    private double chopEnterEr10Max = 0.25;
    private double chopEnterWickRatioMin = 0.50;
    private double chopPos10Upper = 0.75;
    private double chopPos10Lower = 0.25;

    private double chopHoldAtrRatio = 1.05;
    private double chopHoldVolPct = 0.65;
    private double chopHoldChopMin = 50.0;
    private double chopHoldEr10Max = 0.34;

    private double rangeEnterAtrRatioMax = 0.78;
    private double rangeEnterVolPctMax = 0.20;
    private double rangeEnterAdxMax = 18.0;
    private double rangeEnterEr10Max = 0.32;

    private double rangeHoldAtrRatioMax = 0.92;
    private double rangeHoldVolPctMax = 0.30;
    private double rangeHoldAdxMax = 22.0;

    private double normalDiDiffMin = 4.0;

    private double rangeHoldEr10Max = 0.40;

    public BarAlpharsixConfig copy() {
        BarAlpharsixConfig c = new BarAlpharsixConfig();
        c.warmupBars = this.warmupBars;
        c.minDwellBars = this.minDwellBars;
        c.intradayVolPctWindow = this.intradayVolPctWindow;
        c.macroVolPctWindow = this.macroVolPctWindow;
        c.enableIntradayProvisionalUpdate = this.enableIntradayProvisionalUpdate;
        c.trendEnterAtrRatio = this.trendEnterAtrRatio;
        c.trendEnterVolPct = this.trendEnterVolPct;
        c.trendEnterEr10 = this.trendEnterEr10;
        c.trendEnterChopMax = this.trendEnterChopMax;
        c.bulldozerEnterAtrRatio = this.bulldozerEnterAtrRatio;
        c.bulldozerEnterEr10 = this.bulldozerEnterEr10;
        c.bulldozerEnterChopMax = this.bulldozerEnterChopMax;
        c.trendConfirmAdxStrong = this.trendConfirmAdxStrong;
        c.trendConfirmAdxAccel = this.trendConfirmAdxAccel;
        c.trendDonchianUpper = this.trendDonchianUpper;
        c.trendDonchianLower = this.trendDonchianLower;
        c.trendHoldAtrRatio = this.trendHoldAtrRatio;
        c.trendHoldVolPct = this.trendHoldVolPct;
        c.trendHoldEr10 = this.trendHoldEr10;
        c.trendHoldAdxMin = this.trendHoldAdxMin;
        c.chopEnterAtrRatio = this.chopEnterAtrRatio;
        c.chopEnterVolPct = this.chopEnterVolPct;
        c.chopEnterChopMin = this.chopEnterChopMin;
        c.chopEnterEr10Max = this.chopEnterEr10Max;
        c.chopEnterWickRatioMin = this.chopEnterWickRatioMin;
        c.chopPos10Upper = this.chopPos10Upper;
        c.chopPos10Lower = this.chopPos10Lower;
        c.chopHoldAtrRatio = this.chopHoldAtrRatio;
        c.chopHoldVolPct = this.chopHoldVolPct;
        c.chopHoldChopMin = this.chopHoldChopMin;
        c.chopHoldEr10Max = this.chopHoldEr10Max;
        c.rangeEnterAtrRatioMax = this.rangeEnterAtrRatioMax;
        c.rangeEnterVolPctMax = this.rangeEnterVolPctMax;
        c.rangeEnterAdxMax = this.rangeEnterAdxMax;
        c.rangeEnterEr10Max = this.rangeEnterEr10Max;
        c.rangeHoldAtrRatioMax = this.rangeHoldAtrRatioMax;
        c.rangeHoldVolPctMax = this.rangeHoldVolPctMax;
        c.rangeHoldAdxMax = this.rangeHoldAdxMax;
        c.normalDiDiffMin = this.normalDiDiffMin;
        c.rangeHoldEr10Max = this.rangeHoldEr10Max;
        return c;
    }

    public int getWarmupBars() { return warmupBars; }
    public void setWarmupBars(int warmupBars) { this.warmupBars = warmupBars; }
    public int getMinDwellBars() { return minDwellBars; }
    public void setMinDwellBars(int minDwellBars) { this.minDwellBars = minDwellBars; }
    public int getIntradayVolPctWindow() { return intradayVolPctWindow; }
    public void setIntradayVolPctWindow(int intradayVolPctWindow) { this.intradayVolPctWindow = intradayVolPctWindow; }
    public int getMacroVolPctWindow() { return macroVolPctWindow; }
    public void setMacroVolPctWindow(int macroVolPctWindow) { this.macroVolPctWindow = macroVolPctWindow; }
    public boolean isEnableIntradayProvisionalUpdate() { return enableIntradayProvisionalUpdate; }
    public void setEnableIntradayProvisionalUpdate(boolean enableIntradayProvisionalUpdate) { this.enableIntradayProvisionalUpdate = enableIntradayProvisionalUpdate; }
    public double getTrendEnterAtrRatio() { return trendEnterAtrRatio; }
    public void setTrendEnterAtrRatio(double trendEnterAtrRatio) { this.trendEnterAtrRatio = trendEnterAtrRatio; }
    public double getTrendEnterVolPct() { return trendEnterVolPct; }
    public void setTrendEnterVolPct(double trendEnterVolPct) { this.trendEnterVolPct = trendEnterVolPct; }
    public double getTrendEnterEr10() { return trendEnterEr10; }
    public void setTrendEnterEr10(double trendEnterEr10) { this.trendEnterEr10 = trendEnterEr10; }
    public double getTrendEnterChopMax() { return trendEnterChopMax; }
    public void setTrendEnterChopMax(double trendEnterChopMax) { this.trendEnterChopMax = trendEnterChopMax; }
    public double getBulldozerEnterAtrRatio() { return bulldozerEnterAtrRatio; }
    public void setBulldozerEnterAtrRatio(double bulldozerEnterAtrRatio) { this.bulldozerEnterAtrRatio = bulldozerEnterAtrRatio; }
    public double getBulldozerEnterEr10() { return bulldozerEnterEr10; }
    public void setBulldozerEnterEr10(double bulldozerEnterEr10) { this.bulldozerEnterEr10 = bulldozerEnterEr10; }
    public double getBulldozerEnterChopMax() { return bulldozerEnterChopMax; }
    public void setBulldozerEnterChopMax(double bulldozerEnterChopMax) { this.bulldozerEnterChopMax = bulldozerEnterChopMax; }
    public double getTrendConfirmAdxStrong() { return trendConfirmAdxStrong; }
    public void setTrendConfirmAdxStrong(double trendConfirmAdxStrong) { this.trendConfirmAdxStrong = trendConfirmAdxStrong; }
    public double getTrendConfirmAdxAccel() { return trendConfirmAdxAccel; }
    public void setTrendConfirmAdxAccel(double trendConfirmAdxAccel) { this.trendConfirmAdxAccel = trendConfirmAdxAccel; }
    public double getTrendDonchianUpper() { return trendDonchianUpper; }
    public void setTrendDonchianUpper(double trendDonchianUpper) { this.trendDonchianUpper = trendDonchianUpper; }
    public double getTrendDonchianLower() { return trendDonchianLower; }
    public void setTrendDonchianLower(double trendDonchianLower) { this.trendDonchianLower = trendDonchianLower; }
    public double getTrendHoldAtrRatio() { return trendHoldAtrRatio; }
    public void setTrendHoldAtrRatio(double trendHoldAtrRatio) { this.trendHoldAtrRatio = trendHoldAtrRatio; }
    public double getTrendHoldVolPct() { return trendHoldVolPct; }
    public void setTrendHoldVolPct(double trendHoldVolPct) { this.trendHoldVolPct = trendHoldVolPct; }
    public double getTrendHoldEr10() { return trendHoldEr10; }
    public void setTrendHoldEr10(double trendHoldEr10) { this.trendHoldEr10 = trendHoldEr10; }
    public double getTrendHoldAdxMin() { return trendHoldAdxMin; }
    public void setTrendHoldAdxMin(double trendHoldAdxMin) { this.trendHoldAdxMin = trendHoldAdxMin; }
    public double getChopEnterAtrRatio() { return chopEnterAtrRatio; }
    public void setChopEnterAtrRatio(double chopEnterAtrRatio) { this.chopEnterAtrRatio = chopEnterAtrRatio; }
    public double getChopEnterVolPct() { return chopEnterVolPct; }
    public void setChopEnterVolPct(double chopEnterVolPct) { this.chopEnterVolPct = chopEnterVolPct; }
    public double getChopEnterChopMin() { return chopEnterChopMin; }
    public void setChopEnterChopMin(double chopEnterChopMin) { this.chopEnterChopMin = chopEnterChopMin; }
    public double getChopEnterEr10Max() { return chopEnterEr10Max; }
    public void setChopEnterEr10Max(double chopEnterEr10Max) { this.chopEnterEr10Max = chopEnterEr10Max; }
    public double getChopEnterWickRatioMin() { return chopEnterWickRatioMin; }
    public void setChopEnterWickRatioMin(double chopEnterWickRatioMin) { this.chopEnterWickRatioMin = chopEnterWickRatioMin; }
    public double getChopPos10Upper() { return chopPos10Upper; }
    public void setChopPos10Upper(double chopPos10Upper) { this.chopPos10Upper = chopPos10Upper; }
    public double getChopPos10Lower() { return chopPos10Lower; }
    public void setChopPos10Lower(double chopPos10Lower) { this.chopPos10Lower = chopPos10Lower; }
    public double getChopHoldAtrRatio() { return chopHoldAtrRatio; }
    public void setChopHoldAtrRatio(double chopHoldAtrRatio) { this.chopHoldAtrRatio = chopHoldAtrRatio; }
    public double getChopHoldVolPct() { return chopHoldVolPct; }
    public void setChopHoldVolPct(double chopHoldVolPct) { this.chopHoldVolPct = chopHoldVolPct; }
    public double getChopHoldChopMin() { return chopHoldChopMin; }
    public void setChopHoldChopMin(double chopHoldChopMin) { this.chopHoldChopMin = chopHoldChopMin; }
    public double getChopHoldEr10Max() { return chopHoldEr10Max; }
    public void setChopHoldEr10Max(double chopHoldEr10Max) { this.chopHoldEr10Max = chopHoldEr10Max; }
    public double getRangeEnterAtrRatioMax() { return rangeEnterAtrRatioMax; }
    public void setRangeEnterAtrRatioMax(double rangeEnterAtrRatioMax) { this.rangeEnterAtrRatioMax = rangeEnterAtrRatioMax; }
    public double getRangeEnterVolPctMax() { return rangeEnterVolPctMax; }
    public void setRangeEnterVolPctMax(double rangeEnterVolPctMax) { this.rangeEnterVolPctMax = rangeEnterVolPctMax; }
    public double getRangeEnterAdxMax() { return rangeEnterAdxMax; }
    public void setRangeEnterAdxMax(double rangeEnterAdxMax) { this.rangeEnterAdxMax = rangeEnterAdxMax; }
    public double getRangeEnterEr10Max() { return rangeEnterEr10Max; }
    public void setRangeEnterEr10Max(double rangeEnterEr10Max) { this.rangeEnterEr10Max = rangeEnterEr10Max; }
    public double getRangeHoldAtrRatioMax() { return rangeHoldAtrRatioMax; }
    public void setRangeHoldAtrRatioMax(double rangeHoldAtrRatioMax) { this.rangeHoldAtrRatioMax = rangeHoldAtrRatioMax; }
    public double getRangeHoldVolPctMax() { return rangeHoldVolPctMax; }
    public void setRangeHoldVolPctMax(double rangeHoldVolPctMax) { this.rangeHoldVolPctMax = rangeHoldVolPctMax; }
    public double getRangeHoldAdxMax() { return rangeHoldAdxMax; }
    public void setRangeHoldAdxMax(double rangeHoldAdxMax) { this.rangeHoldAdxMax = rangeHoldAdxMax; }
    public double getNormalDiDiffMin() { return normalDiDiffMin; }
    public void setNormalDiDiffMin(double normalDiDiffMin) { this.normalDiDiffMin = normalDiDiffMin; }
    public double getRangeHoldEr10Max() { return rangeHoldEr10Max; }
    public void setRangeHoldEr10Max(double value) { this.rangeHoldEr10Max = value; }
}
