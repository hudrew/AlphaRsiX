package com.quant.alpharsix.backtest.metrics;

import java.util.Arrays;

/**
 * Statistical significance utilities: Welch's two-sample t-test (p-value), Cohen's d, and quantiles.
 */
public final class StatSignificanceCalc {
    private StatSignificanceCalc() {}

    public record TwoSampleTest(double meanA, double meanB, double diff, double tStat, double pValue, double cohenD) {}

    public static TwoSampleTest welchTTest(double[] a, double[] b) {
        if (a == null || b == null || a.length < 2 || b.length < 2) {
            double ma = mean(a);
            double mb = mean(b);
            return new TwoSampleTest(ma, mb, ma - mb, 0.0, 1.0, 0.0);
        }
        double ma = mean(a);
        double mb = mean(b);
        double va = variance(a, ma);
        double vb = variance(b, mb);
        double se = Math.sqrt(va / a.length + vb / b.length);
        double pooledSd = Math.sqrt(((a.length - 1) * va + (b.length - 1) * vb) / Math.max(1, a.length + b.length - 2));
        double cohenD = pooledSd > 1e-12 ? (ma - mb) / pooledSd : 0.0;

        if (se < 1e-12) {
            return new TwoSampleTest(ma, mb, ma - mb, 0.0, 1.0, cohenD);
        }
        double t = (ma - mb) / se;
        double num = Math.pow(va / a.length + vb / b.length, 2);
        double den = Math.pow(va / a.length, 2) / (a.length - 1) + Math.pow(vb / b.length, 2) / (b.length - 1);
        double df = den > 1e-12 ? Math.max(1.0, num / den) : (a.length + b.length - 2);
        double pVal = twoTailedStudentTPValue(Math.abs(t), df);
        return new TwoSampleTest(ma, mb, ma - mb, t, pVal, cohenD);
    }

    public static double mean(double[] arr) {
        if (arr == null || arr.length == 0) return 0.0;
        double s = 0.0;
        for (double v : arr) s += v;
        return s / arr.length;
    }

    public static double variance(double[] arr, double mean) {
        if (arr == null || arr.length < 2) return 0.0;
        double s = 0.0;
        for (double v : arr) {
            double d = v - mean;
            s += d * d;
        }
        return s / (arr.length - 1);
    }

    public static double percentile(double[] values, double pct) {
        if (values == null || values.length == 0) return 0.0;
        double[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        double idx = Math.max(0.0, Math.min(1.0, pct)) * (copy.length - 1);
        int lo = (int) Math.floor(idx);
        int hi = (int) Math.ceil(idx);
        if (lo == hi) return copy[lo];
        return copy[lo] + (copy[hi] - copy[lo]) * (idx - lo);
    }

    /**
     * Accurate two-tailed Student-t p-value via normal approximation for large df and regularized beta for small df.
     */
    private static double twoTailedStudentTPValue(double absT, double df) {
        if (!Double.isFinite(absT)) return 0.0;
        if (df > 100.0) {
            // Cornish-Fisher / standard normal tail
            double z = absT * (1.0 - 1.0 / (4.0 * df));
            return Math.max(0.0, Math.min(1.0, erfc(z / Math.sqrt(2.0))));
        }
        double x = df / (df + absT * absT);
        double p = regularizedIncompleteBeta(x, df * 0.5, 0.5);
        return Math.max(0.0, Math.min(1.0, p));
    }

    private static double erfc(double x) {
        // Abramowitz & Stegun 7.1.26 approximation (max error 1.5e-7)
        double z = Math.abs(x);
        double t = 1.0 / (1.0 + 0.5 * z);
        double ans = t * Math.exp(-z * z - 1.26551223
                + t * (1.00002368
                + t * (0.37409196
                + t * (0.09678418
                + t * (-0.18628806
                + t * (0.27886807
                + t * (-1.13520398
                + t * (1.48851587
                + t * (-0.82215223
                + t * 0.17087277)))))))));
        return x >= 0.0 ? ans : 2.0 - ans;
    }

    private static double regularizedIncompleteBeta(double x, double a, double b) {
        if (x <= 0.0) return 0.0;
        if (x >= 1.0) return 1.0;
        double bt = Math.exp(logGamma(a + b) - logGamma(a) - logGamma(b) + a * Math.log(x) + b * Math.log(1.0 - x));
        if (x < (a + 1.0) / (a + b + 2.0)) {
            return bt * betacf(x, a, b) / a;
        }
        return 1.0 - bt * betacf(1.0 - x, b, a) / b;
    }

    private static double betacf(double x, double a, double b) {
        int maxIter = 100;
        double eps = 3.0e-7;
        double fpmin = 1.0e-30;
        double qab = a + b;
        double qap = a + 1.0;
        double qam = a - 1.0;
        double c = 1.0;
        double d = 1.0 - qab * x / qap;
        if (Math.abs(d) < fpmin) d = fpmin;
        d = 1.0 / d;
        double h = d;
        for (int m = 1; m <= maxIter; m++) {
            int m2 = 2 * m;
            double aa = m * (b - m) * x / ((qam + m2) * (a + m2));
            d = 1.0 + aa * d;
            if (Math.abs(d) < fpmin) d = fpmin;
            c = 1.0 + aa / c;
            if (Math.abs(c) < fpmin) c = fpmin;
            d = 1.0 / d;
            h *= d * c;
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2));
            d = 1.0 + aa * d;
            if (Math.abs(d) < fpmin) d = fpmin;
            c = 1.0 + aa / c;
            if (Math.abs(c) < fpmin) c = fpmin;
            d = 1.0 / d;
            double del = d * c;
            h *= del;
            if (Math.abs(del - 1.0) < eps) break;
        }
        return h;
    }

    private static double logGamma(double z) {
        double[] p = {
                676.5203681218851, -1259.1392167224028, 771.32342877765313,
                -176.61502916214059, 12.507343278686905, -0.13857109526572012,
                9.9843695780195716e-6, 1.5056327351493116e-7
        };
        double x = 0.99999999999980993;
        double zm1 = z - 1.0;
        for (int i = 0; i < p.length; i++) x += p[i] / (zm1 + i + 1.0);
        double t = zm1 + 7.5;
        return 0.5 * Math.log(2.0 * Math.PI) + (zm1 + 0.5) * Math.log(t) - t + Math.log(x);
    }
}
