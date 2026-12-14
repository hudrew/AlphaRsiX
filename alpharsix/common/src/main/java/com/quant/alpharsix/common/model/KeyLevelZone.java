package com.quant.alpharsix.common.model;

import java.util.List;

/**
 * Confluence support/resistance price band formed by clustering nearby KeyLevelItems.
 */
public record KeyLevelZone(
        double lowPrice,
        double highPrice,
        double centerPrice,
        String role,
        int strength,
        boolean liquiditySweep,
        String summary,
        List<String> factors
) {}
