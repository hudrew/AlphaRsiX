package com.quant.alpharsix.engine.feature;

/**
 * Kaufman Efficiency Ratio & Donchian Range Position helper for Bar-level indicators.
 */
public final class EfficiencyRatioCalc {
    private EfficiencyRatioCalc() {}

    /**
     * Compute ER(period) from a circular array of closes plus an optional provisional latest close.
     * closes array is ordered oldest -> newest (length >= 2).
     */
    public static double computeBarEr(double[] orderedCloses, int count, int period, double priceEpsilon) {
        if (count < 2) {
            return 0.0;
        }
        int steps = Math.min(period, count - 1);
        int endIdx = count - 1;
        int startIdx = endIdx - steps;
        double netMove = Math.abs(orderedCloses[endIdx] - orderedCloses[startIdx]);
        double path = 0.0;
        for (int i = startIdx + 1; i <= endIdx; i++) {
            path += Math.abs(orderedCloses[i] - orderedCloses[i - 1]);
        }
        return Math.min(1.0, netMove / Math.max(path, priceEpsilon));
    }

    /**
     * Compute Donchian channel relative position Pos in [0, 1] over the last `period` bars.
     */
    public static double computeRangePosition(
            double[] orderedHighs,
            double[] orderedLows,
            double currentClose,
            int count,
            int period,
            double priceEpsilon
    ) {
        if (count <= 0) {
            return 0.5;
        }
        int take = Math.min(period, count);
        double hi = Double.NEGATIVE_INFINITY;
        double lo = Double.POSITIVE_INFINITY;
        for (int i = count - take; i < count; i++) {
            if (orderedHighs[i] > hi) hi = orderedHighs[i];
            if (orderedLows[i] < lo) lo = orderedLows[i];
        }
        double span = hi - lo;
        if (span < priceEpsilon) {
            return 0.5;
        }
        double pos = (currentClose - lo) / span;
        return Math.max(0.0, Math.min(1.0, pos));
    }
}
