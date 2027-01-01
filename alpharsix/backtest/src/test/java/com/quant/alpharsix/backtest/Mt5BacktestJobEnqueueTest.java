package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class Mt5BacktestJobEnqueueTest {

    private static final long T0 = 1_750_000_000_000L;
    private static final long DAY = 86_400_000L;

    @Test
    void alphaRsiJobKeepsH1TimeframeAndPlateauFieldsAfterImmediateRestart(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("mt5.yaml");
        Path output = dir.resolve("output");
        String jobId;
        try (var service = new Mt5BacktestService(config, output, null, null)) {
            var job = service.enqueueAlphaRsiJob(h1Spec(true, 1.25));
            jobId = job.jobId;
            assertEquals("H1", job.timeframe);
            assertTrue(job.skipPlateau);
            assertEquals(1.25, job.plateauFloorFitness);
        }
        try (var restarted = new Mt5BacktestService(config, output, null, null)) {
            var restored = restarted.getJob(jobId);
            assertNotNull(restored, "queued α-Rsi job must survive restart");
            assertEquals("H1", restored.timeframe, "restart must not rewrite the frozen campaign timeframe to M1");
            assertTrue(restored.skipPlateau, "skipPlateau must be persisted before enqueue");
            assertEquals(1.25, restored.plateauFloorFitness);
        }
    }

    @Test
    void claimedAlphaRsiJobsHaveCompleteFieldsWhileAgentKeepsPolling(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("mt5.yaml");
        Path output = dir.resolve("output");
        try (var service = new Mt5BacktestService(config, output, null, null)) {
            int n = 80;
            CountDownLatch started = new CountDownLatch(1);
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicInteger claimed = new AtomicInteger();
            AtomicReference<String> mismatch = new AtomicReference<>();
            Thread poller = new Thread(() -> {
                started.countDown();
                while (!stop.get() && claimed.get() < n) {
                    Map<String, Object> resp = service.pollNextJobForAgent("claim-agent");
                    if (!Boolean.TRUE.equals(resp.get("hasJob"))) {
                        Thread.onSpinWait();
                        continue;
                    }
                    var job = (Mt5BacktestService.BacktestJob) resp.get("job");
                    if (!"H1".equals(job.timeframe) || !job.skipPlateau
                            || job.plateauFloorFitness == null || job.plateauFloorFitness != 1.25) {
                        mismatch.compareAndSet(null, job.jobId + " tf=" + job.timeframe
                                + " skip=" + job.skipPlateau + " floor=" + job.plateauFloorFitness);
                    }
                    claimed.incrementAndGet();
                }
            }, "alpha-rsi-claim-poller");
            poller.start();
            assertTrue(started.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < n; i++) {
                service.enqueueAlphaRsiJob(h1Spec(true, 1.25));
            }
            long deadline = System.currentTimeMillis() + 10_000;
            while (claimed.get() < n && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            stop.set(true);
            poller.join(2_000);
            assertNull(mismatch.get(), "claimed job fields were incomplete: " + mismatch.get());
            assertEquals(n, claimed.get(), "agent should claim every queued α-Rsi job");
        }
    }

    @Test
    void holdoutJobUsesFrozenCampaignTimeframeAndExecutionSettings(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("mt5.yaml");
        Path output = dir.resolve("output");
        Files.createDirectories(output);
        try (var service = new Mt5BacktestService(config, output, null, null)) {
            var defaults = service.getConfig().getDefaults();
            defaults.setExecutionMode(17);
            defaults.setSpread(9);
            defaults.setDeposit(25_000.0);
            defaults.setLeverage("1:50");
            service.updateConfig(service.getConfig());

            var job = service.enqueueAlphaRsiHoldoutJob(
                    "promo_h1", "slot_h1", "EA", "AlphaRsi/Core/AlphaRsiMain.mq5", "XAUUSD",
                    T0, T0 + 20 * DAY, List.of(), "InpA=1\n", "", "",
                    "H1", 17, 9, 25_000.0, "1:50");
            assertEquals("H1", job.timeframe, "HOLDOUT must inherit the frozen campaign timeframe");
            assertEquals(17, job.executionMode);
            assertEquals(9, job.spread);
            assertEquals(25_000.0, job.deposit);
            assertEquals("1:50", job.leverage);
            assertEquals("ALPHA_RSI_HOLDOUT", job.jobType);
            assertEquals("promo_h1", job.promotionId);
            assertEquals("slot_h1", job.holdoutSlotId);
            assertTrue(job.jobId.startsWith("mt5ho_"));
        }
        try (var restarted = new Mt5BacktestService(config, output, null, null)) {
            var restored = restarted.listJobs().stream()
                    .filter(j -> "ALPHA_RSI_HOLDOUT".equals(j.jobType))
                    .findFirst()
                    .orElseThrow();
            assertEquals("H1", restored.timeframe);
            assertEquals(17, restored.executionMode);
            assertEquals(9, restored.spread);
            assertEquals(25_000.0, restored.deposit);
            assertEquals("1:50", restored.leverage);
        }
    }

    @Test
    void retentionCleanupRemovesOnlyFinishedJobsAndKeepsRunningOnes(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("mt5.yaml");
        Path output = dir.resolve("output");
        try (var service = new Mt5BacktestService(config, output, null, null)) {
            var running = service.enqueueAlphaRsiJob(h1Spec(false, null));
            Map<String, Object> claimed = service.pollNextJobForAgent("retain-agent");
            assertEquals(true, claimed.get("hasJob"));
            assertEquals(running.jobId, ((Mt5BacktestService.BacktestJob) claimed.get("job")).jobId);
            assertEquals("DISPATCHED", service.getJob(running.jobId).status);

            List<String> finishedIds = new ArrayList<>();
            for (int i = 0; i < 130; i++) {
                var queued = service.enqueueAlphaRsiJob(h1Spec(false, null));
                service.cancelJob(queued.jobId);
                finishedIds.add(queued.jobId);
            }
            service.enqueueAlphaRsiHoldoutJob(
                    "promo_keep", "slot_keep", "EA", "EA.mq5", "XAUUSD",
                    T0, T0 + DAY, List.of(), "", "", "",
                    "M15", null, null, null, null);

            assertNotNull(service.getJob(running.jobId), "running/dispatched job must not be pruned");
            assertEquals("DISPATCHED", service.getJob(running.jobId).status);
            long remainingFinished = finishedIds.stream().filter(id -> service.getJob(id) != null).count();
            assertTrue(service.listJobs().size() <= 120 || remainingFinished < finishedIds.size(),
                    "finished jobs should be pruned once the retained-job cap is exceeded");
            assertTrue(service.listJobs().size() < 1 + finishedIds.size() + 1,
                    "α-Rsi/HOLDOUT enqueue must apply MAX_JOBS_RETAINED cleanup");
            assertTrue(remainingFinished < finishedIds.size(),
                    "cleanup must remove finished jobs rather than keep the full history");
        }
    }

    @Test
    void standardSubmitJobsEnqueueBehaviorUnchanged(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("mt5.yaml");
        Path output = dir.resolve("output");
        try (var service = new Mt5BacktestService(config, output, null, null)) {
            var created = service.submitJobs(Map.of(
                    "eaName", "GoldBreakoutEA",
                    "symbol", "XAUUSD",
                    "timeframe", "H4",
                    "fromDate", "2025-01-01",
                    "toDate", "2025-06-30",
                    "mockRun", false
            ));
            assertEquals(1, created.size());
            var job = created.getFirst();
            assertEquals("H4", job.timeframe);
            assertEquals("XAUUSD", job.symbol);
            assertEquals("QUEUED", job.status);
            assertEquals("STANDARD", job.jobType);
            assertTrue(job.jobId.startsWith("mt5bt_"));
            assertEquals(4, job.model);

            var claimed = service.pollNextJobForAgent("std-agent");
            assertEquals(true, claimed.get("hasJob"));
            var polled = (Mt5BacktestService.BacktestJob) claimed.get("job");
            assertEquals(job.jobId, polled.jobId);
            assertEquals("H4", polled.timeframe);
            assertEquals("DISPATCHED", polled.status);
        }
    }

    private static Mt5BacktestService.AlphaRsiBacktestJobSpec h1Spec(boolean skipPlateau, Double floor) {
        return new Mt5BacktestService.AlphaRsiBacktestJobSpec(
                "camp_h1",
                "AlphaRsiEA",
                "AlphaRsi/Core/AlphaRsiMain.mq5",
                "XAUUSD",
                T0,
                T0 + 10 * DAY,
                T0 + 11 * DAY,
                T0 + 20 * DAY,
                4,
                3600,
                1.5,
                0.10,
                50,
                List.of("Core/FeatureExtractor.mqh"),
                "",
                "",
                "InpA=1\n",
                List.of("InpA"),
                Map.of(),
                "MQL5/Files/alpha_rsi_snapshots_XAUUSD.csv",
                1,
                floor,
                skipPlateau,
                "H1"
        );
    }
}
