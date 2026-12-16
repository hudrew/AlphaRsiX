package com.quant.alpharsix.engine.feature;

/**
 * Online Bayesian Changepoint Detection (BOCPD, Adams & MacKay 2007)
 * using Normal-Inverse-Gamma conjugate prior on ATR-normalized 5s log returns.
 * Zero-allocation update path using primitive double arrays.
 */
public final class BocpdDetector {
    private final double mu0;
    private final double kappa0;
    private final double alpha0;
    private final double beta0;
    private final double hazard;
    private final int maxRunLength;

    private double[] runLengthProbs;
    private double[] nextProbs;
    private double[] mu;
    private double[] kappa;
    private double[] alpha;
    private double[] beta;
    private double[] nextMu;
    private double[] nextKappa;
    private double[] nextAlpha;
    private double[] nextBeta;

    private int activeMaxLen;
    private int effectiveSteps;
    private double latestCpProb = 0.0;

    public BocpdDetector(
            double mu0,
            double kappa0,
            double alpha0,
            double beta0,
            double hazardLambda,
            int maxRunLength
    ) {
        this.mu0 = mu0;
        this.kappa0 = kappa0;
        this.alpha0 = alpha0;
        this.beta0 = beta0;
        this.hazard = 1.0 / Math.max(hazardLambda, 1.0);
        this.maxRunLength = Math.max(maxRunLength, 10);

        int cap = this.maxRunLength + 2;
        this.runLengthProbs = new double[cap];
        this.nextProbs = new double[cap];
        this.mu = new double[cap];
        this.kappa = new double[cap];
        this.alpha = new double[cap];
        this.beta = new double[cap];
        this.nextMu = new double[cap];
        this.nextKappa = new double[cap];
        this.nextAlpha = new double[cap];
        this.nextBeta = new double[cap];
        reset();
    }

    public void reset() {
        for (int i = 0; i < runLengthProbs.length; i++) {
            runLengthProbs[i] = 0.0;
        }
        runLengthProbs[0] = 1.0;
        mu[0] = mu0;
        kappa[0] = kappa0;
        alpha[0] = alpha0;
        beta[0] = beta0;
        activeMaxLen = 0;
        effectiveSteps = 0;
        latestCpProb = 0.0;
    }

    /**
     * Ingest one ATR-normalized 5s return observation and return 15s cumulative changepoint probability
     * P_cp = sum_{r=0..2} P(r_t = r | x_{1:t}).
     */
    public double update(double x) {
        if (!Double.isFinite(x)) {
            return latestCpProb;
        }
        // Clamp extreme numerical outliers for Student-t stability
        double obs = Math.max(-25.0, Math.min(25.0, x));

        int prevMax = activeMaxLen;
        int newMax = Math.min(prevMax + 1, maxRunLength);

        double cpMass = 0.0;
        double totalMass = 0.0;

        for (int r = 0; r <= newMax; r++) {
            nextProbs[r] = 0.0;
        }

        for (int r = 0; r <= prevMax; r++) {
            double pr = runLengthProbs[r];
            if (pr <= 1e-18) {
                continue;
            }
            double predPdf = studentTPdf(obs, mu[r], kappa[r], alpha[r], beta[r]);
            double weighted = pr * predPdf;

            // Changepoint branch (r_t = 0)
            cpMass += weighted * hazard;

            int nextR = Math.min(r + 1, maxRunLength);
            double growthMass = weighted * (1.0 - hazard);
            if (growthMass > 0.0) {
                combineGrowthPosterior(r, nextR, obs, growthMass);
            }
        }

        nextProbs[0] = cpMass;
        for (int r = 0; r <= newMax; r++) {
            totalMass += nextProbs[r];
        }

        if (totalMass <= 1e-300 || !Double.isFinite(totalMass)) {
            reset();
            return latestCpProb;
        }

        double invTotal = 1.0 / totalMass;
        for (int r = 0; r <= newMax; r++) {
            nextProbs[r] *= invTotal;
        }

        // Update conjugate sufficient statistics
        nextMu[0] = mu0;
        nextKappa[0] = kappa0;
        nextAlpha[0] = alpha0;
        nextBeta[0] = beta0;

        // Swap buffers
        double[] tmp;
        tmp = runLengthProbs; runLengthProbs = nextProbs; nextProbs = tmp;
        tmp = mu; mu = nextMu; nextMu = tmp;
        tmp = kappa; kappa = nextKappa; nextKappa = tmp;
        tmp = alpha; alpha = nextAlpha; nextAlpha = tmp;
        tmp = beta; beta = nextBeta; nextBeta = tmp;
        activeMaxLen = newMax;

        if (effectiveSteps < 3 && ++effectiveSteps < 3) return 0.0;
        double cp = runLengthProbs[0];
        if (newMax >= 1) cp += runLengthProbs[1];
        if (newMax >= 2) cp += runLengthProbs[2];
        latestCpProb = Math.max(0.0, Math.min(1.0, cp));
        return latestCpProb;
    }

    // The cap combines two growth branches. Project their mixture into one
    // Normal-Inverse-Gamma posterior using branch-mass-weighted parameters.
    private void combineGrowthPosterior(int previous, int next, double obs, double mass) {
        double k = kappa[previous];
        double mean = mu[previous];
        double diff = obs - mean;
        double mergedMass = nextProbs[next] + mass;
        double incoming = mass / mergedMass;
        double retained = 1.0 - incoming;
        nextMu[next] = retained * nextMu[next] + incoming * (mean + diff / (k + 1.0));
        nextKappa[next] = retained * nextKappa[next] + incoming * (k + 1.0);
        nextAlpha[next] = retained * nextAlpha[next] + incoming * (alpha[previous] + 0.5);
        nextBeta[next] = retained * nextBeta[next]
                + incoming * (beta[previous] + 0.5 * k * diff * diff / (k + 1.0));
        nextProbs[next] = mergedMass;
    }

    public double latestChangepointProb() {
        return latestCpProb;
    }

    private static double studentTPdf(double x, double m, double k, double a, double b) {
        double df = 2.0 * a;
        double varScale = (b * (k + 1.0)) / (a * k);
        if (varScale <= 1e-12) {
            varScale = 1e-12;
        }
        double z2 = ((x - m) * (x - m)) / (df * varScale);
        double logNorm = logGamma(0.5 * (df + 1.0)) - logGamma(0.5 * df)
                - 0.5 * Math.log(df * Math.PI * varScale);
        double logPdf = logNorm - 0.5 * (df + 1.0) * Math.log1p(z2);
        return Math.exp(Math.max(-60.0, logPdf));
    }

    /**
     * Lanczos approximation for log-Gamma(z), accurate to ~1e-13 for z > 0.
     */
    private static double logGamma(double z) {
        double[] p = {
                676.5203681218851, -1259.1392167224028, 771.32342877765313,
                -176.61502916214059, 12.507343278686905, -0.13857109526572012,
                9.9843695780195716e-6, 1.5056327351493116e-7
        };
        double x = 0.99999999999980993;
        double zm1 = z - 1.0;
        for (int i = 0; i < p.length; i++) {
            x += p[i] / (zm1 + i + 1.0);
        }
        double t = zm1 + 7.5;
        return 0.5 * Math.log(2.0 * Math.PI) + (zm1 + 0.5) * Math.log(t) - t + Math.log(x);
    }
}
