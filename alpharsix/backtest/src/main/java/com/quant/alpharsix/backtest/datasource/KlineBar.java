package com.quant.alpharsix.backtest.datasource;

/**
 * Normalized OHLCV K-line bar used across all pluggable K-line data source adapters.
 */
public record KlineBar(
        long openSec,
        double open,
        double high,
        double low,
        double close,
        long volume
) {}
