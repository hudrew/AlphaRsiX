package com.quant.alpharsix.common.enums;

import java.util.List;

/**
 * Full 8-level alpharsix timeframes plus internal M1 bar aggregation base.
 */
public enum Timeframe {
    M1(60L, false, false, 0, "L0"),
    MICRO(60L, true, false, 180, "L1"),
    M5(300L, true, true, 3, "L2"),
    M10(600L, true, true, 3, "L2"),
    M15(900L, true, true, 4, "L2"),
    M30(1800L, true, true, 4, "L2"),
    H1(3600L, true, true, 4, "L2"),
    H4(14400L, true, true, 3, "L3"),
    D1(86400L, true, true, 3, "L3");

    public static final List<Timeframe> PUBLIC_TIMEFRAMES = List.of(
            MICRO, M5, M10, M15, M30, H1, H4, D1
    );

    public static final List<Timeframe> BAR_DETECTOR_TIMEFRAMES = List.of(
            M5, M10, M15, M30, H1, H4, D1
    );

    public static final List<Timeframe> AGGREGATED_BAR_TIMEFRAMES = List.of(
            M1, M5, M10, M15, M30, H1, H4, D1
    );

    private final long durationSec;
    private final boolean publicAlpharsix;
    private final boolean barLevel;
    private final int evalHorizonUnits;
    private final String layer;

    Timeframe(long durationSec, boolean publicAlpharsix, boolean barLevel, int evalHorizonUnits, String layer) {
        this.durationSec = durationSec;
        this.publicAlpharsix = publicAlpharsix;
        this.barLevel = barLevel;
        this.evalHorizonUnits = evalHorizonUnits;
        this.layer = layer;
    }

    public long durationSec() {
        return durationSec;
    }

    public long durationMs() {
        return durationSec * 1000L;
    }

    public boolean isPublicAlpharsix() {
        return publicAlpharsix;
    }

    public boolean isBarLevel() {
        return barLevel;
    }

    /** For MICRO: seconds (180); for M5~D1: bars (3 or 4). */
    public int evalHorizonUnits() {
        return evalHorizonUnits;
    }

    public String layer() {
        return layer;
    }

    public boolean isMacro() {
        return this == H4 || this == D1;
    }

    public boolean isIntraday() {
        return this == M5 || this == M10 || this == M15 || this == M30 || this == H1;
    }
}
