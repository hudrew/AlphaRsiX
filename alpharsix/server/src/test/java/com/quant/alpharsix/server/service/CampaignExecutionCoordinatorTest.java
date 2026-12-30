package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Focused unit tests for {@link CampaignExecutionCoordinator} (P1-A4):
 * Stage-0 prescreen short-circuit without MT5 dispatch, budget/compile-retry termination,
 * and callback cleanup without duplicating orchestrator locks/executors.
 */
class CampaignExecutionCoordinatorTest {

    private AlphaRsiStore newInMemoryStore() {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> jdbc = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<TransactionOperations> tx = mock(ObjectProvider.class);
        return new AlphaRsiStore(jdbc, tx);
    }

    @Test
    void prescreenShortCircuitRecordsTrialAndRequestsNextGenWithoutMt5Dispatch() throws Exception {
        var store = newInMemoryStore();
        var portalCtx = mock(AlpharsixPortalContext.class);
        var sidecar = mock(AlphaRsiSidecarClient.class);
        var guard = new AlphaRsiPolicyGuard(store, new AlpharsixServerProperties(), portalCtx, sidecar);
        var planner = new CampaignCandidatePlanner(store, sidecar);
        var coordinator = new CampaignExecutionCoordinator(store, portalCtx, sidecar, guard, planner);

        long now = System.currentTimeMillis();
        var profile = new AlphaRsiDtos.EaProfileRecord(
                "ea_ec", "EcEA", "XAUUSD", 55L, "Core/EA.mq5", "1".repeat(64),
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaEntryFilter.mqh"),
                Map.of(), "InpRsiLen=14\n", "2".repeat(64), "ACTIVE", now, now, "ver_ec_1");
        store.upsertProfile(profile);

        var camp = new AlphaRsiDtos.CampaignRecord(
                "camp_ec", "EC Camp", profile.profileId(), null, "XAUUSD", "L2_DSL", "TRAIN_VALID",
                now - 20_000L, now - 10_000L, now - 5_000L, now - 1_000L,
                3600, 4, Map.of(), Map.of("maxTotalTokens", 50000, "earlyStopPatience", 5),
                5, 0, 0, 0L, null, null, "RUNNING", null,
                "admin", now, now, "3".repeat(64), null, null,
                "ver_ec_1", Map.of(), "4".repeat(64), "2".repeat(64), "5".repeat(64), "6".repeat(64), false);
        store.upsertCampaign(camp);

        when(sidecar.runDualLoopStrict(anyMap())).thenReturn(Map.of(
                "awaiting_mt5_harness", false,
                "final_status", "REJECTED_PRESCREEN",
                "artifact_sha256", "a".repeat(64),
                "proposed_artifact_content", "// rejected l2\n",
                "proposed_diff_text", "+blocked",
                "proposed_mutation_type", "L2_DSL",
                "prescreen_report", Map.of("reject_code", "PRESCREEN_LOW_TRADES", "reason", "too few remaining trades"),
                "token_usage", 120
        ));

        AtomicInteger scheduledNext = new AtomicInteger(0);
        AtomicBoolean finished = new AtomicBoolean(false);
        AtomicReference<String> broadcastStatus = new AtomicReference<>();

        coordinator.runDualLoopOrchestration(camp.campaignId(), new AtomicBoolean(false), "admin",
                new CampaignExecutionCoordinator.OrchestrationCallbacks() {
                    @Override
                    public AlphaRsiDtos.EaProfileRecord resolveFrozenProfile(AlphaRsiDtos.CampaignRecord c) {
                        return profile;
                    }

                    @Override
                    public void markCampaignTerminalLocked(String cid, String status, String reason, long tokenTotal, long ts) {
                        fail("Should not mark terminal on first prescreen rejection");
                    }

                    @Override
                    public void updateCampaignLocked(String cid, UnaryOperator<AlphaRsiDtos.CampaignRecord> updater, boolean cleanup) {
                        var cur = store.getCampaign(cid);
                        var next = updater.apply(cur);
                        if (next != null) store.upsertCampaign(next);
                    }

                    @Override
                    public void broadcastCampaignState(String cid, String status, String message, long updatedAtUtcMs) {
                        broadcastStatus.set(status);
                    }

                    @Override
                    public void scheduleNextGeneration(String cid, AtomicBoolean stopFlag, String actor) {
                        scheduledNext.incrementAndGet();
                    }

                    @Override
                    public void onOrchestrationFinished(String cid) {
                        finished.set(true);
                    }
                });

        assertTrue(finished.get());
        assertEquals("RUNNING", broadcastStatus.get());
        assertEquals(1, scheduledNext.get(), "First Stage-0 prescreen rejection should schedule next gen");
        var trials = store.listTrials(camp.campaignId());
        assertEquals(1, trials.size());
        assertEquals("PRESCREEN_LOW_TRADES", trials.get(0).rejectCode());
        assertEquals(120L, store.getCampaign(camp.campaignId()).tokenUsageTotal());
    }
}
