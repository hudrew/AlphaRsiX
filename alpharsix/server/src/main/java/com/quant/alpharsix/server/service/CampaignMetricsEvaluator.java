package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.round4;

/**
 * Pure statistical gate evaluator, cross-strategy correlation calculator, and slippage-cost estimator
 * extracted from {@link AlphaRsiCampaignOrchestrator} (Architecture Refactoring Plan P1-A1).
 *
 * <p>Delegates primary gate evaluation to the Python AI Harness sidecar as the single statistical
 * source of truth and retains an equivalent deterministic Java fallback when the sidecar is offline.</p>
 */
@Slf4j
final class CampaignMetricsEvaluator {

    private final AlphaRsiStore store;
    private final AlphaRsiSidecarClient sidecarClient;

    CampaignMetricsEvaluator(AlphaRsiStore store, AlphaRsiSidecarClient sidecarClient) {
        this.store = store;
        this.sidecarClient = sidecarClient;
    }

    Map<String, Object> evaluateGates(
            AlphaRsiDtos.StepCampaignRequest req,
            int totalTrialsN,
            int profileCumulativeN,
            AlphaRsiDtos.HarnessConfig cfg) {
        return evaluateGates(req, totalTrialsN, profileCumulativeN, cfg, 0.0, 1);
    }

    Map<String, Object> evaluateGates(
            AlphaRsiDtos.StepCampaignRequest req,
            int totalTrialsN,
            int profileCumulativeN,
            AlphaRsiDtos.HarnessConfig cfg,
            double extraCostRPerTrade,
            int ruleComplexityCount) {
        double pathSmoothness = computePathSmoothness(req.oosTradeReturns());
        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("oos_trades", req.oosTrades());
        pyPayload.put("is_expectancy", req.isExpectancy());
        pyPayload.put("oos_expectancy", req.oosExpectancy());
        pyPayload.put("wfa_profitable_fold_ratio", req.wfaProfitableFoldRatio());
        pyPayload.put("stress_expectancy", req.stressExpectancy());
        pyPayload.put("stress_pf", req.stressPf());
        pyPayload.put("center_fitness", req.centerFitness());
        pyPayload.put("plateau_neighbor_avg_fitness", req.plateauNeighborAvgFitness());
        pyPayload.put("plateau_has_cliff_loss", req.plateauHasCliffLoss());
        pyPayload.put("oos_calmar", req.oosCalmar());
        pyPayload.put("oos_pf", req.oosPf());
        pyPayload.put("dd_penalty", req.ddPenalty() != null ? req.ddPenalty() : 1.0);
        pyPayload.put("total_trials_n", totalTrialsN);
        pyPayload.put("profile_cumulative_trials_n", profileCumulativeN);
        pyPayload.put("path_smoothness", pathSmoothness);
        pyPayload.put("extra_cost_r_per_trade", Math.max(0.0, extraCostRPerTrade));
        pyPayload.put("rule_complexity_count", Math.max(1, ruleComplexityCount));
        if (req.oosTradeReturns() != null) pyPayload.put("oos_trade_returns", req.oosTradeReturns());
        if (req.maxCorrExisting() != null) pyPayload.put("max_corr_existing", req.maxCorrExisting());
        if (req.skipPlateau() != null) pyPayload.put("skip_plateau", req.skipPlateau());
        Map<String, Object> policyPayload = new LinkedHashMap<>();
        policyPayload.put("min_oos_trades", cfg.minOosTrades());
        policyPayload.put("min_wfa_profitable_fold_ratio", cfg.minWfaProfitableFoldRatio());
        policyPayload.put("min_oos_is_expectancy_ratio", cfg.minOosIsExpectancyRatio());
        policyPayload.put("min_stress_pf", cfg.minStressPf());
        policyPayload.put("min_plateau_retention", cfg.minPlateauRetention());
        policyPayload.put("max_mutated_params", cfg.maxMutatedParams());
        policyPayload.put("trim_top_fraction", cfg.trimTopFraction() != null ? cfg.trimTopFraction() : 0.02);
        policyPayload.put("trim_min_count", cfg.trimMinCount() != null ? cfg.trimMinCount() : 3);
        policyPayload.put("max_correlation_existing", cfg.maxCorrelationExisting() != null ? cfg.maxCorrelationExisting() : 0.70);
        policyPayload.put("min_embargo_sec", cfg.minEmbargoSec() != null ? cfg.minEmbargoSec() : 3600);
        pyPayload.put("policy", policyPayload);

        var remoteGates = sidecarClient != null ? sidecarClient.evaluateGates(pyPayload) : java.util.Optional.<Map<String, Object>>empty();
        if (remoteGates.isPresent()) {
            return remoteGates.get();
        }
        log.warn("Python AI Harness unavailable for evaluate-gates, using Java deterministic gate fallback");

        return evaluateGatesDeterministicFallback(
                req, totalTrialsN, profileCumulativeN, cfg, extraCostRPerTrade, ruleComplexityCount, pathSmoothness);
    }

    static Map<String, Object> evaluateGatesDeterministicFallback(
            AlphaRsiDtos.StepCampaignRequest req,
            int totalTrialsN,
            int profileCumulativeN,
            AlphaRsiDtos.HarnessConfig cfg,
            double extraCostRPerTrade,
            int ruleComplexityCount,
            double pathSmoothness) {
        String rejectCode = null;
        String rejectDetail = null;
        if (req.oosTrades() < cfg.minOosTrades()) {
            rejectCode = "GATE_MIN_TRADES";
            rejectDetail = "Insufficient OOS trades: " + req.oosTrades() + " < " + cfg.minOosTrades();
        }
        if (rejectCode == null && req.oosTradeReturns() != null) {
            double trimFrac = cfg.trimTopFraction() != null ? cfg.trimTopFraction() : 0.02;
            int trimMin = cfg.trimMinCount() != null ? cfg.trimMinCount() : 3;
            double trimmed = computeTrimmedExpectancy(req.oosTradeReturns(), trimFrac, trimMin);
            if (trimmed <= 0.0) {
                rejectCode = "GATE_TRIMMED_EXPECTANCY";
                rejectDetail = "Outlier-dependent OOS returns: trimmed expectancy=" + round4(trimmed) + " <= 0";
            }
        }
        double decay = req.isExpectancy() > 1e-9 ? (req.oosExpectancy() / req.isExpectancy()) : 0.0;
        if (rejectCode == null && (req.wfaProfitableFoldRatio() < cfg.minWfaProfitableFoldRatio()
                || decay < cfg.minOosIsExpectancyRatio())) {
            rejectCode = "GATE_WFA_DECAY";
            rejectDetail = "WFA decay failed";
        }
        double effStressExp = req.stressExpectancy();
        double effStressPf = req.stressPf();
        if (extraCostRPerTrade > 1e-6 && req.oosTradeReturns() != null && !req.oosTradeReturns().isEmpty()) {
            double gw = 0.0, gl = 0.0, sum = 0.0;
            int cnt = 0;
            for (Double rObj : req.oosTradeReturns()) {
                if (rObj == null || !Double.isFinite(rObj)) continue;
                double adj = rObj - extraCostRPerTrade;
                sum += adj;
                if (adj > 0.0) gw += adj;
                else if (adj < 0.0) gl += Math.abs(adj);
                cnt++;
            }
            if (cnt > 0) {
                double cExp = sum / cnt;
                double cPf = gl > 1e-9 ? (gw / gl) : (gw > 0.0 ? 9.99 : 0.0);
                effStressExp = Math.min(effStressExp, cExp);
                effStressPf = Math.min(effStressPf, cPf);
            }
        }
        if (rejectCode == null && (effStressExp <= 0.0 || effStressPf < cfg.minStressPf())) {
            rejectCode = "GATE_STRESS_COST";
            rejectDetail = "Stress test failed";
        }
        boolean skipPlateau = Boolean.TRUE.equals(req.skipPlateau());
        double retention = req.centerFitness() > 1e-9 ? (req.plateauNeighborAvgFitness() / req.centerFitness()) : 0.0;
        if (rejectCode == null && !skipPlateau && (req.plateauHasCliffLoss() || retention < cfg.minPlateauRetention())) {
            rejectCode = "GATE_PLATEAU";
            rejectDetail = "Parameter plateau check failed";
        }
        double maxAllowedCorr = cfg.maxCorrelationExisting() != null ? cfg.maxCorrelationExisting() : 0.70;
        if (rejectCode == null && req.maxCorrExisting() != null && req.maxCorrExisting() > maxAllowedCorr) {
            rejectCode = "GATE_CORRELATION";
            rejectDetail = "Excessive correlation with active strategies: " + round4(req.maxCorrExisting()) + " > " + maxAllowedCorr;
        }
        int effN = Math.max(1, Math.max(totalTrialsN, profileCumulativeN));
        double deflated = Math.round((1.0 / (1.0 + 0.15 * Math.log(effN))) * 1_000_000.0) / 1_000_000.0;
        double ddPen = req.ddPenalty() != null ? Math.max(0.0, req.ddPenalty()) : 1.0;
        double corrPenalty = computeCorrelationPenalty(req.maxCorrExisting(), maxAllowedCorr);
        double compPenalty = 1.0 / (1.0 + 0.05 * Math.max(0, ruleComplexityCount - 3));
        double raw = Math.max(0.0, req.oosCalmar()) * Math.min(Math.max(0.0, req.oosPf()), 3.0)
                * Math.max(0.0, req.wfaProfitableFoldRatio()) * ddPen * pathSmoothness * corrPenalty * compPenalty;
        double fitness = rejectCode == null ? Math.round(raw * deflated * 1_000_000.0) / 1_000_000.0 : 0.0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", rejectCode == null);
        out.put("reject_code", rejectCode);
        out.put("reject_detail", rejectDetail);
        out.put("fitness_score", fitness);
        out.put("deflated_penalty", deflated);
        out.put("corr_penalty", corrPenalty);
        out.put("path_smoothness", pathSmoothness);
        Double oosTStat = computeOosTStat(req.oosTradeReturns());
        if (oosTStat != null) {
            out.put("oos_t_stat", oosTStat);
        }
        out.put("computed_by", "java-deterministic-fallback");
        return out;
    }

    static Double computeOosTStat(List<Double> returns) {
        if (returns == null) return null;
        List<Double> xs = returns.stream().filter(v -> v != null && Double.isFinite(v)).toList();
        int n = xs.size();
        if (n < 6) return null;
        double mean = xs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double sumSq = 0.0;
        for (double x : xs) {
            double d = x - mean;
            sumSq += d * d;
        }
        double var = sumSq / Math.max(1, n - 1);
        if (var <= 1e-12) {
            return Math.abs(mean) <= 1e-12 ? 0.0 : (mean > 0 ? 9.99 : -9.99);
        }
        return round4((mean / Math.sqrt(var)) * Math.sqrt(n));
    }

    static double computeCorrelationPenalty(Double maxCorrExisting, double maxAllowedCorr) {
        if (maxCorrExisting == null || maxCorrExisting <= maxAllowedCorr) return 1.0;
        if (maxCorrExisting >= 1.0 || maxAllowedCorr >= 1.0) return 0.0;
        return Math.round(Math.max(0.0, 1.0 - (maxCorrExisting - maxAllowedCorr) / (1.0 - maxAllowedCorr)) * 1_000_000.0) / 1_000_000.0;
    }

    static double computePathSmoothness(List<Double> returns) {
        if (returns == null || returns.size() < 4) return 1.0;
        double eq = 0.0;
        List<Double> curve = new ArrayList<>(returns.size());
        for (Double r : returns) {
            if (r != null && Double.isFinite(r)) {
                eq += r;
                curve.add(eq);
            }
        }
        int n = curve.size();
        if (n < 4) return 1.0;
        double meanX = (n - 1) / 2.0;
        double meanY = curve.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double cov = 0.0, varX = 0.0, varY = 0.0;
        for (int i = 0; i < n; i++) {
            double dx = i - meanX;
            double dy = curve.get(i) - meanY;
            cov += dx * dy;
            varX += dx * dx;
            varY += dy * dy;
        }
        if (varX <= 1e-12 || varY <= 1e-12) return 1.0;
        double r = cov / Math.sqrt(varX * varY);
        return Math.round(Math.max(0.25, Math.min(1.0, r > 0 ? r * r : 0.25)) * 1_000_000.0) / 1_000_000.0;
    }

    static double computeTrimmedExpectancy(List<Double> returns, double trimFraction, int minTrimCount) {
        if (returns == null || returns.isEmpty()) return 0.0;
        int trimK = Math.max(minTrimCount, (int) Math.ceil(returns.size() * trimFraction));
        if (trimK >= returns.size()) return 0.0;
        List<Double> sorted = new ArrayList<>(returns);
        sorted.sort(Double::compareTo);
        double sum = 0.0;
        int kept = sorted.size() - trimK;
        for (int i = 0; i < kept; i++) sum += sorted.get(i);
        return sum / kept;
    }

    Double computeMaxCorrelationWithActiveStrategies(
            String symbol, String currentTrialId, List<Double> candidateReturns) {
        if (candidateReturns == null || candidateReturns.size() < 10) {
            return null;
        }
        double maxCorr = -1.0;
        boolean compared = false;
        for (AlphaRsiDtos.CandidatePromotionRecord promo : store.listPromotions()) {
            if (!symbol.equalsIgnoreCase(promo.symbol()) || currentTrialId.equals(promo.trialId())) {
                continue;
            }
            if (!Set.of("OOS_PASS", "DEMO_OBSERVE", "APPROVED_EXPORT").contains(promo.stage())) {
                continue;
            }
            AlphaRsiDtos.TrialRecord other = store.getTrial(promo.trialId());
            if (other == null || other.oosMetrics() == null) {
                continue;
            }
            Object rawList = other.oosMetrics().get("trade_returns_pct");
            if (!(rawList instanceof List<?> list) || list.size() < 10) {
                continue;
            }
            List<Double> otherReturns = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Number n && Double.isFinite(n.doubleValue())) {
                    otherReturns.add(n.doubleValue());
                }
            }
            int len = Math.min(candidateReturns.size(), otherReturns.size());
            if (len < 10) continue;
            double corr = pearsonCorrelation(candidateReturns.subList(0, len), otherReturns.subList(0, len));
            maxCorr = Math.max(maxCorr, corr);
            compared = true;
        }
        return compared ? round4(Math.max(0.0, maxCorr)) : null;
    }

    static double pearsonCorrelation(List<Double> a, List<Double> b) {
        int n = Math.min(a.size(), b.size());
        if (n < 3) return 0.0;
        double ma = 0.0, mb = 0.0;
        for (int i = 0; i < n; i++) {
            ma += a.get(i);
            mb += b.get(i);
        }
        ma /= n;
        mb /= n;
        double cov = 0.0, va = 0.0, vb = 0.0;
        for (int i = 0; i < n; i++) {
            double da = a.get(i) - ma;
            double db = b.get(i) - mb;
            cov += da * db;
            va += da * da;
            vb += db * db;
        }
        if (va <= 1e-12 || vb <= 1e-12) return 0.0;
        return Math.max(-1.0, Math.min(1.0, cov / Math.sqrt(va * vb)));
    }

    double estimateExtraSlippageCostR(String symbol, Long magicNumber) {
        List<AlphaRsiDtos.SnapshotRecord> snaps = store.querySnapshots(symbol, "ALL", magicNumber, "EXECUTED", null, null);
        if (snaps.size() < 10) return 0.0;
        AlphaRsiDtos.AttributionSummary summary = AlphaRsiLocalAnalytics.computeSummary(snaps);
        Double deltaPips = summary.liveVsBacktestSlippageDeltaPips();
        if (deltaPips == null || deltaPips <= 0.0) return 0.0;
        double avgAtrM1 = snaps.stream()
                .map(AlphaRsiDtos.SnapshotRecord::atrM1Pips)
                .filter(v -> v != null && Double.isFinite(v) && v > 0.1)
                .mapToDouble(Double::doubleValue)
                .average()
                .orElse(0.0);
        if (avgAtrM1 <= 0.1) return 0.0;
        // Convert extra round-trip slippage pips into conservative R-multiple cost capped at 0.35R
        return round4(Math.min(0.35, deltaPips / Math.max(1.0, avgAtrM1 * 2.0)));
    }
}
