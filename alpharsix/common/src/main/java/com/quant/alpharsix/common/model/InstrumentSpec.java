package com.quant.alpharsix.common.model;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;

import java.util.List;
import java.util.Objects;

public record InstrumentSpec(
        String symbol,
        AssetClass assetClass,
        InstrumentProfile profile,
        String baseCurrency,
        String quoteCurrency,
        List<String> affectedNewsCurrencies,
        double pipSize,
        double contractSize,
        double quoteToUsdFallbackRate,
        double commissionPerLotUsd,
        double maxAbsoluteSpreadPips,
        double defaultSlippageNormalPips,
        double defaultSlippageStressPips
) {
    public InstrumentSpec {
        Objects.requireNonNull(symbol, "symbol");
        Objects.requireNonNull(assetClass, "assetClass");
        Objects.requireNonNull(profile, "profile");
        affectedNewsCurrencies = affectedNewsCurrencies == null ? List.of() : List.copyOf(affectedNewsCurrencies);
        if (pipSize <= 0.0) {
            throw new IllegalArgumentException("pipSize must be > 0 for " + symbol);
        }
    }

    public double priceEpsilon() {
        return pipSize * 0.1;
    }
}
