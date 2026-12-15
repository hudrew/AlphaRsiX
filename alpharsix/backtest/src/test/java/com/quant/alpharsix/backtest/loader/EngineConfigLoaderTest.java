package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EngineConfigLoaderTest {

    @Test
    void sameTimeAndSameConfigProduceDistinctArchiveIds() {
        long now = 1797292800000L;
        var config = AlpharsixEngineConfig.defaults();
        var first = EngineConfigLoader.createRunMeta(config, "BACKTEST", now);
        var second = EngineConfigLoader.createRunMeta(config, "BACKTEST", now);

        assertEquals(first.configHash(), second.configHash());
        assertNotEquals(first.runId(), second.runId());
        assertTrue(first.runId().matches("run_[0-9]{8}_[0-9]{6}_[a-f0-9]{8}_[a-f0-9]{32}"));
        assertTrue(first.runId().length() <= 64); // Existing SQL schema limit.
    }
}
