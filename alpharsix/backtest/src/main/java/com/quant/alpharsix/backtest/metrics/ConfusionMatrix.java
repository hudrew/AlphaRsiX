package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.common.enums.MarketAlpharsix;

import java.util.EnumMap;
import java.util.Map;

/**
 * 5x5 Confusion Matrix with Precision, Recall, F1, and bidirectional opposite-direction false alarm rates.
 */
public final class ConfusionMatrix {
    private final MarketAlpharsix[] alpharsixs = MarketAlpharsix.values();
    private final long[][] matrix = new long[alpharsixs.length][alpharsixs.length]; // [actual][predicted]
    private long total = 0;

    public void record(MarketAlpharsix actual, MarketAlpharsix predicted) {
        if (actual == null || predicted == null) return;
        matrix[actual.ordinal()][predicted.ordinal()]++;
        total++;
    }

    public long count(MarketAlpharsix actual, MarketAlpharsix predicted) {
        return matrix[actual.ordinal()][predicted.ordinal()];
    }

    public long total() {
        return total;
    }

    public double precision(MarketAlpharsix r) {
        int col = r.ordinal();
        long tp = matrix[col][col];
        long predTotal = 0;
        for (int row = 0; row < alpharsixs.length; row++) predTotal += matrix[row][col];
        return predTotal == 0 ? 0.0 : (double) tp / predTotal;
    }

    public double recall(MarketAlpharsix r) {
        int row = r.ordinal();
        long tp = matrix[row][row];
        long actualTotal = 0;
        for (int col = 0; col < alpharsixs.length; col++) actualTotal += matrix[row][col];
        return actualTotal == 0 ? 0.0 : (double) tp / actualTotal;
    }

    public double f1(MarketAlpharsix r) {
        double p = precision(r);
        double rec = recall(r);
        return (p + rec) < 1e-12 ? 0.0 : 2.0 * p * rec / (p + rec);
    }

    /** Fraction of predicted HIGH_VOL_TREND that were actually HIGH_VOL_CHOP. */
    public double trendOppositeFalseAlarmRate() {
        int predCol = MarketAlpharsix.HIGH_VOL_TREND.ordinal();
        long predTotal = 0;
        for (int r = 0; r < alpharsixs.length; r++) predTotal += matrix[r][predCol];
        if (predTotal == 0) return 0.0;
        return (double) matrix[MarketAlpharsix.HIGH_VOL_CHOP.ordinal()][predCol] / predTotal;
    }

    /** Fraction of predicted HIGH_VOL_CHOP that were actually HIGH_VOL_TREND. */
    public double chopOppositeFalseAlarmRate() {
        int predCol = MarketAlpharsix.HIGH_VOL_CHOP.ordinal();
        long predTotal = 0;
        for (int r = 0; r < alpharsixs.length; r++) predTotal += matrix[r][predCol];
        if (predTotal == 0) return 0.0;
        return (double) matrix[MarketAlpharsix.HIGH_VOL_TREND.ordinal()][predCol] / predTotal;
    }

    public long[][] rawMatrix() {
        long[][] copy = new long[alpharsixs.length][alpharsixs.length];
        for (int i = 0; i < alpharsixs.length; i++) {
            System.arraycopy(matrix[i], 0, copy[i], 0, alpharsixs.length);
        }
        return copy;
    }

    public Map<MarketAlpharsix, Double> precisionMap() {
        Map<MarketAlpharsix, Double> map = new EnumMap<>(MarketAlpharsix.class);
        for (MarketAlpharsix r : alpharsixs) map.put(r, precision(r));
        return map;
    }

    public Map<MarketAlpharsix, Double> recallMap() {
        Map<MarketAlpharsix, Double> map = new EnumMap<>(MarketAlpharsix.class);
        for (MarketAlpharsix r : alpharsixs) map.put(r, recall(r));
        return map;
    }
}
