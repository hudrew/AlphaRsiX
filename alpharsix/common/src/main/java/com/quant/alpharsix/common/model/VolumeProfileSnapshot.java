package com.quant.alpharsix.common.model;

import java.util.List;

/**
 * Rolling Volume Profile (VPVR) summary: Point of Control (POC), Value Area High/Low (VAH/VAL),
 * and price-bucketed volume histogram.
 */
public record VolumeProfileSnapshot(
        double pocPrice,
        double vahPrice,
        double valPrice,
        double totalVolume,
        String volumeSource,
        List<VolumeProfileBin> bins
) {}
