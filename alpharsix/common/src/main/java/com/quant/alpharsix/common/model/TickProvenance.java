package com.quant.alpharsix.common.model;

/** Origin of tick values, independent of their transport or file format. */
public enum TickProvenance {
    REAL_MT5_TICKS(null), SYNTHETIC_FROM_M1("SYNTHETIC_M1_TICKS"), UNKNOWN("UNVERIFIED_TICK_PROVENANCE");

    private final String microDegradedReason;
    TickProvenance(String reason) { this.microDegradedReason = reason; }
    public String microDegradedReason() { return microDegradedReason; }
}
