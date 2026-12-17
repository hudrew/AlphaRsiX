package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext.CopilotPageContext;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CopilotEvidenceTest {
    private final UUID trial = UUID.fromString("32f836df-b7fa-4d6e-96c9-c9d2f0db472f");

    @Test
    void scopesAllowOnlyMatchingIntentAndIdentifier() {
        assertEquals(trial, CopilotEvidence.validate(new CopilotPageContext(
                "research", "SUGGEST_FACTORS", null, trial.toString())).trialId());
        assertThrows(IllegalArgumentException.class, () -> CopilotEvidence.validate(new CopilotPageContext(
                "chart", "DIAGNOSE_DRAWDOWN", "job_123", null)));
        assertThrows(IllegalArgumentException.class, () -> CopilotEvidence.validate(new CopilotPageContext(
                "mt5-backtest", "DIAGNOSE_DRAWDOWN", "../private", null)));
        assertThrows(IllegalArgumentException.class, () -> CopilotEvidence.validate(new CopilotPageContext(
                "research", "SUGGEST_FACTORS", "job_123", trial.toString())));
    }

    @Test
    void projectionDropsHoldoutAndUnknownAndKeepsOnlyScopedNumbers() throws Exception {
        String packet = """
                {"tasks":[{"id":"%s","summary":{"classification":"LABEL",
                "results":{"XAUUSD":{"A":86,"delta":1.31,"rankIC":-0.4,"coverage":0.51,
                "comment":"SECRET","rawPartition":"/classified/secret.parquet"}}}}]}
                """.formatted(trial);
        for (String denied : new String[]{"HOLDOUT", "UNKNOWN", ""}) {
            assertNull(CopilotEvidence.approvedTrial(JsonYamlUtils.jsonMapper().readTree(packet.replace("LABEL", denied)), trial, "XAUUSD"));
        }
        var summary = JsonYamlUtils.jsonMapper().readTree(packet.replace("LABEL", "TRAIN"));
        assertNull(CopilotEvidence.approvedTrial(summary, trial, "EURUSD"));
        var allowed = CopilotEvidence.approvedTrial(summary, trial, "XAUUSD");
        assertNotNull(allowed);
        var safe = JsonYamlUtils.jsonMapper().writeValueAsString(allowed);
        assertTrue(safe.contains("86") && safe.contains("1.31"), safe);
        assertFalse(safe.contains(trial.toString()) || safe.contains("secret") || safe.contains("SECRET"), safe);
    }
}
