package com.quant.alpharsix.common.enums;

public enum MarketDirection {
    BULLISH(1),
    BEARISH(-1),
    NEUTRAL(0);

    private final int sign;

    MarketDirection(int sign) {
        this.sign = sign;
    }

    public int sign() {
        return sign;
    }

    public static MarketDirection fromSign(double value) {
        if (value > 0.0) {
            return BULLISH;
        }
        if (value < 0.0) {
            return BEARISH;
        }
        return NEUTRAL;
    }
}
