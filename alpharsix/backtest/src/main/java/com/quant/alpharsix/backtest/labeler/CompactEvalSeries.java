package com.quant.alpharsix.backtest.labeler;

import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;

import java.util.Arrays;

/**
 * Memory-efficient Structure-of-Arrays (SoA) evaluation series using primitive arrays
 * instead of millions of boxed EvalPoint objects (~34 bytes/sample vs ~115 bytes/sample).
 * Keeps 6-month multi-symbol backtests safely within the <= 1GB JVM heap guardrail.
 */
public final class CompactEvalSeries {
    private static final MarketAlpharsix[] ALPHARSIXS = MarketAlpharsix.values();
    private static final MarketDirection[] DIRECTIONS = MarketDirection.values();

    private static final byte FLAG_VALID_HORIZON = 1;
    private static final byte FLAG_AI_VETOED = 2;

    private static final byte FLAG_TRUTH_BULL = 4;
    private static final byte FLAG_TRUTH_BEAR = 8;

    private long[] utcMs;
    private float[] mid;
    private float[] high;
    private float[] low;
    private float[] spreadPips;
    private float[] atrBase;
    private float[] rangePosition;

    private byte[] predAlpharsix;
    private byte[] predDir;
    private byte[] h1Dir;
    private byte[] aiAlpharsix;
    private byte[] truthAlpharsix;
    private byte[] flags;

    private int size = 0;

    public CompactEvalSeries(int initialCapacity) {
        int cap = Math.max(16, initialCapacity);
        this.utcMs = new long[cap];
        this.mid = new float[cap];
        this.high = new float[cap];
        this.low = new float[cap];
        this.spreadPips = new float[cap];
        this.atrBase = new float[cap];
        this.rangePosition = new float[cap];
        this.predAlpharsix = new byte[cap];
        this.predDir = new byte[cap];
        this.h1Dir = new byte[cap];
        this.aiAlpharsix = new byte[cap];
        this.truthAlpharsix = new byte[cap];
        this.flags = new byte[cap];
    }

    public void add(
            long tsUtcMs,
            double midVal,
            double highVal,
            double lowVal,
            double spreadPipsVal,
            double atrBaseVal,
            MarketAlpharsix predReg,
            MarketDirection predDirection,
            double rangePosVal,
            MarketDirection h1Direction,
            boolean aiVetoed,
            MarketAlpharsix aiEffReg
    ) {
        ensureCapacity(size + 1);
        int i = size++;
        utcMs[i] = tsUtcMs;
        mid[i] = (float) midVal;
        high[i] = (float) highVal;
        low[i] = (float) lowVal;
        spreadPips[i] = (float) spreadPipsVal;
        atrBase[i] = (float) atrBaseVal;
        rangePosition[i] = (float) rangePosVal;
        predAlpharsix[i] = (byte) (predReg != null ? predReg.ordinal() : -1);
        predDir[i] = (byte) (predDirection != null ? predDirection.ordinal() : MarketDirection.NEUTRAL.ordinal());
        h1Dir[i] = (byte) (h1Direction != null ? h1Direction.ordinal() : MarketDirection.NEUTRAL.ordinal());
        aiAlpharsix[i] = (byte) (aiEffReg != null ? aiEffReg.ordinal() : -1);
        truthAlpharsix[i] = -1;
        flags[i] = aiVetoed ? FLAG_AI_VETOED : 0;
    }

    public CompactEvalSeries slice(int fromInclusive, int toExclusive) {
        int f = Math.max(0, fromInclusive);
        int t = Math.min(size, Math.max(f, toExclusive));
        int len = t - f;
        CompactEvalSeries sub = new CompactEvalSeries(Math.max(1, len));
        if (len > 0) {
            System.arraycopy(utcMs, f, sub.utcMs, 0, len);
            System.arraycopy(mid, f, sub.mid, 0, len);
            System.arraycopy(high, f, sub.high, 0, len);
            System.arraycopy(low, f, sub.low, 0, len);
            System.arraycopy(spreadPips, f, sub.spreadPips, 0, len);
            System.arraycopy(atrBase, f, sub.atrBase, 0, len);
            System.arraycopy(rangePosition, f, sub.rangePosition, 0, len);
            System.arraycopy(predAlpharsix, f, sub.predAlpharsix, 0, len);
            System.arraycopy(predDir, f, sub.predDir, 0, len);
            System.arraycopy(h1Dir, f, sub.h1Dir, 0, len);
            System.arraycopy(aiAlpharsix, f, sub.aiAlpharsix, 0, len);
            System.arraycopy(truthAlpharsix, f, sub.truthAlpharsix, 0, len);
            System.arraycopy(flags, f, sub.flags, 0, len);
            sub.size = len;
        }
        return sub;
    }

    private void ensureCapacity(int minCap) {
        if (minCap <= utcMs.length) return;
        int newCap = utcMs.length + Math.max(utcMs.length >>> 1, 1024);
        if (newCap < minCap) newCap = minCap;
        utcMs = Arrays.copyOf(utcMs, newCap);
        mid = Arrays.copyOf(mid, newCap);
        high = Arrays.copyOf(high, newCap);
        low = Arrays.copyOf(low, newCap);
        spreadPips = Arrays.copyOf(spreadPips, newCap);
        atrBase = Arrays.copyOf(atrBase, newCap);
        rangePosition = Arrays.copyOf(rangePosition, newCap);
        predAlpharsix = Arrays.copyOf(predAlpharsix, newCap);
        predDir = Arrays.copyOf(predDir, newCap);
        h1Dir = Arrays.copyOf(h1Dir, newCap);
        aiAlpharsix = Arrays.copyOf(aiAlpharsix, newCap);
        truthAlpharsix = Arrays.copyOf(truthAlpharsix, newCap);
        flags = Arrays.copyOf(flags, newCap);
    }

    public int size() { return size; }
    public boolean isEmpty() { return size == 0; }
    public long utcMs(int i) { return utcMs[i]; }
    public double mid(int i) { return mid[i]; }
    public double high(int i) { return high[i]; }
    public double low(int i) { return low[i]; }
    public double spreadPips(int i) { return spreadPips[i]; }
    public double atrBase(int i) { return atrBase[i]; }
    public double rangePosition(int i) { return rangePosition[i]; }

    public MarketAlpharsix predictedAlpharsix(int i) {
        byte b = predAlpharsix[i];
        return b < 0 ? null : ALPHARSIXS[b];
    }

    public MarketDirection predictedDirection(int i) {
        return DIRECTIONS[predDir[i]];
    }

    public MarketDirection h1Direction(int i) {
        return DIRECTIONS[h1Dir[i]];
    }

    public MarketAlpharsix aiEffectiveAlpharsix(int i) {
        byte b = aiAlpharsix[i];
        return b < 0 ? null : ALPHARSIXS[b];
    }

    public MarketAlpharsix truthAlpharsix(int i) {
        byte b = truthAlpharsix[i];
        return b < 0 ? null : ALPHARSIXS[b];
    }

    public boolean isValidHorizon(int i) {
        return (flags[i] & FLAG_VALID_HORIZON) != 0;
    }

    public boolean isAiVetoed(int i) {
        return (flags[i] & FLAG_AI_VETOED) != 0;
    }

    public void setTruth(int i, MarketAlpharsix truth, boolean validHorizon) {
        setTruth(i, truth, MarketDirection.NEUTRAL, validHorizon);
    }

    public MarketDirection truthDirection(int i) {
        if ((flags[i] & FLAG_TRUTH_BULL) != 0) return MarketDirection.BULLISH;
        if ((flags[i] & FLAG_TRUTH_BEAR) != 0) return MarketDirection.BEARISH;
        return MarketDirection.NEUTRAL;
    }

    public void setTruth(int i, MarketAlpharsix truth, MarketDirection direction, boolean validHorizon) {
        truthAlpharsix[i] = (byte) (truth != null ? truth.ordinal() : -1);
        flags[i] &= ~(FLAG_TRUTH_BULL | FLAG_TRUTH_BEAR);
        if (validHorizon && truth == MarketAlpharsix.HIGH_VOL_TREND) {
            if (direction == MarketDirection.BULLISH) flags[i] |= FLAG_TRUTH_BULL;
            if (direction == MarketDirection.BEARISH) flags[i] |= FLAG_TRUTH_BEAR;
        }
        if (validHorizon) {
            flags[i] |= FLAG_VALID_HORIZON;
        } else {
            flags[i] &= ~FLAG_VALID_HORIZON;
        }
    }

    public int findFirstAtOrAfter(int startIdx, long targetUtcMs) {
        int lo = startIdx + 1;
        int hi = size - 1;
        int ans = -1;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (utcMs[m] >= targetUtcMs) {
                ans = m;
                hi = m - 1;
            } else {
                lo = m + 1;
            }
        }
        return ans;
    }
}
