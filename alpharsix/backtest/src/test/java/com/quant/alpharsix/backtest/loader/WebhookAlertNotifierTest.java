package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.spi.HotStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WebhookAlertNotifierTest {
    private static final AlertSignal SIGNAL = new AlertSignal("same-alert", "XAUUSD", Timeframe.M5, 123L,
            "DEMO", "DEMO", "HIGH", null, 1.0, null, false, "test title", "test body");
    private final WebhookAlertNotifier notifier = new WebhookAlertNotifier("https://example.invalid", 0);
    private HotStateStore previousStore;

    @BeforeEach
    void resetDedup() {
        previousStore = WebhookAlertNotifier.getDedupStore();
        WebhookAlertNotifier.setDedupStore(null);
        WebhookAlertNotifier.clearLocalDedupCacheForTest();
    }

    @AfterEach
    void restoreDedup() {
        WebhookAlertNotifier.clearLocalDedupCacheForTest();
        WebhookAlertNotifier.setDedupStore(previousStore);
    }

    @Test
    void retriesAnExplicitUpstreamErrorOnceAndOnlyDedupesAfterSuccess() {
        AtomicInteger calls = new AtomicInteger();
        var result = notifier.deliverAlert(SIGNAL, ignored -> calls.incrementAndGet() == 1 ? 503 : 200).orElseThrow();
        assertEquals(new WebhookAlertNotifier.DeliveryResult(true, 200, 2), result);
        assertTrue(notifier.deliverAlert(SIGNAL, ignored -> fail("confirmed alert resent")).isEmpty());
    }

    @Test
    void failuresReleaseClaimAndCanBeRedeliveredByTheNextDispatch() {
        AtomicInteger calls = new AtomicInteger();
        var result = notifier.deliverAlert(SIGNAL, ignored -> { calls.incrementAndGet(); return 503; }).orElseThrow();
        assertEquals(new WebhookAlertNotifier.DeliveryResult(false, 503, 2), result);
        assertEquals(2, calls.get());
        assertTrue(notifier.deliverAlert(SIGNAL, ignored -> 204).orElseThrow().delivered());
    }

    @Test
    void rejectsRateLimitOrAmbiguousTimeoutWithoutAnImmediateRetry() {
        for (int status : new int[] {429, 403, -1, -2}) {
            assertEquals(new WebhookAlertNotifier.DeliveryResult(false, status, 1),
                    notifier.deliverAlert(SIGNAL, ignored -> status).orElseThrow());
        }
        assertTrue(notifier.deliverAlert(SIGNAL, ignored -> 204).orElseThrow().delivered());
    }

    @Test
    void doesNotSendTheSameEventConcurrently() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var result = worker.submit(() -> notifier.deliverAlert(SIGNAL, ignored -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
                return 200;
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(notifier.deliverAlert(SIGNAL, ignored -> fail("duplicate in flight")).isEmpty());
            } finally {
                release.countDown();
            }
            assertTrue(result.get(5, TimeUnit.SECONDS).orElseThrow().delivered());
        }
    }

    @Test
    void sharedClaimBlocksOtherProcessesThenReleasesFailureAndPersistsSuccess() {
        Map<String, String> shared = new ConcurrentHashMap<>();
        var store = (HotStateStore) Proxy.newProxyInstance(HotStateStore.class.getClassLoader(),
                new Class<?>[] {HotStateStore.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "isAvailable" -> true;
                    case "get" -> Optional.ofNullable(shared.get(args[0]));
                    case "setIfAbsent" -> Optional.of(shared.putIfAbsent((String) args[0], (String) args[1]) == null);
                    case "set" -> { shared.put((String) args[0], (String) args[1]); yield null; }
                    case "delete" -> { shared.remove(args[0]); yield null; }
                    default -> InvocationHandler.invokeDefault(proxy, method, args);
                });
        WebhookAlertNotifier.setDedupStore(store);
        String key = "legacy-default|" + SIGNAL.alertId();
        String flightKey = "alert:inflight:" + key;
        String deliveredKey = WebhookAlertNotifier.REDIS_DEDUP_PREFIX + key;

        assertTrue(store.tryLock(flightKey, "other-process", java.time.Duration.ofSeconds(45)));
        assertTrue(notifier.deliverAlert(SIGNAL, ignored -> fail("shared claim bypassed")).isEmpty());
        assertEquals("other-process", shared.get(flightKey));
        store.unlock(flightKey, "other-process");

        assertFalse(notifier.deliverAlert(SIGNAL, ignored -> 503).orElseThrow().delivered());
        assertFalse(shared.containsKey(flightKey));
        assertFalse(shared.containsKey(deliveredKey));
        WebhookAlertNotifier.clearLocalDedupCacheForTest();

        var nextInstance = new WebhookAlertNotifier("https://example.invalid", 0);
        assertTrue(nextInstance.deliverAlert(SIGNAL, ignored -> 204).orElseThrow().delivered());
        assertFalse(shared.containsKey(flightKey));
        assertTrue(shared.containsKey(deliveredKey));
        WebhookAlertNotifier.clearLocalDedupCacheForTest();
        assertTrue(notifier.deliverAlert(SIGNAL, ignored -> fail("shared success marker ignored")).isEmpty());
    }

    @Test
    void oldAlertsStayMutedAndProviderErrorsInsideHttp200AreNotSuccess() {
        var expired = new WebhookAlertNotifier("https://example.invalid", 124);
        assertTrue(expired.deliverAlert(SIGNAL, ignored -> fail("old alert was sent")).isEmpty());
        assertTrue(WebhookAlertNotifier.providerAccepted("WECOM", "{\"errcode\":0}"));
        assertFalse(WebhookAlertNotifier.providerAccepted("DINGTALK", "{\"errcode\":310000}"));
        assertTrue(WebhookAlertNotifier.providerAccepted("FEISHU", "{\"StatusCode\":0}"));
        assertFalse(WebhookAlertNotifier.providerAccepted("FEISHU", "{\"code\":19001}"));
        assertTrue(WebhookAlertNotifier.providerAccepted("TELEGRAM", "{\"ok\":true}"));
        assertFalse(WebhookAlertNotifier.providerAccepted("TELEGRAM", "{\"ok\":false}"));
        assertFalse(WebhookAlertNotifier.providerAccepted("WECOM", "{}"));
        assertTrue(WebhookAlertNotifier.providerAccepted("GENERIC", ""));
    }
}
