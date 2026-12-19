package com.quant.alpharsix.engine;

import com.quant.alpharsix.engine.buffer.RollingMedianWindow;
import com.quant.alpharsix.engine.feature.AdxDmiCalc;
import com.quant.alpharsix.engine.feature.BocpdDetector;
import com.quant.alpharsix.engine.feature.ChoppinessCalc;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FeatureCalculatorsTest {

    @Test
    void rollingMedianWindowExactMedianAndPercentile() {
        RollingMedianWindow w = new RollingMedianWindow(5);
        w.add(10.0);
        w.add(2.0);
        w.add(8.0);
        w.add(4.0);
        w.add(6.0);
        assertEquals(6.0, w.median(), 1e-9);
        assertEquals(0.6, w.percentileRank(6.0), 1e-9);

        // Evicts 10.0, inserts 100.0 -> {2,4,6,8,100} -> median stays 6.0 (outlier-resistant!)
        w.add(100.0);
        assertEquals(6.0, w.median(), 1e-9);
        assertEquals(1.0, w.percentileRank(100.0), 1e-9);

        // Evicts 2.0, inserts 1.0 (value < evicted) -> {1,4,6,8,100}
        w.add(1.0);
        assertEquals(6.0, w.median(), 1e-9);
        assertEquals(0.2, w.percentileRank(1.0), 1e-9);

        // Evicts 8.0, inserts 8.0 (value == evicted) -> unchanged
        w.add(8.0);
        assertEquals(6.0, w.median(), 1e-9);

        // Drift resistance across wrap-around with large/small magnitudes
        RollingMedianWindow driftWin = new RollingMedianWindow(4);
        for (int i = 0; i < 1000; i++) {
            driftWin.add(1e9);
            driftWin.add(0.1);
            driftWin.add(0.2);
            driftWin.add(0.3);
        }
        for (int i = 0; i < 4; i++) {
            driftWin.add(0.5);
        }
        assertEquals(0.5, driftWin.mean(), 1e-12);
        assertEquals(0.5, driftWin.median(), 1e-12);
    }

    @Test
    void bocpdDetectsSuddenAlpharsixShift() {
        BocpdDetector bocpd = new BocpdDetector(0.0, 0.1, 1.0, 0.5, 60.0, 120);
        // Feed 40 calm zero-mean small observations
        double calmP = 0.0;
        for (int i = 0; i < 40; i++) {
            calmP = bocpd.update((i % 2 == 0 ? 0.05 : -0.05));
        }
        assertTrue(calmP < 0.25, "Calm alpharsix should have low changepoint probability, got " + calmP);

        // Inject sharp breakout shock (+6 sigma)
        double shockP = bocpd.update(6.0);
        double shockP2 = bocpd.update(5.5);
        assertTrue(Math.max(shockP, shockP2) > 0.50,
                "Sudden structural shock must spike BOCPD changepoint prob, got " + shockP + ", " + shockP2);
    }

    @Test
    void adxAndChoppinessDistinguishTrendFromChop() {
        AdxDmiCalc trendAdx = new AdxDmiCalc(0.0001);
        double p = 1.1000;
        for (int i = 0; i < 35; i++) {
            p += 0.0010;
            trendAdx.onClosedBar(p + 0.0002, p - 0.0001, p);
        }
        assertTrue(trendAdx.current().adx() > 35.0, "Steady uptrend should yield high ADX");
        assertTrue(trendAdx.current().plusDi() > trendAdx.current().minusDi());

        // Straight trending 14 bars -> low CHOP
        double[] hi = new double[14];
        double[] lo = new double[14];
        double[] tr = new double[14];
        for (int i = 0; i < 14; i++) {
            lo[i] = 100.0 + i;
            hi[i] = 101.0 + i;
            tr[i] = 1.0;
        }
        double trendChop = ChoppinessCalc.computeChoppiness14(hi, lo, tr, 14, 0.01);
        assertTrue(trendChop < 30.0, "Straight trend must have low CHOP, got " + trendChop);
    }
}
