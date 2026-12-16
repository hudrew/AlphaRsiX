package com.quant.alpharsix.engine.buffer;

import java.util.function.DoubleConsumer;

/**
 * 1-second equidistant time-grid sampler (primitive arrays, zero boxing).
 * Feeds:
 * - 30s & 5m Efficiency Ratio (ER_30s, ER_5m)
 * - 30s Range, Pullback Guard PB_30s, 30s direction d_30s
 * - 3m & 15m Range Position (Pos_3m, Pos_15m)
 * - 120s Sign-Flip Rate F_120s (24 x 5s subsegments)
 * - 30m rolling median of 30s Range (1800 buckets)
 * - 60m rolling median of spreadPrice (3600 buckets)
 * - 10s tick rate Z-score (30m & 24h)
 * - 5s BOCPD return callback
 */
public final class SecondGridSampler {
    // Keep 960 seconds (16 minutes) of 1-second OHLC/close/tickCount history for 15m Pos, 5m ER, 120s flips, 30s Range
    private static final int GRID_CAP = 960;

    private final long[] secEpoch = new long[GRID_CAP];
    private final double[] secClose = new double[GRID_CAP];
    private final double[] secHigh = new double[GRID_CAP];
    private final double[] secLow = new double[GRID_CAP];
    private final int[] secTickCount = new int[GRID_CAP];

    private int gridHead = 0;
    private int gridSize = 0;

    private long currentSec = Long.MIN_VALUE;
    private double curOpen = Double.NaN;
    private double curHigh = Double.NaN;
    private double curLow = Double.NaN;
    private double curClose = Double.NaN;
    private double curSpread = 0.0;
    private int curTickCount = 0;

    // 30m median of 30s range (1800 seconds)
    private final RollingMedianWindow range30sMedian30m = new RollingMedianWindow(1800);
    // 60m median of spreadPrice (3600 seconds) — preserved across short-window market-gap reset
    private final RollingMedianWindow spreadMedian60m = new RollingMedianWindow(3600);

    // 10s tick-rate Z-score tracking (30m = 180 buckets, 24h = 8640 buckets)
    private final double[] tick10sRing30m = new double[180];
    private int tick30mHead = 0;
    private int tick30mSize = 0;
    private double tick30mSum = 0.0;
    private double tick30mSumSq = 0.0;

    private final double[] tick10sRing24h = new double[8640];
    private int tick24hHead = 0;
    private int tick24hSize = 0;
    private double tick24hSum = 0.0;
    private double tick24hSumSq = 0.0;

    private int tenSecAcc = 0;
    private int tenSecCounter = 0;

    private int fiveSecCounter = 0;
    private double lastBocpdMid = Double.NaN;
    private long activeSecondsObserved = 0L;

    public void onTick(long utcTimestampMs, double mid, double spreadPrice, DoubleConsumer onFiveSecLogReturn) {
        long tickSec = Math.floorDiv(utcTimestampMs, 1000L);

        if (currentSec == Long.MIN_VALUE) {
            startNewSecond(tickSec, mid, spreadPrice);
            lastBocpdMid = mid;
            return;
        }

        if (tickSec > currentSec) {
            long prevSec = currentSec;
            double prevClose = curClose;
            double prevSpread = curSpread;
            // Finalize current second
            finalizeCurrentSecond(onFiveSecLogReturn);

            // Fill intermediate quiet seconds (bounded; market gaps > 300s already trigger resetShortWindows before onTick)
            long missing = tickSec - prevSec - 1;
            long fillCount = Math.min(missing, 300L);
            for (long i = 1; i <= fillCount; i++) {
                long fillSec = prevSec + i;
                startQuietSecond(fillSec, prevClose, prevSpread);
                finalizeCurrentSecond(onFiveSecLogReturn);
            }
            startNewSecond(tickSec, mid, spreadPrice);
        } else {
            // Same second
            if (mid > curHigh) curHigh = mid;
            if (mid < curLow) curLow = mid;
            curClose = mid;
            curSpread = spreadPrice;
            curTickCount++;
        }
    }

    private void startNewSecond(long sec, double mid, double spreadPrice) {
        currentSec = sec;
        curOpen = mid;
        curHigh = mid;
        curLow = mid;
        curClose = mid;
        curSpread = spreadPrice;
        curTickCount = 1;
    }

    private void startQuietSecond(long sec, double lastMid, double lastSpread) {
        currentSec = sec;
        curOpen = lastMid;
        curHigh = lastMid;
        curLow = lastMid;
        curClose = lastMid;
        curSpread = lastSpread;
        curTickCount = 0;
    }

    private void finalizeCurrentSecond(DoubleConsumer onFiveSecLogReturn) {
        secEpoch[gridHead] = currentSec;
        secClose[gridHead] = curClose;
        secHigh[gridHead] = curHigh;
        secLow[gridHead] = curLow;
        secTickCount[gridHead] = curTickCount;
        gridHead = (gridHead + 1) % GRID_CAP;
        if (gridSize < GRID_CAP) {
            gridSize++;
        }
        activeSecondsObserved++;

        // Update 60m spread median (only when real quote observed or valid spread)
        if (curTickCount > 0 && curSpread > 0.0) {
            spreadMedian60m.add(curSpread);
        }

        // Update 30m median of 30s range
        if (curTickCount > 0 && gridSize >= 30) {
            double r30 = computeRangeSec(30);
            if (r30 > 0.0) range30sMedian30m.add(r30);
        }

        // Update 10s tick rate buckets
        tenSecAcc += curTickCount;
        tenSecCounter++;
        if (tenSecCounter >= 10) {
            addTick10sBucket(tenSecAcc);
            tenSecAcc = 0;
            tenSecCounter = 0;
        }

        // 5s BOCPD log-return callback
        fiveSecCounter++;
        if (fiveSecCounter >= 5) {
            if (!Double.isNaN(lastBocpdMid) && lastBocpdMid > 0.0 && curClose > 0.0) {
                double logRet = Math.log(curClose / lastBocpdMid);
                if (onFiveSecLogReturn != null) {
                    onFiveSecLogReturn.accept(logRet);
                }
            }
            lastBocpdMid = curClose;
            fiveSecCounter = 0;
        }
    }

    private void addTick10sBucket(int count) {
        double v = count;
        if (tick30mSize == tick10sRing30m.length) {
            double old = tick10sRing30m[tick30mHead];
            tick30mSum -= old;
            tick30mSumSq -= old * old;
        } else {
            tick30mSize++;
        }
        tick10sRing30m[tick30mHead] = v;
        tick30mSum += v;
        tick30mSumSq += v * v;
        tick30mHead = (tick30mHead + 1) % tick10sRing30m.length;

        if (tick24hSize == tick10sRing24h.length) {
            double old = tick10sRing24h[tick24hHead];
            tick24hSum -= old;
            tick24hSumSq -= old * old;
        } else {
            tick24hSize++;
        }
        tick10sRing24h[tick24hHead] = v;
        tick24hSum += v;
        tick24hSumSq += v * v;
        tick24hHead = (tick24hHead + 1) % tick10sRing24h.length;
    }

    /**
     * Reset short windows on market gap > 300s while preserving 60m spread median & 24h tick baseline.
     */
    public void resetShortWindows() {
        gridHead = 0;
        gridSize = 0;
        currentSec = Long.MIN_VALUE;
        curOpen = Double.NaN;
        curHigh = Double.NaN;
        curLow = Double.NaN;
        curClose = Double.NaN;
        curTickCount = 0;
        range30sMedian30m.clear();

        tick30mHead = 0;
        tick30mSize = 0;
        tick30mSum = 0.0;
        tick30mSumSq = 0.0;
        tenSecAcc = 0;
        tenSecCounter = 0;
        fiveSecCounter = 0;
        lastBocpdMid = Double.NaN;
    }

    private int indexBack(int stepsBack) {
        return (gridHead - 1 - stepsBack + GRID_CAP) % GRID_CAP;
    }

    public double computeRangeSec(int seconds) {
        if (currentSec == Long.MIN_VALUE) {
            return 0.0;
        }
        double hi = curHigh;
        double lo = curLow;
        int n = Math.min(seconds - 1, gridSize);
        for (int i = 0; i < n; i++) {
            int idx = indexBack(i);
            if (secHigh[idx] > hi) hi = secHigh[idx];
            if (secLow[idx] < lo) lo = secLow[idx];
        }
        return hi - lo;
    }

    public double computeHighSec(int seconds) {
        if (currentSec == Long.MIN_VALUE) return Double.NaN;
        double hi = curHigh;
        int n = Math.min(seconds - 1, gridSize);
        for (int i = 0; i < n; i++) {
            int idx = indexBack(i);
            if (secHigh[idx] > hi) hi = secHigh[idx];
        }
        return hi;
    }

    public double computeLowSec(int seconds) {
        if (currentSec == Long.MIN_VALUE) return Double.NaN;
        double lo = curLow;
        int n = Math.min(seconds - 1, gridSize);
        for (int i = 0; i < n; i++) {
            int idx = indexBack(i);
            if (secLow[idx] < lo) lo = secLow[idx];
        }
        return lo;
    }

    public double computeRangePosition(int seconds, double priceEpsilon) {
        double hi = computeHighSec(seconds);
        double lo = computeLowSec(seconds);
        if (Double.isNaN(hi) || Double.isNaN(lo)) {
            return 0.5;
        }
        double span = hi - lo;
        if (span < priceEpsilon) {
            return 0.5;
        }
        double pos = (curClose - lo) / span;
        return Math.max(0.0, Math.min(1.0, pos));
    }

    /**
     * 1-second equidistant grid Efficiency Ratio over windowSec.
     */
    public double computeEfficiencyRatio(int windowSec, double priceEpsilon) {
        int available = Math.min(windowSec, gridSize);
        if (available < 2) {
            return 0.0;
        }
        double newest = curClose;
        double oldest = secClose[indexBack(available - 1)];
        double netMove = Math.abs(newest - oldest);

        double pathLen = Math.abs(newest - secClose[indexBack(0)]);
        for (int i = 0; i < available - 1; i++) {
            double c1 = secClose[indexBack(i)];
            double c0 = secClose[indexBack(i + 1)];
            pathLen += Math.abs(c1 - c0);
        }
        return Math.min(1.0, netMove / Math.max(pathLen, priceEpsilon));
    }

    /**
     * 30s objective price change: mid(t) - mid(t - 30s).
     */
    public double computeDeltaMid(int windowSec) {
        int available = Math.min(windowSec, gridSize);
        if (available < 1) {
            return 0.0;
        }
        return curClose - secClose[indexBack(available - 1)];
    }

    /**
     * Pullback Guard PB_30s in [0, 1].
     */
    public double computePullback30s(double priceEpsilon) {
        double delta = computeDeltaMid(30);
        double hi = computeHighSec(30);
        double lo = computeLowSec(30);
        double range = Math.max(hi - lo, priceEpsilon);
        if (delta > 0.0) {
            return Math.max(0.0, Math.min(1.0, (hi - curClose) / range));
        } else if (delta < 0.0) {
            return Math.max(0.0, Math.min(1.0, (curClose - lo) / range));
        }
        return 0.5;
    }

    /**
     * 120s Sign-Flip Rate F_120s over 24 x 5s subsegments in [0, 1].
     */
    public double computeSignFlipRate120s(double priceEpsilon) {
        int subLen = 5;
        int maxSegments = Math.min(24, gridSize / subLen);
        if (maxSegments < 2) {
            return 0.0;
        }
        int prevSign = 0;
        int flips = 0;
        int transitions = 0;
        for (int seg = maxSegments - 1; seg >= 0; seg--) {
            int endBack = seg * subLen;
            int startBack = Math.min(gridSize - 1, endBack + subLen - 1);
            double endPrice = (endBack == 0) ? curClose : secClose[indexBack(endBack - 1)];
            double startPrice = secClose[indexBack(startBack)];
            double diff = endPrice - startPrice;
            int sign = Math.abs(diff) < priceEpsilon * 0.2 ? 0 : (diff > 0 ? 1 : -1);
            if (sign != 0) {
                if (prevSign != 0) {
                    transitions++;
                    if (sign != prevSign) {
                        flips++;
                    }
                }
                prevSign = sign;
            }
        }
        return transitions == 0 ? 0.0 : (double) flips / (double) transitions;
    }

    /**
     * Rolling 10s tick count up to current second.
     */
    public int currentTenSecondTickCount() {
        int sum = curTickCount;
        int n = Math.min(9, gridSize);
        for (int i = 0; i < n; i++) {
            sum += secTickCount[indexBack(i)];
        }
        return sum;
    }

    /**
     * Session-adaptive Z_tick = min(Z_30m, Z_24h) (or available baseline).
     */
    public double computeTickRateZScore() {
        double current10s = currentTenSecondTickCount();
        double z30 = computeZ(current10s, tick30mSize, tick30mSum, tick30mSumSq);
        if (tick30mSize < 30 && tick24hSize >= 30) {
            return computeZ(current10s, tick24hSize, tick24hSum, tick24hSumSq);
        }
        return z30; // The local baseline is not suppressed by busier trading sessions.
    }

    private static double computeZ(double x, int n, double sum, double sumSq) {
        if (n < 5) {
            return 0.0;
        }
        double mean = sum / n;
        double var = Math.max(0.0, (sumSq / n) - mean * mean);
        double std = Math.sqrt(var);
        if (std < 1e-6) {
            return x > mean ? 2.0 : 0.0;
        }
        return (x - mean) / std;
    }

    public double medianRange30sOver30m() {
        return range30sMedian30m.median();
    }

    public double medianSpread60m() {
        return spreadMedian60m.median();
    }

    public boolean hasFiveMinuteWindow() {
        return gridSize >= 299; // current second plus 299 completed observations
    }

    public int spreadSampleCount() {
        return spreadMedian60m.size();
    }

    public double latestMid() {
        return curClose;
    }

    public double latestSpread() {
        return curSpread;
    }

    public long activeSecondsObserved() {
        return activeSecondsObserved;
    }
}
