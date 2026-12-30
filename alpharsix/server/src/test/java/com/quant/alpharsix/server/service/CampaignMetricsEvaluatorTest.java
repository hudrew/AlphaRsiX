package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Golden behavioral-equivalence unit tests for {@link CampaignMetricsEvaluator} (P1-A1).
 */
class CampaignMetricsEvaluatorTest {

    private AlphaRsiStore newInMemoryStore() {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> jdbc = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<TransactionOperations> tx = mock(ObjectProvider.class);
        return new AlphaRsiStore(jdbc, tx);
    }

    @Test
    void goldenPureStatisticalFunctionsMatchExactSemantics() {
        // OOS t-stat: <6 samples -> null; positive consistent stream -> finite positive t-stat
        assertNull(CampaignMetricsEvaluator.computeOosTStat(null));
        assertNull(CampaignMetricsEvaluator.computeOosTStat(List.of(1.0, 2.0, 3.0)));
        Double tStat = CampaignMetricsEvaluator.computeOosTStat(List.of(1.0, 1.2, 0.8, 1.1, 0.9, 1.0));
        assertNotNull(tStat);
        assertTrue(tStat > 10.0);
        // Constant positive stream -> capped +9.99
        assertEquals(9.99, CampaignMetricsEvaluator.computeOosTStat(List.of(0.5, 0.5, 0.5, 0.5, 0.5, 0.5)));

        // Trimmed expectancy: outlier-dependent stream becomes <= 0 after trimming top K
        double trimmedOutlier = CampaignMetricsEvaluator.computeTrimmedExpectancy(
                List.of(10.0, 9.0, 8.0, -1.0, -1.0, -1.0, -1.0), 0.02, 3);
        assertEquals(-1.0, trimmedOutlier, 1e-9);
        assertEquals(0.0, CampaignMetricsEvaluator.computeTrimmedExpectancy(List.of(1.0, 2.0), 0.02, 3));

        // Path smoothness: linear rising equity curve -> 1.0; falling -> clamped 0.25
        assertEquals(1.0, CampaignMetricsEvaluator.computePathSmoothness(List.of(1.0, 1.0, 1.0, 1.0, 1.0)), 1e-6);
        assertEquals(0.25, CampaignMetricsEvaluator.computePathSmoothness(List.of(-1.0, -1.0, -1.0, -1.0, -1.0)), 1e-6);
        assertEquals(1.0, CampaignMetricsEvaluator.computePathSmoothness(List.of(1.0, 2.0)));

        // Correlation penalty: <= allowed -> 1.0; >= 1.0 -> 0.0; midway -> 0.5
        assertEquals(1.0, CampaignMetricsEvaluator.computeCorrelationPenalty(null, 0.70));
        assertEquals(1.0, CampaignMetricsEvaluator.computeCorrelationPenalty(0.70, 0.70));
        assertEquals(0.5, CampaignMetricsEvaluator.computeCorrelationPenalty(0.85, 0.70), 1e-6);
        assertEquals(0.0, CampaignMetricsEvaluator.computeCorrelationPenalty(1.0, 0.70));

        // Pearson correlation
        assertEquals(1.0, CampaignMetricsEvaluator.pearsonCorrelation(
                List.of(1.0, 2.0, 3.0, 4.0), List.of(2.0, 4.0, 6.0, 8.0)), 1e-9);
        assertEquals(-1.0, CampaignMetricsEvaluator.pearsonCorrelation(
                List.of(1.0, 2.0, 3.0, 4.0), List.of(8.0, 6.0, 4.0, 2.0)), 1e-9);
    }

    @Test
    void deterministicFallbackEnforcesAllGatesAndDeflatedPenalty() {
        var store = newInMemoryStore();
        var sidecar = mock(AlphaRsiSidecarClient.class);
        when(sidecar.evaluateGates(anyMap())).thenReturn(Optional.empty());
        var evaluator = new CampaignMetricsEvaluator(store, sidecar);
        var cfg = AlphaRsiDtos.HarnessConfig.defaults();

        List<Double> healthyReturns = List.of(0.8, 0.6, 0.7, 0.5, 0.9, 0.4, 0.6, 0.5, 0.7, 0.3, 0.5, 0.4);
        var passingReq = new AlphaRsiDtos.StepCampaignRequest(
                null, null, "job_1", 150, 0.40, 0.35, 0.80, 0.25, 1.40, 1.20, 1.00, false,
                2.0, 1.80, 0.95, healthyReturns, 0.30, false, null);

        Map<String, Object> passRes = evaluator.evaluateGates(passingReq, 5, 10, cfg, 0.0, 2);
        assertEquals(true, passRes.get("passed"));
        assertNull(passRes.get("reject_code"));
        assertTrue(((Number) passRes.get("fitness_score")).doubleValue() > 0.0);
        double expectedDeflated = Math.round((1.0 / (1.0 + 0.15 * Math.log(10))) * 1_000_000.0) / 1_000_000.0;
        assertEquals(expectedDeflated, ((Number) passRes.get("deflated_penalty")).doubleValue(), 1e-9);

        // Min trades gate rejection
        var lowTradesReq = new AlphaRsiDtos.StepCampaignRequest(
                null, null, "job_2", 20, 0.40, 0.35, 0.80, 0.25, 1.40, 1.20, 1.00, false,
                2.0, 1.80, 0.95, healthyReturns, 0.30, false, null);
        Map<String, Object> lowTradesRes = evaluator.evaluateGates(lowTradesReq, 5, 10, cfg);
        assertEquals(false, lowTradesRes.get("passed"));
        assertEquals("GATE_MIN_TRADES", lowTradesRes.get("reject_code"));
        assertEquals(0.0, ((Number) lowTradesRes.get("fitness_score")).doubleValue(), 1e-9);

        // High correlation gate rejection
        var highCorrReq = new AlphaRsiDtos.StepCampaignRequest(
                null, null, "job_3", 150, 0.40, 0.35, 0.80, 0.25, 1.40, 1.20, 1.00, false,
                2.0, 1.80, 0.95, healthyReturns, 0.92, false, null);
        Map<String, Object> highCorrRes = evaluator.evaluateGates(highCorrReq, 5, 10, cfg);
        assertEquals(false, highCorrRes.get("passed"));
        assertEquals("GATE_CORRELATION", highCorrRes.get("reject_code"));
    }

    @Test
    void delegatesToPythonSidecarWhenAvailable() {
        var store = newInMemoryStore();
        var sidecar = mock(AlphaRsiSidecarClient.class);
        Map<String, Object> pyResult = Map.of("passed", true, "fitness_score", 2.345, "computed_by", "python-sidecar");
        when(sidecar.evaluateGates(anyMap())).thenReturn(Optional.of(pyResult));
        var evaluator = new CampaignMetricsEvaluator(store, sidecar);

        var req = new AlphaRsiDtos.StepCampaignRequest(
                null, null, "job_py", 150, 0.40, 0.35, 0.80, 0.25, 1.40, 1.20, 1.00, false,
                2.0, 1.80, 0.95, null, null, false, null);
        Map<String, Object> out = evaluator.evaluateGates(req, 1, 1, AlphaRsiDtos.HarnessConfig.defaults());
        assertEquals("python-sidecar", out.get("computed_by"));
        assertEquals(2.345, ((Number) out.get("fitness_score")).doubleValue(), 1e-9);
    }

    @Test
    void localMonteCarloSimulationIsSeedDeterministic() {
        var store = newInMemoryStore();
        var evaluator = new CampaignMetricsEvaluator(store, null);
        var req = new AlphaRsiDtos.MonteCarloRequest(
                List.of(1.2, -0.5, 0.8, -0.7, 1.5, -0.4, 0.9, -0.6, 1.1, -0.3),
                200, 3, 0.05, 3.0, 1.0, 12.0, 4, 42);
        var r1 = evaluator.runMonteCarlo(req);
        var r2 = evaluator.runMonteCarlo(req);
        assertEquals("java-local", r1.computedBy());
        assertEquals(r1.dd99Pct(), r2.dd99Pct(), 1e-9);
        assertEquals(r1.recommendedRiskPerTradePct(), r2.recommendedRiskPerTradePct(), 1e-9);
        assertTrue(r1.dd50Pct() <= r1.dd95Pct() && r1.dd95Pct() <= r1.dd99Pct());
    }
}
