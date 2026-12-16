package com.quant.alpharsix.engine.config;

public class MicroAlpharsixConfig {
    private int warmupMinutes = 60;
    private int warmupM1Bars = 60;
    private double h1AtrFloorAlpha = 0.50;
    private int minDwellSec = 60;
    private int haltExitDebounceSec = 15;
    private double spreadRatioHaltEnter = 2.50;
    private double spreadRatioHaltExit = 1.80;
    private double maxSpreadExitFactor = 0.85;

    private int bocpdStepSec = 5;
    private double bocpdMu0 = 0.0;
    private double bocpdKappa0 = 0.1;
    private double bocpdAlpha0 = 1.0;
    private double bocpdBeta0 = 0.5;
    private double bocpdHazardLambda = 60.0;
    private int bocpdMaxRunLength = 120;

    private double trendEnterAtrRatio = 1.50;
    private double trendEnterMicroRatio = 2.00;
    private double trendEnterBocpdProb = 0.65;
    private double trendEnterVolPct = 0.85;
    private double trendEnterEr30s = 0.52;
    private double trendEnterEr5m = 0.35;
    private double trendEnterTickZ = 1.00;
    private double trendEnterPullbackMax = 0.25;
    private double trendEnterPos15mUpper = 0.80;
    private double trendEnterPos15mLower = 0.20;

    private double chopEnterAtrRatio = 1.35;
    private double chopEnterMicroRatio = 1.80;
    private double chopEnterVolPct = 0.80;
    private double chopEnterEr30sMax = 0.24;
    private double chopEnterFlipRateMin = 0.58;
    private double chopEnterEr5mMax = 0.28;
    private double chopPos3mUpper = 0.75;
    private double chopPos3mLower = 0.25;

    private double rangeEnterAtrRatioMax = 0.75;
    private double rangeEnterVolPctMax = 0.20;
    private double rangeEnterMicroRatioMax = 0.85;
    private double rangeEnterEr5mMax = 0.30;

    private double trendHoldAtrRatio = 1.20;
    private double trendHoldMicroRatio = 1.40;
    private double trendHoldVolPct = 0.75;
    private double trendHoldEr30s = 0.36;
    private double trendHoldPullbackMax = 0.45;

    private double chopHoldAtrRatio = 1.15;
    private double chopHoldMicroRatio = 1.30;
    private double chopHoldEr30sMax = 0.34;
    private double chopHoldFlipRateMin = 0.50;

    private double rangeHoldAtrRatioMax = 0.90;
    private double rangeHoldVolPctMax = 0.25;
    private double rangeHoldEr5mMax = 0.38;

    private double rangeHoldMicroRatioMax = 0.95;

    public MicroAlpharsixConfig copy() {
        MicroAlpharsixConfig c = new MicroAlpharsixConfig();
        c.warmupMinutes = this.warmupMinutes;
        c.warmupM1Bars = this.warmupM1Bars;
        c.h1AtrFloorAlpha = this.h1AtrFloorAlpha;
        c.minDwellSec = this.minDwellSec;
        c.haltExitDebounceSec = this.haltExitDebounceSec;
        c.spreadRatioHaltEnter = this.spreadRatioHaltEnter;
        c.spreadRatioHaltExit = this.spreadRatioHaltExit;
        c.maxSpreadExitFactor = this.maxSpreadExitFactor;
        c.bocpdStepSec = this.bocpdStepSec;
        c.bocpdMu0 = this.bocpdMu0;
        c.bocpdKappa0 = this.bocpdKappa0;
        c.bocpdAlpha0 = this.bocpdAlpha0;
        c.bocpdBeta0 = this.bocpdBeta0;
        c.bocpdHazardLambda = this.bocpdHazardLambda;
        c.bocpdMaxRunLength = this.bocpdMaxRunLength;
        c.trendEnterAtrRatio = this.trendEnterAtrRatio;
        c.trendEnterMicroRatio = this.trendEnterMicroRatio;
        c.trendEnterBocpdProb = this.trendEnterBocpdProb;
        c.trendEnterVolPct = this.trendEnterVolPct;
        c.trendEnterEr30s = this.trendEnterEr30s;
        c.trendEnterEr5m = this.trendEnterEr5m;
        c.trendEnterTickZ = this.trendEnterTickZ;
        c.trendEnterPullbackMax = this.trendEnterPullbackMax;
        c.trendEnterPos15mUpper = this.trendEnterPos15mUpper;
        c.trendEnterPos15mLower = this.trendEnterPos15mLower;
        c.chopEnterAtrRatio = this.chopEnterAtrRatio;
        c.chopEnterMicroRatio = this.chopEnterMicroRatio;
        c.chopEnterVolPct = this.chopEnterVolPct;
        c.chopEnterEr30sMax = this.chopEnterEr30sMax;
        c.chopEnterFlipRateMin = this.chopEnterFlipRateMin;
        c.chopEnterEr5mMax = this.chopEnterEr5mMax;
        c.chopPos3mUpper = this.chopPos3mUpper;
        c.chopPos3mLower = this.chopPos3mLower;
        c.rangeEnterAtrRatioMax = this.rangeEnterAtrRatioMax;
        c.rangeEnterVolPctMax = this.rangeEnterVolPctMax;
        c.rangeEnterMicroRatioMax = this.rangeEnterMicroRatioMax;
        c.rangeEnterEr5mMax = this.rangeEnterEr5mMax;
        c.trendHoldAtrRatio = this.trendHoldAtrRatio;
        c.trendHoldMicroRatio = this.trendHoldMicroRatio;
        c.trendHoldVolPct = this.trendHoldVolPct;
        c.trendHoldEr30s = this.trendHoldEr30s;
        c.trendHoldPullbackMax = this.trendHoldPullbackMax;
        c.chopHoldAtrRatio = this.chopHoldAtrRatio;
        c.chopHoldMicroRatio = this.chopHoldMicroRatio;
        c.chopHoldEr30sMax = this.chopHoldEr30sMax;
        c.chopHoldFlipRateMin = this.chopHoldFlipRateMin;
        c.rangeHoldAtrRatioMax = this.rangeHoldAtrRatioMax;
        c.rangeHoldVolPctMax = this.rangeHoldVolPctMax;
        c.rangeHoldEr5mMax = this.rangeHoldEr5mMax;
        c.rangeHoldMicroRatioMax = this.rangeHoldMicroRatioMax;
        return c;
    }

    public int getWarmupMinutes() { return warmupMinutes; }
    public void setWarmupMinutes(int warmupMinutes) { this.warmupMinutes = warmupMinutes; }
    public int getWarmupM1Bars() { return warmupM1Bars; }
    public void setWarmupM1Bars(int warmupM1Bars) { this.warmupM1Bars = warmupM1Bars; }
    public double getH1AtrFloorAlpha() { return h1AtrFloorAlpha; }
    public void setH1AtrFloorAlpha(double h1AtrFloorAlpha) { this.h1AtrFloorAlpha = h1AtrFloorAlpha; }
    public int getMinDwellSec() { return minDwellSec; }
    public void setMinDwellSec(int minDwellSec) { this.minDwellSec = minDwellSec; }
    public int getHaltExitDebounceSec() { return haltExitDebounceSec; }
    public void setHaltExitDebounceSec(int haltExitDebounceSec) { this.haltExitDebounceSec = haltExitDebounceSec; }
    public double getSpreadRatioHaltEnter() { return spreadRatioHaltEnter; }
    public void setSpreadRatioHaltEnter(double spreadRatioHaltEnter) { this.spreadRatioHaltEnter = spreadRatioHaltEnter; }
    public double getSpreadRatioHaltExit() { return spreadRatioHaltExit; }
    public void setSpreadRatioHaltExit(double spreadRatioHaltExit) { this.spreadRatioHaltExit = spreadRatioHaltExit; }
    public double getMaxSpreadExitFactor() { return maxSpreadExitFactor; }
    public void setMaxSpreadExitFactor(double maxSpreadExitFactor) { this.maxSpreadExitFactor = maxSpreadExitFactor; }
    public int getBocpdStepSec() { return bocpdStepSec; }
    public void setBocpdStepSec(int bocpdStepSec) { this.bocpdStepSec = bocpdStepSec; }
    public double getBocpdMu0() { return bocpdMu0; }
    public void setBocpdMu0(double bocpdMu0) { this.bocpdMu0 = bocpdMu0; }
    public double getBocpdKappa0() { return bocpdKappa0; }
    public void setBocpdKappa0(double bocpdKappa0) { this.bocpdKappa0 = bocpdKappa0; }
    public double getBocpdAlpha0() { return bocpdAlpha0; }
    public void setBocpdAlpha0(double bocpdAlpha0) { this.bocpdAlpha0 = bocpdAlpha0; }
    public double getBocpdBeta0() { return bocpdBeta0; }
    public void setBocpdBeta0(double bocpdBeta0) { this.bocpdBeta0 = bocpdBeta0; }
    public double getBocpdHazardLambda() { return bocpdHazardLambda; }
    public void setBocpdHazardLambda(double bocpdHazardLambda) { this.bocpdHazardLambda = bocpdHazardLambda; }
    public int getBocpdMaxRunLength() { return bocpdMaxRunLength; }
    public void setBocpdMaxRunLength(int bocpdMaxRunLength) { this.bocpdMaxRunLength = bocpdMaxRunLength; }
    public double getTrendEnterAtrRatio() { return trendEnterAtrRatio; }
    public void setTrendEnterAtrRatio(double trendEnterAtrRatio) { this.trendEnterAtrRatio = trendEnterAtrRatio; }
    public double getTrendEnterMicroRatio() { return trendEnterMicroRatio; }
    public void setTrendEnterMicroRatio(double trendEnterMicroRatio) { this.trendEnterMicroRatio = trendEnterMicroRatio; }
    public double getTrendEnterBocpdProb() { return trendEnterBocpdProb; }
    public void setTrendEnterBocpdProb(double trendEnterBocpdProb) { this.trendEnterBocpdProb = trendEnterBocpdProb; }
    public double getTrendEnterVolPct() { return trendEnterVolPct; }
    public void setTrendEnterVolPct(double trendEnterVolPct) { this.trendEnterVolPct = trendEnterVolPct; }
    public double getTrendEnterEr30s() { return trendEnterEr30s; }
    public void setTrendEnterEr30s(double trendEnterEr30s) { this.trendEnterEr30s = trendEnterEr30s; }
    public double getTrendEnterEr5m() { return trendEnterEr5m; }
    public void setTrendEnterEr5m(double trendEnterEr5m) { this.trendEnterEr5m = trendEnterEr5m; }
    public double getTrendEnterTickZ() { return trendEnterTickZ; }
    public void setTrendEnterTickZ(double trendEnterTickZ) { this.trendEnterTickZ = trendEnterTickZ; }
    public double getTrendEnterPullbackMax() { return trendEnterPullbackMax; }
    public void setTrendEnterPullbackMax(double trendEnterPullbackMax) { this.trendEnterPullbackMax = trendEnterPullbackMax; }
    public double getTrendEnterPos15mUpper() { return trendEnterPos15mUpper; }
    public void setTrendEnterPos15mUpper(double trendEnterPos15mUpper) { this.trendEnterPos15mUpper = trendEnterPos15mUpper; }
    public double getTrendEnterPos15mLower() { return trendEnterPos15mLower; }
    public void setTrendEnterPos15mLower(double trendEnterPos15mLower) { this.trendEnterPos15mLower = trendEnterPos15mLower; }
    public double getChopEnterAtrRatio() { return chopEnterAtrRatio; }
    public void setChopEnterAtrRatio(double chopEnterAtrRatio) { this.chopEnterAtrRatio = chopEnterAtrRatio; }
    public double getChopEnterMicroRatio() { return chopEnterMicroRatio; }
    public void setChopEnterMicroRatio(double chopEnterMicroRatio) { this.chopEnterMicroRatio = chopEnterMicroRatio; }
    public double getChopEnterVolPct() { return chopEnterVolPct; }
    public void setChopEnterVolPct(double chopEnterVolPct) { this.chopEnterVolPct = chopEnterVolPct; }
    public double getChopEnterEr30sMax() { return chopEnterEr30sMax; }
    public void setChopEnterEr30sMax(double chopEnterEr30sMax) { this.chopEnterEr30sMax = chopEnterEr30sMax; }
    public double getChopEnterFlipRateMin() { return chopEnterFlipRateMin; }
    public void setChopEnterFlipRateMin(double chopEnterFlipRateMin) { this.chopEnterFlipRateMin = chopEnterFlipRateMin; }
    public double getChopEnterEr5mMax() { return chopEnterEr5mMax; }
    public void setChopEnterEr5mMax(double chopEnterEr5mMax) { this.chopEnterEr5mMax = chopEnterEr5mMax; }
    public double getChopPos3mUpper() { return chopPos3mUpper; }
    public void setChopPos3mUpper(double chopPos3mUpper) { this.chopPos3mUpper = chopPos3mUpper; }
    public double getChopPos3mLower() { return chopPos3mLower; }
    public void setChopPos3mLower(double chopPos3mLower) { this.chopPos3mLower = chopPos3mLower; }
    public double getRangeEnterAtrRatioMax() { return rangeEnterAtrRatioMax; }
    public void setRangeEnterAtrRatioMax(double rangeEnterAtrRatioMax) { this.rangeEnterAtrRatioMax = rangeEnterAtrRatioMax; }
    public double getRangeEnterVolPctMax() { return rangeEnterVolPctMax; }
    public void setRangeEnterVolPctMax(double rangeEnterVolPctMax) { this.rangeEnterVolPctMax = rangeEnterVolPctMax; }
    public double getRangeEnterMicroRatioMax() { return rangeEnterMicroRatioMax; }
    public void setRangeEnterMicroRatioMax(double rangeEnterMicroRatioMax) { this.rangeEnterMicroRatioMax = rangeEnterMicroRatioMax; }
    public double getRangeEnterEr5mMax() { return rangeEnterEr5mMax; }
    public void setRangeEnterEr5mMax(double rangeEnterEr5mMax) { this.rangeEnterEr5mMax = rangeEnterEr5mMax; }
    public double getTrendHoldAtrRatio() { return trendHoldAtrRatio; }
    public void setTrendHoldAtrRatio(double trendHoldAtrRatio) { this.trendHoldAtrRatio = trendHoldAtrRatio; }
    public double getTrendHoldMicroRatio() { return trendHoldMicroRatio; }
    public void setTrendHoldMicroRatio(double trendHoldMicroRatio) { this.trendHoldMicroRatio = trendHoldMicroRatio; }
    public double getTrendHoldVolPct() { return trendHoldVolPct; }
    public void setTrendHoldVolPct(double trendHoldVolPct) { this.trendHoldVolPct = trendHoldVolPct; }
    public double getTrendHoldEr30s() { return trendHoldEr30s; }
    public void setTrendHoldEr30s(double trendHoldEr30s) { this.trendHoldEr30s = trendHoldEr30s; }
    public double getTrendHoldPullbackMax() { return trendHoldPullbackMax; }
    public void setTrendHoldPullbackMax(double trendHoldPullbackMax) { this.trendHoldPullbackMax = trendHoldPullbackMax; }
    public double getChopHoldAtrRatio() { return chopHoldAtrRatio; }
    public void setChopHoldAtrRatio(double chopHoldAtrRatio) { this.chopHoldAtrRatio = chopHoldAtrRatio; }
    public double getChopHoldMicroRatio() { return chopHoldMicroRatio; }
    public void setChopHoldMicroRatio(double chopHoldMicroRatio) { this.chopHoldMicroRatio = chopHoldMicroRatio; }
    public double getChopHoldEr30sMax() { return chopHoldEr30sMax; }
    public void setChopHoldEr30sMax(double chopHoldEr30sMax) { this.chopHoldEr30sMax = chopHoldEr30sMax; }
    public double getChopHoldFlipRateMin() { return chopHoldFlipRateMin; }
    public void setChopHoldFlipRateMin(double chopHoldFlipRateMin) { this.chopHoldFlipRateMin = chopHoldFlipRateMin; }
    public double getRangeHoldAtrRatioMax() { return rangeHoldAtrRatioMax; }
    public void setRangeHoldAtrRatioMax(double rangeHoldAtrRatioMax) { this.rangeHoldAtrRatioMax = rangeHoldAtrRatioMax; }
    public double getRangeHoldVolPctMax() { return rangeHoldVolPctMax; }
    public void setRangeHoldVolPctMax(double rangeHoldVolPctMax) { this.rangeHoldVolPctMax = rangeHoldVolPctMax; }
    public double getRangeHoldEr5mMax() { return rangeHoldEr5mMax; }
    public void setRangeHoldEr5mMax(double rangeHoldEr5mMax) { this.rangeHoldEr5mMax = rangeHoldEr5mMax; }
    public double getRangeHoldMicroRatioMax() { return rangeHoldMicroRatioMax; }
    public void setRangeHoldMicroRatioMax(double value) { this.rangeHoldMicroRatioMax = value; }
}
