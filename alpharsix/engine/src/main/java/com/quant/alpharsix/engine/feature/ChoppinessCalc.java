package com.quant.alpharsix.engine.feature;

/**
 * Choppiness Index CHOP(14) and 3-bar Wick Rejection Ratio W_3.
 */
public final class ChoppinessCalc {
    private static final double LOG10_14 = Math.log10(14.0);

    private ChoppinessCalc() {}

    /**
     * CHOP(14) = 100 * log10( sum(TR_14) / max(Highest_14 - Lowest_14, eps) ) / log10(14), clamped [0, 100].
     */
    public static double computeChoppiness14(
            double[] orderedHighs,
            double[] orderedLows,
            double[] orderedTrs,
            int count,
            double priceEpsilon
    ) {
        if (count < 14) {
            return 50.0;
        }
        double sumTr = 0.0;
        double hi = Double.NEGATIVE_INFINITY;
        double lo = Double.POSITIVE_INFINITY;
        for (int i = count - 14; i < count; i++) {
            sumTr += orderedTrs[i];
            if (orderedHighs[i] > hi) hi = orderedHighs[i];
            if (orderedLows[i] < lo) lo = orderedLows[i];
        }
        double range = Math.max(hi - lo, priceEpsilon);
        double ratio = Math.max(1.0, sumTr / range);
        double chop = 100.0 * (Math.log10(ratio) / LOG10_14);
        return Math.max(0.0, Math.min(100.0, chop));
    }

    /**
     * 3-bar Wick Rejection Ratio W_3 in [0, 1].
     */
    public static double computeWickRejectionRatio3(
            double[] orderedOpens,
            double[] orderedHighs,
            double[] orderedLows,
            double[] orderedCloses,
            int count,
            double priceEpsilon
    ) {
        if (count <= 0) {
            return 0.0;
        }
        int take = Math.min(3, count);
        double sum = 0.0;
        for (int i = count - take; i < count; i++) {
            double range = orderedHighs[i] - orderedLows[i];
            double body = Math.abs(orderedCloses[i] - orderedOpens[i]);
            double wick = Math.max(0.0, range - body);
            double ratio = range < priceEpsilon ? 0.0 : Math.min(1.0, wick / range);
            sum += ratio;
        }
        return sum / take;
    }
}
