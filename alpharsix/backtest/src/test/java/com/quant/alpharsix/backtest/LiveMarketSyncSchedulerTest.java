package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.scheduler.LiveMarketSyncScheduler;
import com.quant.alpharsix.backtest.scheduler.SchedulerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LiveMarketSyncSchedulerTest {

    @Test
    void quartzSchedulerRunsPeriodicallyPausesResumesAndHotReloadsCron(@TempDir Path tempDir) throws Exception {
        SchedulerConfig cfg = SchedulerConfig.defaultsEnabled();
        cfg.getLiveMarketSync().setRunOnStartup(true);
        cfg.getLiveMarketSync().setStartupDelaySec(0);
        cfg.getLiveMarketSync().setIntervalSec(1);
        cfg.getLiveMarketSync().setSymbols(List.of("XAUUSD", "EURUSD"));

        // Verify YAML persistence round-trip
        Path yamlPath = tempDir.resolve("scheduler-default.yaml");
        SchedulerConfig.saveYamlAtomic(yamlPath, cfg);
        SchedulerConfig reloaded = SchedulerConfig.loadYamlOrDefault(yamlPath);
        assertTrue(reloaded.getLiveMarketSync().isEnabled());
        assertEquals(1, reloaded.getLiveMarketSync().getIntervalSec());
        assertEquals(List.of("XAUUSD", "EURUSD"), reloaded.getLiveMarketSync().getSymbols());

        CountDownLatch twoRuns = new CountDownLatch(2);
        AtomicInteger counter = new AtomicInteger(0);
        AtomicBoolean shouldFail = new AtomicBoolean(false);

        try (LiveMarketSyncScheduler scheduler = new LiveMarketSyncScheduler(reloaded, syncCfg -> {
            int n = counter.incrementAndGet();
            if (shouldFail.get()) {
                throw new RuntimeException("Simulated upstream timeout");
            }
            twoRuns.countDown();
            return Map.of(
                    "synced", true,
                    "refresh", Map.of("runId", "run_mock_" + n)
            );
        })) {
            scheduler.start();
            assertTrue(twoRuns.await(5, TimeUnit.SECONDS), "Quartz should fire at least twice within 5s");

            // Wait briefly for the worker thread to finish recording successRuns after the callback returns
            long statusDeadline = System.currentTimeMillis() + 1500;
            Map<String, Object> status = scheduler.getStatus();
            while (((Number) status.get("successRuns")).longValue() < 2L && System.currentTimeMillis() < statusDeadline) {
                Thread.sleep(25);
                status = scheduler.getStatus();
            }
            assertEquals("RUNNING", status.get("state"));
            assertEquals("FIXED_INTERVAL", status.get("scheduleMode"));
            assertTrue(((Number) status.get("successRuns")).longValue() >= 2L);
            assertNotNull(status.get("nextFireUtcIso"));
            assertNotNull(status.get("lastRunId"));

            // Pause and ensure state updates
            scheduler.pause();
            assertEquals("PAUSED", scheduler.getStatus().get("state"));

            // Simulate a failure via manual trigger; scheduler must remain healthy and record error
            shouldFail.set(true);
            int beforeManual = counter.get();
            scheduler.triggerNow();
            long deadline = System.currentTimeMillis() + 3000;
            while (counter.get() == beforeManual && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            Thread.sleep(150);
            Map<String, Object> failedStatus = scheduler.getStatus();
            assertTrue(((Number) failedStatus.get("failedRuns")).longValue() >= 1L);
            assertEquals("FAILED", failedStatus.get("lastStatus"));
            assertTrue(String.valueOf(failedStatus.get("lastError")).contains("Simulated upstream timeout"));

            // Hot-reload with valid UTC Cron expression
            shouldFail.set(false);
            SchedulerConfig cronCfg = SchedulerConfig.defaultsEnabled();
            cronCfg.getLiveMarketSync().setCronExpression("0/2 * * * * ?");
            scheduler.applyConfig(cronCfg);

            Map<String, Object> cronStatus = scheduler.getStatus();
            assertEquals("RUNNING", cronStatus.get("state"));
            assertEquals("CRON", cronStatus.get("scheduleMode"));
            assertEquals("0/2 * * * * ?", cronStatus.get("cronExpression"));
            assertNotNull(cronStatus.get("nextFireUtcIso"));
        }
    }

    @Test
    void invalidCronExpressionIsRejected() {
        SchedulerConfig bad = SchedulerConfig.defaultsEnabled();
        bad.getLiveMarketSync().setCronExpression("NOT_A_CRON");
        assertThrows(IllegalArgumentException.class, bad::validateAndNormalize);
    }
}
