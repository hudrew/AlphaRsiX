package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.exception.BizException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DialogueResearchServiceTest {
    @Test
    void explicitCancellationCannotPublishAndRetryKeepsFrozenCard() throws Exception {
        var entered = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var svc = new DialogueResearchService((card, cancelled) -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                try {
                    if (!unblock.await(3, TimeUnit.SECONDS)) throw new AssertionError("cancel test did not unblock");
                } catch (InterruptedException ignored) {
                    // Even a worker that returns after interruption cannot overwrite CANCELLED.
                }
            }
            return new DialogueTickReplay.Result("INSUFFICIENT_EVIDENCE", 0, List.of());
        });
        try {
            String session = UUID.randomUUID().toString();
            var first = svc.start(session, fixture(), "synthetic-xauusd-v1", true);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertEquals(DialogueResearchService.State.CANCELLED, svc.cancel(first.id().toString(), session).state());
            unblock.countDown();
            var retry = svc.retry(first.id().toString(), session);
            assertNotEquals(first.id(), retry.id());
            assertEquals(first.cardHash(), retry.cardHash());
            assertEquals(retry.id(), svc.retry(first.id().toString(), session).id());
            assertEquals(retry.id(), svc.start(session, fixture(), "synthetic-xauusd-v1", true).id());
            assertEquals(2, svc.list(session).size());
            assertEquals(List.of(), svc.list(UUID.randomUUID().toString()));
            assertNull(svc.find(first.id().toString(), session).result());
        } finally {
            unblock.countDown();
            svc.stop();
        }
    }

    @Test
    void draftAsksForHumanConfirmationAndRejectsUnsupportedSemantics() {
        var d = DialogueResearchCard.draft("黄金过去 5 秒或 10 秒涨跌超过 1.25 美元，未来 30 秒顺势吗？");
        assertEquals(5, d.card().observationSeconds());
        assertEquals(30, d.card().outcomeSeconds());
        assertEquals(1.25, d.card().thresholdMinUsd());
        assertEquals(1.25, d.card().thresholdMaxUsd());
        assertTrue(d.needsReview().stream().anyMatch(s -> s.contains("多个选项")));
        assertThrows(BizException.class, () -> DialogueResearchCard.draft("黄金过去 3 秒，未来 30 秒顺势吗？"));
        assertThrows(BizException.class, () -> DialogueResearchCard.draft("黄金和 EURUSD 跨品种信号"));
        var extra = new LinkedHashMap<>(fixture());
        extra.put("path", "/unrecognized");
        assertThrows(BizException.class, () -> DialogueResearchCard.parse(extra));
    }

    private static Map<String, Object> fixture() {
        return Map.ofEntries(Map.entry("symbol", "XAUUSD.s"), Map.entry("observationSeconds", 5),
                Map.entry("outcomeSeconds", 10), Map.entry("thresholdMinUsd", .5),
                Map.entry("thresholdStepUsd", .5), Map.entry("thresholdMaxUsd", 2),
                Map.entry("direction", "BOTH"), Map.entry("priceLevelMode", "RANGE_15M"),
                Map.entry("quoteAgeMs", 1000), Map.entry("delayMs", 250),
                Map.entry("commissionUsd", 0), Map.entry("slippageUsd", .05));
    }
}
