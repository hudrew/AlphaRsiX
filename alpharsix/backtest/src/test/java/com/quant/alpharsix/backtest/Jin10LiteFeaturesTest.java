package com.quant.alpharsix.backtest;

import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.backtest.admin.SessionBriefingService;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.backtest.scheduler.LiveMarketSyncScheduler;
import com.quant.alpharsix.backtest.scheduler.SchedulerConfig;
import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class Jin10LiteFeaturesTest {

    @Test
    void sessionBriefingServiceGeneratesQuantFallbackAndDeduplicates(@TempDir Path tempDir) throws Exception {
        SessionBriefingService svc = new SessionBriefingService(tempDir, null);
        AiAdvisorConfig mockAi = AiAdvisorConfig.defaults();
        mockAi.setMode("mock");

        Map<String, Object> first = svc.generateOrGet(
                "NEW_YORK", "XAUUSD", false, false,
                mockAi, IndicatorConfig.defaults(), null, null
        );
        assertNotNull(first.get("headline"));
        assertEquals("NEW_YORK", first.get("sessionCode"));
        assertEquals(false, first.get("fromCache"));

        Map<String, Object> second = svc.generateOrGet(
                "NEW_YORK", "XAUUSD", false, false,
                mockAi, IndicatorConfig.defaults(), null, null
        );
        assertEquals(true, second.get("fromCache"), "Repeated request for same session should hit cache");
        assertEquals(1, svc.listBriefings().size());
    }

    @Test
    void quartzSchedulerRegistersAutomatedThreeSessionBriefingTriggers() {
        SchedulerConfig cfg = SchedulerConfig.defaultsDisabled();
        cfg.getSessionBriefing().setEnabled(true);
        cfg.getSessionBriefing().setSymbols(List.of("XAUUSD", "EURUSD"));

        try (LiveMarketSyncScheduler sched = new LiveMarketSyncScheduler(
                cfg,
                syncCfg -> Map.of(),
                (sessionCode, briefCfg) -> {}
        )) {
            sched.start();
            Map<String, Object> status = sched.getStatus();
            @SuppressWarnings("unchecked")
            Map<String, Object> briefStatus = (Map<String, Object>) status.get("sessionBriefing");
            assertNotNull(briefStatus);
            assertEquals(true, briefStatus.get("enabled"));
            assertNotNull(briefStatus.get("nextAsiaFireUtcIso"), "Asia 08:30 BJT trigger should be scheduled");
            assertNotNull(briefStatus.get("nextLondonFireUtcIso"), "London 14:30 BJT trigger should be scheduled");
            assertNotNull(briefStatus.get("nextNewYorkFireUtcIso"), "New York 20:00 BJT trigger should be scheduled");
        }
    }
}
