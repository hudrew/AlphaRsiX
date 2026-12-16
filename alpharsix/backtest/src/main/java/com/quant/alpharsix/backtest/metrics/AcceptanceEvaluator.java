package com.quant.alpharsix.backtest.metrics;

import com.quant.alpharsix.backtest.labeler.BarGroundTruthLabeler;
import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.labeler.MicroGroundTruthLabeler;
import com.quant.alpharsix.backtest.signal.ForwardSeparationAnalyzer;
import com.quant.alpharsix.backtest.signal.HaltToxicityAnalyzer;
import com.quant.alpharsix.backtest.signal.StandardHorizonSignalProbe;
import com.quant.alpharsix.backtest.signal.UnconditionalBaseline;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.util.ArrayList;
import java.util.List;

/**
 * Evaluates all 3 strategy-agnostic dimensions on CompactEvalSeries and checks Phase 1 L1/L2/L3 Go/No-Go redlines.
 */
public final class AcceptanceEvaluator {
    private AcceptanceEvaluator() {}

    public record GateCheck(String name, boolean passed, String actual, String threshold) {}

    public record TimeframeEvalResult(
            Timeframe timeframe,
            String splitType, // IS or OOS
            int sampleCount,
            ConfusionMatrix confusionMatrix,
            ConfusionMatrix aiConfusionMatrix,
            EpisodeLagAnalyzer.EpisodeStats trendEpisodes,
            EpisodeLagAnalyzer.EpisodeStats chopEpisodes,
            double flipRate,
            ForwardSeparationAnalyzer.SeparationResult separation,
            HaltToxicityAnalyzer.HaltToxicityResult haltToxicity,
            StandardHorizonSignalProbe.SignalProbeResult quantSignalProbe,
            StandardHorizonSignalProbe.SignalProbeResult aiSignalProbe,
            UnconditionalBaseline.BaselineResult baseline,
            List<GateCheck> gates,
            boolean allGatesPassed,
            boolean diagnosticOnly,
            int directionalTrendHits,
            int directionalTrendPredictions
    ) {
        public double directionalTrendPrecision() {
            return directionalTrendPredictions == 0 ? 0.0 : (double) directionalTrendHits / directionalTrendPredictions;
        }
    }

    public static TimeframeEvalResult evaluate(
            CompactEvalSeries points,
            Timeframe tf,
            String splitType,
            InstrumentSpec spec
    ) {
        if (tf == Timeframe.MICRO) {
            MicroGroundTruthLabeler.label(points, spec.priceEpsilon());
        } else {
            BarGroundTruthLabeler.label(points, tf, spec.priceEpsilon());
        }

        ConfusionMatrix cm = new ConfusionMatrix();
        ConfusionMatrix aiCm = new ConfusionMatrix();
        int n = points.size();
        int directionalHits = 0;
        int directionalPredictions = 0;
        for (int i = 0; i < n; i++) {
            if (!points.isValidHorizon(i) || points.truthAlpharsix(i) == null) continue;
            MarketAlpharsix truth = points.truthAlpharsix(i);
            MarketAlpharsix pred = points.predictedAlpharsix(i);
            cm.record(truth, pred);
            if (pred == MarketAlpharsix.HIGH_VOL_TREND) {
                directionalPredictions++;
                if (truth == pred && points.truthDirection(i) != MarketDirection.NEUTRAL
                        && points.truthDirection(i) == points.predictedDirection(i)) directionalHits++;
            }
            MarketAlpharsix aiReg = points.aiEffectiveAlpharsix(i) != null ? points.aiEffectiveAlpharsix(i) : pred;
            aiCm.record(truth, aiReg);
        }

        boolean useSeconds = (tf == Timeframe.MICRO);
        EpisodeLagAnalyzer.EpisodeStats trendEp = EpisodeLagAnalyzer.analyze(points, MarketAlpharsix.HIGH_VOL_TREND, useSeconds);
        EpisodeLagAnalyzer.EpisodeStats chopEp = EpisodeLagAnalyzer.analyze(points, MarketAlpharsix.HIGH_VOL_CHOP, useSeconds);
        double flipRate = FlipRateAnalyzer.computeFlipRate(points, tf);

        ForwardSeparationAnalyzer.SeparationResult sep = ForwardSeparationAnalyzer.analyze(points, tf, spec.priceEpsilon());
        HaltToxicityAnalyzer.HaltToxicityResult haltTox = (tf == Timeframe.MICRO)
                ? HaltToxicityAnalyzer.analyze(points, spec)
                : new HaltToxicityAnalyzer.HaltToxicityResult(0.0, 0, 0, 1.0);

        StandardHorizonSignalProbe.SignalProbeResult quantProbe =
                StandardHorizonSignalProbe.evaluate(points, tf, spec, false);
        StandardHorizonSignalProbe.SignalProbeResult aiProbe =
                StandardHorizonSignalProbe.evaluate(points, tf, spec, true);
        UnconditionalBaseline.BaselineResult baseline =
                UnconditionalBaseline.evaluate(points, tf, spec);

        double directionalPrecision = directionalPredictions == 0 ? 0.0 : (double) directionalHits / directionalPredictions;
        List<GateCheck> gates = new ArrayList<>();
        boolean diagnosticOnly = false;

        if (tf == Timeframe.MICRO) {
            // Section 7.1: 6 Hard Gates for MICRO
            double tp = directionalPrecision;
            double cp = cm.precision(MarketAlpharsix.HIGH_VOL_CHOP);
            double tof = cm.trendOppositeFalseAlarmRate();
            double cof = cm.chopOppositeFalseAlarmRate();
            gates.add(new GateCheck(
                    "L1-1 Precision & Low Opposite False Alarm",
                    tp >= 0.60 && cp >= 0.60 && tof < 0.15 && cof < 0.15,
                    String.format("TREND=%.1f%% CHOP=%.1f%% OppFA=%.1f%%/%.1f%%", tp * 100, cp * 100, tof * 100, cof * 100),
                    "Prec>=60%, OppFA<15%"
            ));
            gates.add(new GateCheck(
                    "L1-2 Episode Recall & Coverage",
                    trendEp.episodeRecall() >= 0.25 && chopEp.episodeRecall() >= 0.25
                            && trendEp.predictedEpisodes() >= 50 && chopEp.predictedEpisodes() >= 50,
                    String.format("Recall=%.1f%%/%.1f%% Ep=%d/%d", trendEp.episodeRecall() * 100, chopEp.episodeRecall() * 100,
                            trendEp.predictedEpisodes(), chopEp.predictedEpisodes()),
                    "Recall>=25%, Episodes>=50"
            ));
            gates.add(new GateCheck(
                    "L1-3 Lag & Flip Stability",
                    trendEp.meanLag() <= 15.0 && trendEp.p90Lag() <= 30.0 && flipRate <= 6.0,
                    String.format("MeanLag=%.1fs P90=%.1fs Flips=%.2f/h", trendEp.meanLag(), trendEp.p90Lag(), flipRate),
                    "Mean<=15s, P90<=30s, Flips<=6/h"
            ));
            gates.add(new GateCheck(
                    "L1-4 Forward Separation Delta_TC",
                    sep.trendMeanFwdReturnAtr() > 0.0 && sep.chopMeanFwdReturnAtr() < 0.0
                            && sep.deltaTcAtr() >= 0.25 && sep.returnInference().sufficient() && sep.deltaTcPValue() < 0.01 && sep.volHierarchyOrdered(),
                    String.format("DeltaTC=%.3f ATR (p=%.4f)", sep.deltaTcAtr(), sep.deltaTcPValue()),
                    "DeltaTC>=0.25 ATR, p<0.01"
            ));
            gates.add(new GateCheck(
                    "L1-5 HALT Toxicity Avoidance",
                    haltTox.totalToxicMoments() > 0 && haltTox.haltTimeShare() <= 0.15
                            && haltTox.toxicityCaptureRate() >= 0.70,
                    haltTox.totalToxicMoments() == 0 ? "N/A: no toxic samples"
                            : String.format("Time=%.1f%% Capture=%.1f%% (%d/%d)", haltTox.haltTimeShare() * 100,
                                    haltTox.toxicityCaptureRate() * 100, haltTox.capturedToxicMoments(), haltTox.totalToxicMoments()),
                    "Time<=15%, Capture>=70%"
            ));
            double basePf = Math.max(baseline.unconditionalNormal().profitFactor(), baseline.staticActiveSessionNormal().profitFactor());
            boolean pfLiftOk = basePf <= 0.01
                    ? quantProbe.fixedNormal().profitFactor() > 1.0
                    : quantProbe.fixedNormal().profitFactor() >= basePf * 1.15;
            gates.add(new GateCheck(
                    "L1-6 Standard Signal Net Edge",
                    quantProbe.fixedNormal().netExpectancyUsd() > 0.0
                            && quantProbe.fixedStress().netExpectancyUsd() > 0.0 && pfLiftOk,
                    String.format("Norm=$%.2f Stress=$%.2f PF=%.2f(Base=%.2f)",
                            quantProbe.fixedNormal().netExpectancyUsd(), quantProbe.fixedStress().netExpectancyUsd(),
                            quantProbe.fixedNormal().profitFactor(), basePf),
                    "Norm>0, Stress>0, PF+15%"
            ));
        } else if (tf.isIntraday()) {
            // Section 7.2: Per-timeframe L2 gates, with M5 used for the H1 confluence check.
            double tp = directionalPrecision;
            double cp = cm.precision(MarketAlpharsix.HIGH_VOL_CHOP);
            double tof = cm.trendOppositeFalseAlarmRate();
            double cof = cm.chopOppositeFalseAlarmRate();
            gates.add(new GateCheck(
                    "L2-1 Precision & Low Opposite False Alarm",
                    tp >= 0.58 && cp >= 0.58 && tof < 0.15 && cof < 0.15,
                    String.format("TREND=%.1f%% CHOP=%.1f%% OppFA=%.1f%%/%.1f%%", tp * 100, cp * 100, tof * 100, cof * 100),
                    "Prec>=58%, OppFA<15%"
            ));
            gates.add(new GateCheck(
                    "L2-2 Bar Lag & Flip Stability",
                    trendEp.detectedEpisodes() > 0 && trendEp.meanLag() <= 1.5 && flipRate <= 1.5,
                    String.format("MeanLag=%.2f bars Flips=%.2f/10bar", trendEp.meanLag(), flipRate),
                    "MeanLag<=1.5 bar, Flips<=1.5/10bar"
            ));
            gates.add(new GateCheck(
                    "L2-3 Forward Separation Delta_TC",
                    sep.volHierarchyOrdered() && sep.deltaTcAtr() >= 0.30 && sep.returnInference().sufficient() && sep.deltaTcPValue() < 0.05,
                    String.format("DeltaTC=%.3f ATR (p=%.4f)", sep.deltaTcAtr(), sep.deltaTcPValue()),
                    "DeltaTC>=0.30 ATR, p<0.05"
            ));
            if (tf == Timeframe.M5) {
                boolean mtfLift = sep.alignedWithH1Samples() > 0 && sep.conflictWithH1Samples() > 0
                        && sep.alignedWithH1ReturnAtr() > sep.conflictWithH1ReturnAtr()
                        && sep.alignedWithH1WinRate() > sep.conflictWithH1WinRate();
                gates.add(new GateCheck(
                        "L2-4 MTF H1 Confluence Lift",
                        mtfLift,
                        String.format("Align=%.3f ATR (%.1f%%, n=%d) vs Conflict=%.3f ATR (%.1f%%, n=%d)",
                                sep.alignedWithH1ReturnAtr(), sep.alignedWithH1WinRate() * 100, sep.alignedWithH1Samples(),
                                sep.conflictWithH1ReturnAtr(), sep.conflictWithH1WinRate() * 100, sep.conflictWithH1Samples()),
                        "Both groups sampled; aligned return and win rate each > conflict"
                ));
            }
        } else {
            // Section 7.3: L3 Macro (H4/D1) diagnostic unless multi-year bars (>= 500 bars)
            diagnosticOnly = points.size() < 500;
            gates.add(new GateCheck(
                    "L3-1 Macro Vol Hierarchy & Direction Consistency",
                    sep.volHierarchyOrdered() && sep.deltaTcAtr() >= (diagnosticOnly ? 0.0 : 0.30),
                    String.format("VolOrdered=%s DeltaTC=%.3f ATR (n=%d)", sep.volHierarchyOrdered(), sep.deltaTcAtr(), points.size()),
                    diagnosticOnly ? "Diagnostic (<500 bars)" : "VolOrdered & DeltaTC>=0.30"
            ));
        }

        boolean allPassed = gates.stream().allMatch(GateCheck::passed);
        return new TimeframeEvalResult(
                tf, splitType, points.size(), cm, aiCm, trendEp, chopEp, flipRate,
                sep, haltTox, quantProbe, aiProbe, baseline, gates, allPassed, diagnosticOnly, directionalHits, directionalPredictions
        );
    }
}
