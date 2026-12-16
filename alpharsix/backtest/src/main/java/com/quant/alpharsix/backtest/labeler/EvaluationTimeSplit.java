package com.quant.alpharsix.backtest.labeler;

import com.quant.alpharsix.common.enums.Timeframe;

/** Shared UTC cut and timeframe-specific purge/embargo for post-hoc evaluation only. */
public final class EvaluationTimeSplit {
    private EvaluationTimeSplit() {}

    public record Slices(CompactEvalSeries inSample, CompactEvalSeries outOfSample) {}

    public static Long cut(long firstUtcMs, long lastUtcMs, double inSampleRatio) {
        if (firstUtcMs < 0 || lastUtcMs <= firstUtcMs) return null;
        double ratio = Double.isFinite(inSampleRatio) ? Math.clamp(inSampleRatio, 0.1, 0.9) : 2.0 / 3.0;
        return firstUtcMs + (long) Math.floor((lastUtcMs - firstUtcMs) * ratio);
    }

    public static Slices partition(CompactEvalSeries series, Timeframe tf, Long cutUtcMs) {
        if (cutUtcMs == null || series.isEmpty()) return new Slices(series.slice(0, 0), series.slice(0, 0));
        long horizon = tf.evalHorizonUnits() * (tf == Timeframe.MICRO ? 1000L : tf.durationMs());
        int left = lowerBound(series, cutUtcMs - horizon);
        long rightBoundary = cutUtcMs > Long.MAX_VALUE - horizon ? Long.MAX_VALUE : cutUtcMs + horizon;
        int right = lowerBound(series, rightBoundary);
        return new Slices(series.slice(0, left), series.slice(right, series.size()));
    }

    private static int lowerBound(CompactEvalSeries series, long boundary) {
        int index = series.findFirstAtOrAfter(-1, boundary);
        return index < 0 ? series.size() : index;
    }
}
