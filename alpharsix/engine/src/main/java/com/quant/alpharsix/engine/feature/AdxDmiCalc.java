package com.quant.alpharsix.engine.feature;

/**
 * Wilder ADX(14), +DI, -DI and delta-ADX calculator supporting both closed-bar updates
 * and non-mutating provisional bar previews.
 */
public final class AdxDmiCalc {
    private static final int PERIOD = 14;
    private final double priceEpsilon;

    private double prevHigh = Double.NaN;
    private double prevLow = Double.NaN;
    private double prevClose = Double.NaN;

    private int barCount = 0;
    private double sumTr = 0.0;
    private double sumPlusDm = 0.0;
    private double sumMinusDm = 0.0;

    private double smTr = 0.0;
    private double smPlusDm = 0.0;
    private double smMinusDm = 0.0;

    private int dxCount = 0;
    private double sumDx = 0.0;
    private double adx = Double.NaN;
    private double prevAdx = Double.NaN;
    private double plusDi = 0.0;
    private double minusDi = 0.0;

    public AdxDmiCalc(double priceEpsilon) {
        this.priceEpsilon = priceEpsilon;
    }

    public record AdxSnapshot(double adx, double deltaAdx, double plusDi, double minusDi, boolean ready) {}

    public AdxSnapshot onClosedBar(double high, double low, double close) {
        barCount++;
        if (barCount == 1) {
            prevHigh = high;
            prevLow = low;
            prevClose = close;
            return new AdxSnapshot(0.0, 0.0, 0.0, 0.0, false);
        }

        double tr = computeTr(high, low, prevClose);
        double upMove = high - prevHigh;
        double downMove = prevLow - low;
        double plusDm = (upMove > downMove && upMove > 0.0) ? upMove : 0.0;
        double minusDm = (downMove > upMove && downMove > 0.0) ? downMove : 0.0;

        prevHigh = high;
        prevLow = low;
        prevClose = close;

        int trIdx = barCount - 1;
        if (trIdx < PERIOD) {
            sumTr += tr;
            sumPlusDm += plusDm;
            sumMinusDm += minusDm;
            return new AdxSnapshot(0.0, 0.0, 0.0, 0.0, false);
        } else if (trIdx == PERIOD) {
            smTr = sumTr + tr;
            smPlusDm = sumPlusDm + plusDm;
            smMinusDm = sumMinusDm + minusDm;
        } else {
            smTr = smTr - (smTr / PERIOD) + tr;
            smPlusDm = smPlusDm - (smPlusDm / PERIOD) + plusDm;
            smMinusDm = smMinusDm - (smMinusDm / PERIOD) + minusDm;
        }

        double denomTr = Math.max(smTr, priceEpsilon);
        plusDi = 100.0 * (smPlusDm / denomTr);
        minusDi = 100.0 * (smMinusDm / denomTr);
        double diSum = plusDi + minusDi;
        double dx = diSum < 1e-9 ? 0.0 : 100.0 * Math.abs(plusDi - minusDi) / diSum;

        dxCount++;
        if (dxCount < PERIOD) {
            sumDx += dx;
            // Provide early smooth proxy while ADX finishes seeding so warmup=20 has valid ADX
            double earlyAdx = sumDx / dxCount;
            double prev = Double.isNaN(adx) ? earlyAdx : adx;
            prevAdx = prev;
            adx = earlyAdx;
            return new AdxSnapshot(adx, adx - prevAdx, plusDi, minusDi, dxCount >= 6);
        } else if (dxCount == PERIOD) {
            prevAdx = Double.isNaN(adx) ? (sumDx + dx) / PERIOD : adx;
            adx = (sumDx + dx) / PERIOD;
        } else {
            prevAdx = adx;
            adx = ((adx * (PERIOD - 1)) + dx) / PERIOD;
        }

        return new AdxSnapshot(adx, adx - prevAdx, plusDi, minusDi, true);
    }

    /**
     * Non-mutating provisional preview using the current unclosed bar.
     */
    public AdxSnapshot previewProvisional(double high, double low, double close) {
        if (barCount < PERIOD + 1 || Double.isNaN(adx)) {
            return current();
        }
        double tr = computeTr(high, low, prevClose);
        double upMove = high - prevHigh;
        double downMove = prevLow - low;
        double plusDm = (upMove > downMove && upMove > 0.0) ? upMove : 0.0;
        double minusDm = (downMove > upMove && downMove > 0.0) ? downMove : 0.0;

        double pSmTr = smTr - (smTr / PERIOD) + tr;
        double pSmPlus = smPlusDm - (smPlusDm / PERIOD) + plusDm;
        double pSmMinus = smMinusDm - (smMinusDm / PERIOD) + minusDm;

        double denomTr = Math.max(pSmTr, priceEpsilon);
        double pPlusDi = 100.0 * (pSmPlus / denomTr);
        double pMinusDi = 100.0 * (pSmMinus / denomTr);
        double diSum = pPlusDi + pMinusDi;
        double dx = diSum < 1e-9 ? 0.0 : 100.0 * Math.abs(pPlusDi - pMinusDi) / diSum;

        double pAdx = dxCount >= PERIOD
                ? ((adx * (PERIOD - 1)) + dx) / PERIOD
                : (sumDx + dx) / (dxCount + 1);
        return new AdxSnapshot(pAdx, pAdx - adx, pPlusDi, pMinusDi, true);
    }

    public AdxSnapshot current() {
        double curAdx = Double.isNaN(adx) ? 0.0 : adx;
        double curPrev = Double.isNaN(prevAdx) ? curAdx : prevAdx;
        return new AdxSnapshot(curAdx, curAdx - curPrev, plusDi, minusDi, dxCount >= 6);
    }

    private static double computeTr(double high, double low, double prevClose) {
        double hl = high - low;
        double hc = Math.abs(high - prevClose);
        double lc = Math.abs(low - prevClose);
        return Math.max(hl, Math.max(hc, lc));
    }
}
