package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext.BacktestTaskRecord;
import com.quant.alpharsix.server.service.AlpharsixPortalContext.TaskSubmitRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlpharsixPortalContextTaskHistoryTest {
    @Test
    void retainsActiveTasksWhileTrimmingOnlyTerminalHistory(@TempDir Path output) throws Exception {
        var metrics = new SimpleMeterRegistry();
        var executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                new CountDownLatch(1).await();
                return null;
            });
            var context = new AlpharsixPortalContext(null, null, null, metrics, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null);
            ReflectionTestUtils.setField(context, "jobExecutor", executor);
            ReflectionTestUtils.setField(context, "outputDir", output);
            var request = new TaskSubmitRequest(List.of("XAUUSD"), "SYNTHETIC", "off", 1, 1, false);
            var running = context.submitBacktestTask(request);
            running.status = "RUNNING";
            var queued = context.submitBacktestTask(request);
            var oldestCompleted = context.submitBacktestTask(request);
            oldestCompleted.status = "COMPLETED";
            for (int i = 0; i < 100; i++) {
                context.submitBacktestTask(request).status = "COMPLETED";
            }
            var newest = context.submitBacktestTask(request);

            var listed = context.listTasksNewestFirst();
            assertEquals(newest.taskId, listed.getFirst().taskId);
            assertEquals(103, listed.size());
            assertTrue(listed.containsAll(List.of(running, queued)));
            assertTrue(listed.stream().noneMatch(task -> task.taskId.equals(oldestCompleted.taskId)));
            List<BacktestTaskRecord> persisted = JsonYamlUtils.jsonMapper().readValue(
                    output.resolve("tasks_history.json").toFile(), new TypeReference<>() {});
            assertEquals(listed.reversed().stream().map(task -> task.taskId).toList(),
                    persisted.stream().map(task -> task.taskId).toList());
        } finally {
            executor.shutdownNow();
            metrics.close();
        }
    }
}
