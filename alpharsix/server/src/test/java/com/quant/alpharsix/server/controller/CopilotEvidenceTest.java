package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.server.dto.ControlPlaneDtos.CopilotPageContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CopilotEvidenceTest {
    @Test
    void scopesAllowOnlyMatchingIntentAndIdentifier() {
        assertEquals("job_123", CopilotEvidence.validate(new CopilotPageContext(
                "mt5-backtest", "DIAGNOSE_DRAWDOWN", "job_123")).jobId());
        assertNull(CopilotEvidence.validate(new CopilotPageContext(
                "chart", "EXPLAIN_MARKET", null)).jobId());
        assertThrows(IllegalArgumentException.class, () -> CopilotEvidence.validate(new CopilotPageContext(
                "chart", "DIAGNOSE_DRAWDOWN", "job_123")));
        assertThrows(IllegalArgumentException.class, () -> CopilotEvidence.validate(new CopilotPageContext(
                "mt5-backtest", "DIAGNOSE_DRAWDOWN", "../private")));
    }
}
