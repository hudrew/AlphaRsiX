package com.quant.alpharsix.engine.config;

/**
 * Light sensitivity override knobs for the 4 InstrumentProfiles or rare symbol overrides.
 */
public class ProfileOverride {
    private Double h1AtrFloorAlpha;
    private Double trendEnterPullbackMax;
    private Integer haltExitDebounceSec;
    private Double microTrendEnterAtrRatio;
    private Double microChopEnterFlipRateMin;
    private Double barTrendEnterAtrRatio;
    private Double barTrendEnterVolPct;
    private Double barBulldozerEnterAtrRatio;
    private Double barBulldozerEnterEr10;
    private Double barChopEnterWickRatioMin;
    private Double barChopEnterChopMin;
    private Double barRangeEnterAtrRatioMax;

    public void applyTo(MicroAlpharsixConfig micro, BarAlpharsixConfig bar) {
        if (h1AtrFloorAlpha != null) micro.setH1AtrFloorAlpha(h1AtrFloorAlpha);
        if (trendEnterPullbackMax != null) micro.setTrendEnterPullbackMax(trendEnterPullbackMax);
        if (haltExitDebounceSec != null) micro.setHaltExitDebounceSec(haltExitDebounceSec);
        if (microTrendEnterAtrRatio != null) micro.setTrendEnterAtrRatio(microTrendEnterAtrRatio);
        if (microChopEnterFlipRateMin != null) micro.setChopEnterFlipRateMin(microChopEnterFlipRateMin);

        if (barTrendEnterAtrRatio != null) bar.setTrendEnterAtrRatio(barTrendEnterAtrRatio);
        if (barTrendEnterVolPct != null) bar.setTrendEnterVolPct(barTrendEnterVolPct);
        if (barBulldozerEnterAtrRatio != null) bar.setBulldozerEnterAtrRatio(barBulldozerEnterAtrRatio);
        if (barBulldozerEnterEr10 != null) bar.setBulldozerEnterEr10(barBulldozerEnterEr10);
        if (barChopEnterWickRatioMin != null) bar.setChopEnterWickRatioMin(barChopEnterWickRatioMin);
        if (barChopEnterChopMin != null) bar.setChopEnterChopMin(barChopEnterChopMin);
        if (barRangeEnterAtrRatioMax != null) bar.setRangeEnterAtrRatioMax(barRangeEnterAtrRatioMax);
    }

    public Double getH1AtrFloorAlpha() { return h1AtrFloorAlpha; }
    public void setH1AtrFloorAlpha(Double h1AtrFloorAlpha) { this.h1AtrFloorAlpha = h1AtrFloorAlpha; }
    public Double getTrendEnterPullbackMax() { return trendEnterPullbackMax; }
    public void setTrendEnterPullbackMax(Double trendEnterPullbackMax) { this.trendEnterPullbackMax = trendEnterPullbackMax; }
    public Integer getHaltExitDebounceSec() { return haltExitDebounceSec; }
    public void setHaltExitDebounceSec(Integer haltExitDebounceSec) { this.haltExitDebounceSec = haltExitDebounceSec; }
    public Double getMicroTrendEnterAtrRatio() { return microTrendEnterAtrRatio; }
    public void setMicroTrendEnterAtrRatio(Double microTrendEnterAtrRatio) { this.microTrendEnterAtrRatio = microTrendEnterAtrRatio; }
    public Double getMicroChopEnterFlipRateMin() { return microChopEnterFlipRateMin; }
    public void setMicroChopEnterFlipRateMin(Double microChopEnterFlipRateMin) { this.microChopEnterFlipRateMin = microChopEnterFlipRateMin; }
    public Double getBarTrendEnterAtrRatio() { return barTrendEnterAtrRatio; }
    public void setBarTrendEnterAtrRatio(Double barTrendEnterAtrRatio) { this.barTrendEnterAtrRatio = barTrendEnterAtrRatio; }
    public Double getBarTrendEnterVolPct() { return barTrendEnterVolPct; }
    public void setBarTrendEnterVolPct(Double barTrendEnterVolPct) { this.barTrendEnterVolPct = barTrendEnterVolPct; }
    public Double getBarBulldozerEnterAtrRatio() { return barBulldozerEnterAtrRatio; }
    public void setBarBulldozerEnterAtrRatio(Double barBulldozerEnterAtrRatio) { this.barBulldozerEnterAtrRatio = barBulldozerEnterAtrRatio; }
    public Double getBarBulldozerEnterEr10() { return barBulldozerEnterEr10; }
    public void setBarBulldozerEnterEr10(Double barBulldozerEnterEr10) { this.barBulldozerEnterEr10 = barBulldozerEnterEr10; }
    public Double getBarChopEnterWickRatioMin() { return barChopEnterWickRatioMin; }
    public void setBarChopEnterWickRatioMin(Double barChopEnterWickRatioMin) { this.barChopEnterWickRatioMin = barChopEnterWickRatioMin; }
    public Double getBarChopEnterChopMin() { return barChopEnterChopMin; }
    public void setBarChopEnterChopMin(double barChopEnterChopMin) { this.barChopEnterChopMin = barChopEnterChopMin; }
    public Double getBarRangeEnterAtrRatioMax() { return barRangeEnterAtrRatioMax; }
    public void setBarRangeEnterAtrRatioMax(Double barRangeEnterAtrRatioMax) { this.barRangeEnterAtrRatioMax = barRangeEnterAtrRatioMax; }
}
