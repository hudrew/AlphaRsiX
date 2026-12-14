package com.quant.alpharsix.common.model;

/**
 * Single price bucket inside a rolling Volume Profile (VPVR) distribution.
 */
public record VolumeProfileBin(
        double priceLow,
        double priceHigh,
        double priceMid,
        double totalVolume,
        double buyVolume,
        double sellVolume
) {}
