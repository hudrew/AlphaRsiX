package com.quant.alpharsix.common.model;

/**
 * Single objective key price level derived strictly causally from market structure,
 * prior session ranges, pivots, psychological round numbers, VWAP, or VPVR.
 */
public record KeyLevelItem(
        String code,
        String label,
        String category,
        double price,
        String role,
        int weight
) {}
