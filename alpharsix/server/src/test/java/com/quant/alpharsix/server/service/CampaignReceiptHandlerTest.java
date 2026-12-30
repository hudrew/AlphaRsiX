package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Focused unit tests for {@link CampaignReceiptHandler} (P1-A3):
 * idempotency, hash/pending-dispatch fail-closed guards, compile/causal failure routing,
 * and atomic persistence with BACKTEST_PASS promotion creation.
 */
class CampaignReceiptHandlerTest {

    private AlphaRsiStore newInMemoryStore() {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> jdbc = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<TransactionOperations> tx = mock(ObjectProvider.class);
        return new AlphaRsiStore(jdbc, tx);
    }

    @Test
    void enforcesIdempotencyHashMismatchAndCompileFailureGuards() {
        var store = newInMemoryStore();
        var sidecar = mock(AlphaRsiSidecarClient.class);
        when(sidecar.evaluateGates(anyMap())).thenReturn(Optional.empty());
        when(sidecar.reflectTrial(anyMap())).thenReturn(Optional.empty());
        var props = new AlpharsixServerProperties();
        var portalCtx = mock(AlpharsixPortalContext.class);
        var guard = new AlphaRsiPolicyGuard(store, props, portalCtx, sidecar);
        var importer = new AlphaRsiSnapshotImporter(store, portalCtx, guard);
        var evaluator = new CampaignMetricsEvaluator(store, sidecar);
        var handler = new CampaignReceiptHandler(store, sidecar, guard, importer, evaluator);

        long now = System.currentTimeMillis();
        String coreSha = "1".repeat(64);
        String artContent = "InpRsiLen=12\n";
        String artSha = AlphaRsiPolicyGuard.sha256Hex(artContent);
        var profile = new AlphaRsiDtos.EaProfileRecord(
                "ea_rh", "RhEA", "XAUUSD", 77L, "Core/EA.mq5", coreSha,
                List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                Map.of(), "InpRsiLen=14\n", "2".repeat(64), "ACTIVE", now, now, "ver_rh_1");
        store.upsertProfile(profile);

        var camp = new AlphaRsiDtos.CampaignRecord(
                "camp_rh", "RH Camp", profile.profileId(), null, "XAUUSD", "L1_SET", "TRAIN_VALID",
                now - 20_000L, now - 10_000L, now - 5_000L, now - 1_000L,
                3600, 4, Map.of(), Map.of(), 5, 0, 0, 0L, null, null, "RUNNING", null,
                "admin", now, now, "3".repeat(64), null, "job_rh_1",
                "ver_rh_1", Map.of(), "4".repeat(64), "2".repeat(64), "5".repeat(64), "6".repeat(64), false);
        store.upsertCampaign(camp);

        store.savePendingDispatch(new AlphaRsiDtos.PendingDispatchRecord(
                "job_rh_1", camp.campaignId(), null, Map.of("title", "RH Gen 1"), "+InpRsiLen=12",
                Map.of("InpRsiLen", 12), artContent, "", "7".repeat(64), 30, now,
                "ver_rh_1", "4".repeat(64), artSha));

        // 1. Invalid hash length fails closed
        assertThrows(BizException.class, () -> CampaignReceiptHandler.validateReceiptHashes(
                new AlphaRsiDtos.TesterReceiptRequest(
                        "job_rh_1", null, null, "short", coreSha, null,
                        true, "", 1, 150, 0.4, 0.35, 0.8, 0.25, 1.4, 1.2, 1.0, false,
                        2.0, 1.6, 0.9, null, null, false, null)));

        // 2. Mismatched artifact hash fails closed and leaves pending dispatch intact
        var badArtReq = new AlphaRsiDtos.TesterReceiptRequest(
                "job_rh_1", null, null, "f".repeat(64), coreSha, "8".repeat(64),
                true, "", 4, 150, 0.4, 0.35, 0.8, 0.25, 1.4, 1.2, 1.0, false,
                2.0, 1.6, 0.9, null, null, false, null);
        assertThrows(BizException.class, () -> handler.processReceiptLocked(
                camp.campaignId(), badArtReq, "agent", now, new AtomicBoolean(false), c -> profile));
        assertNotNull(store.getPendingDispatch("job_rh_1"));

        // 3. Valid passing receipt consumes pending dispatch, creates BACKTEST_PASS promotion, and returns autoAdvance=true
        var goodReq = new AlphaRsiDtos.TesterReceiptRequest(
                "job_rh_1", null, null, artSha, coreSha, "8".repeat(64),
                true, "", 4, 150, 0.4, 0.35, 0.8, 0.25, 1.4, 1.2, 1.0, false,
                2.0, 1.6, 0.9, List.of(0.8, 0.6, 0.7, 0.5, 0.9, 0.4, 0.6, 0.5, 0.7, 0.3, 0.5, 0.4),
                0.2, false, null);
        var res1 = handler.processReceiptLocked(
                camp.campaignId(), goodReq, "agent", now, new AtomicBoolean(false), c -> profile);
        assertEquals("PASSED", res1.trial().finalVerdict());
        assertTrue(res1.autoAdvancedNextGen());
        assertNull(store.getPendingDispatch("job_rh_1"));
        assertNotNull(store.findPromotionByTrialId(res1.trial().trialId()));
        assertEquals(1, store.countProfileCumulativeTrials(profile.profileId()));

        // 4. Duplicate receipt for the same jobId is strictly idempotent
        var resDup = handler.processReceiptLocked(
                camp.campaignId(), goodReq, "agent", now, new AtomicBoolean(false), c -> profile);
        assertEquals(res1.trial().trialId(), resDup.trial().trialId());
        assertFalse(resDup.autoAdvancedNextGen());
        assertEquals(1, store.countProfileCumulativeTrials(profile.profileId()));

        // 5. Compile failure receipt records FAILED_COMPILE
        var compileFailReq = new AlphaRsiDtos.TesterReceiptRequest(
                "job_rh_2", null, null, artSha, coreSha, "9".repeat(64),
                false, "syntax error at line 42", 4, 0, 0, 0, 0, 0, 0, 0, 0, false,
                0, 0, 1.0, null, null, false, null);
        var resFail = handler.processReceiptLocked(
                camp.campaignId(), compileFailReq, "agent", now, new AtomicBoolean(false), c -> profile);
        assertEquals("FAILED_COMPILE", resFail.trial().finalVerdict());
        assertEquals("MT5_COMPILE_ERROR", resFail.trial().rejectCode());
    }
}
