package com.quant.alpharsix.common.enums;

public enum MarketAlpharsix {
    HIGH_VOL_TREND(StrategyBias.TREND_FOLLOWING),
    HIGH_VOL_CHOP(StrategyBias.MEAN_REVERSION),
    NORMAL_MOMENTUM(StrategyBias.MOMENTUM_STANDARD),
    LOW_VOL_RANGE(StrategyBias.FLAT_STANDBY),
    HALT(StrategyBias.HALT_NO_ENTRY);

    private final StrategyBias defaultBias;

    MarketAlpharsix(StrategyBias defaultBias) {
        this.defaultBias = defaultBias;
    }

    public StrategyBias defaultBias() {
        return defaultBias;
    }
}
