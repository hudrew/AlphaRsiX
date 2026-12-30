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
 * Golden behavioral-equivalence unit tests for {@link CampaignCandidatePlanner} (P1-A2).
 */
class CampaignCandidatePlannerTest {

    private AlphaRsiStore newInMemoryStore() {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> jdbc = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<TransactionOperations> tx = mock(ObjectProvider.class);
        return new AlphaRsiStore(jdbc, tx);
    }

    private AlphaRsiDtos.TrialRecord trial(
            String id, double fitness, double wfa, double stressPf, String verdict, String rejectCode) {
        return new AlphaRsiDtos.TrialRecord(
                id, "camp_1", 1, 1, null, Map.of(), "L1_SET", "+x", "1".repeat(64), null,
                true, Map.of(), "APPROVED", "ok", true, 0, "job_" + id,
                Map.of(), Map.of("wfa_profitable_fold_ratio", wfa), Map.of("pf", stressPf), Map.of(),
                Map.of("passed", "PASSED".equals(verdict)), fitness, 1.0,
                verdict, rejectCode, null, null, 0, 1L, 1_750_000_000_000L,
                Map.of(), "InpRsiLen=12\n", "", "ver_1", "2".repeat(64));
    }

    @Test
    void paretoFrontAndCrowdingRotationRemainDeterministic() {
        var store = newInMemoryStore();
        var planner = new CampaignCandidatePlanner(store, null);

        var tBestFit = trial("t_fit", 2.0, 0.70, 1.20, "PASSED", null);
        var tBestWfa = trial("t_wfa", 1.5, 0.95, 1.30, "PASSED", null);
        var tBestStress = trial("t_stress", 1.4, 0.80, 1.90, "PASSED", null);
        var tDominated = trial("t_dom", 1.2, 0.65, 1.10, "PASSED", null);

        List<AlphaRsiDtos.TrialRecord> front = CampaignCandidatePlanner.computeParetoFront(
                List.of(tBestFit, tBestWfa, tBestStress, tDominated));
        assertEquals(3, front.size());
        assertFalse(front.stream().anyMatch(t -> "t_dom".equals(t.trialId())));

        var camp = new AlphaRsiDtos.CampaignRecord(
                "camp_1", "Test", "ea_1", null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                1L, 2L, 3L, 4L, 3600, 4, Map.of(), Map.of(), 10, 0, 0, 0L,
                "t_fit", 2.0, "RUNNING", null, "admin", 1L, 1L);

        // No stagnation -> highest fitness
        assertEquals("t_fit", planner.selectEliteParentTrial(camp, List.of(tBestFit, tBestWfa, tBestStress, tDominated), 0).trialId());

        // Stagnation >= 2 -> rotates deterministically through crowding-ordered Pareto front
        String s2 = planner.selectEliteParentTrial(camp, List.of(tBestFit, tBestWfa, tBestStress, tDominated), 2).trialId();
        String s3 = planner.selectEliteParentTrial(camp, List.of(tBestFit, tBestWfa, tBestStress, tDominated), 3).trialId();
        String s4 = planner.selectEliteParentTrial(camp, List.of(tBestFit, tBestWfa, tBestStress, tDominated), 4).trialId();
        assertEquals(3, java.util.Set.of(s2, s3, s4).size(), "Stagnation rotation must visit all 3 Pareto elites");
    }

    @Test
    void consecutiveFailureCountersAndDeterministicL1FallbackWork() {
        var t1 = trial("t1", 0.0, 0.0, 0.0, "FAILED_COMPILE", "COMPILE_ERR");
        var t2 = trial("t2", 0.0, 0.0, 0.0, "FAILED_COMPILE", "COMPILE_ERR");
        var t3 = trial("t3", 1.5, 0.8, 1.4, "PASSED", null);
        assertEquals(2, CampaignCandidatePlanner.computeConsecutiveCompileFailures(List.of(t1, t2, t3)));
        assertEquals(2, CampaignCandidatePlanner.computeConsecutiveNoImprove(List.of(t1, t2, t3), "t3"));

        var p1 = trial("p1", 0.0, 0.0, 0.0, "REJECTED_PRESCREEN", "PRESCREEN_LOW_TRADES");
        assertEquals(1, CampaignCandidatePlanner.computeConsecutivePrescreenFailures(List.of(p1, t3)));

        var store = newInMemoryStore();
        var sidecar = mock(AlphaRsiSidecarClient.class);
        when(sidecar.proposeL1(anyMap())).thenReturn(Optional.empty());
        var planner = new CampaignCandidatePlanner(store, sidecar);

        var camp = new AlphaRsiDtos.CampaignRecord(
                "camp_1", "Test", "ea_1", null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                1L, 2L, 3L, 4L, 3600, 4, Map.of(), Map.of(), 10, 0, 0, 0L,
                null, null, "CREATED", null, "admin", 1L, 1L);
        var profile = new AlphaRsiDtos.EaProfileRecord(
                "ea_1", "EA", "XAUUSD", 1L, "Core/EA.mq5", "1".repeat(64),
                List.of(), List.of(), Map.of(), "InpRsiLen=14\n", "2".repeat(64), "ACTIVE", 1L, 1L);

        Map<String, Object> m1 = planner.proposeL1Mutation(camp, profile, 3, 2, null);
        Map<String, Object> m2 = planner.proposeL1Mutation(camp, profile, 3, 2, null);
        assertEquals(m1.get("artifact_sha256"), m2.get("artifact_sha256"), "Fallback mutation must be deterministic");
    }
}
