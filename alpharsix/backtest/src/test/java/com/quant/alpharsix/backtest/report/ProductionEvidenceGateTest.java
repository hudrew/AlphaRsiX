package com.quant.alpharsix.backtest.report;

import com.quant.alpharsix.common.model.DataQualityStats;
import com.quant.alpharsix.common.model.EngineRunMeta;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ProductionEvidenceGateTest {
    @Test
    void csvFormatAndLargeRunCannotBeMistakenForVerifiableEvidence() {
        var data = quality("MT5_CSV");
        var live = ProductionEvidenceGate.assess(meta("LIVE_POLL"), data);
        var replay = ProductionEvidenceGate.assess(meta("BACKTEST"), data);
        var synthetic = ProductionEvidenceGate.assess(meta("BACKTEST"), quality("SYNTHETIC_DEMO"));
        assertAll(
                () -> assertFalse(live.eligible()),
                () -> assertEquals("LIVE_POLL", live.code()),
                () -> assertFalse(replay.eligible()),
                () -> assertEquals("TICK_PROVENANCE_UNVERIFIED", replay.code()),
                () -> assertFalse(synthetic.eligible()),
                () -> assertEquals("SYNTHETIC_DEMO", synthetic.code()));
    }

    @Test
    void zeroToxicEventsDoNotPassHaltGate() {
        var series = new com.quant.alpharsix.backtest.labeler.CompactEvalSeries(20);
        var spec = new com.quant.alpharsix.common.model.InstrumentSpec(
                "EURUSD", com.quant.alpharsix.common.enums.AssetClass.FX_MAJOR,
                com.quant.alpharsix.common.enums.InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", java.util.List.of("EUR", "USD"), 0.0001, 100_000.0,
                1.0, 7.0, 2.5, 0.3, 0.6);
        for (int i = 0; i < 20; i++) {
            series.add(1_700_000_000_000L + i * 1000L, 1.1, 1.1, 1.1, 1.0, 1.0,
                    com.quant.alpharsix.common.enums.MarketAlpharsix.NORMAL_MOMENTUM,
                    com.quant.alpharsix.common.enums.MarketDirection.NEUTRAL, 0.5,
                    com.quant.alpharsix.common.enums.MarketDirection.NEUTRAL, false, null);
        }
        var result = com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator.evaluate(
                series, com.quant.alpharsix.common.enums.Timeframe.MICRO, "OOS", spec);
        var haltGate = result.gates().stream().filter(gate -> gate.name().startsWith("L1-5")).findFirst().orElseThrow();
        assertEquals(0L, result.haltToxicity().totalToxicMoments());
        assertFalse(haltGate.passed());
        assertTrue(haltGate.actual().startsWith("N/A"));
    }

    private static EngineRunMeta meta(String mode) {
        return new EngineRunMeta("test-run", mode, "1", "test", "{}", 1L);
    }

    private static DataQualityStats quality(String source) {
        return new DataQualityStats(source, "XAUUSD", 10_000_000L, 10_000_000L, 0, 0, 0, 0, 0,
                0.01, 1_750_000_000_000L, 1_770_000_000_000L, 1.1, 2.1, 1.7);
    }
}
