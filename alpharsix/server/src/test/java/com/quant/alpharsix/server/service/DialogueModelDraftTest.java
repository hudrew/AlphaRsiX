package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DialogueModelDraftTest {
    @Test
    void modelOnlyFillsUnspecifiedFieldsAndNeverGetsArchivesOrPaths() {
        var request = new AtomicReference<Map<String, Object>>();
        var app = new DialogueModelDraft("test-local:8b", payload -> {
            request.set(payload);
            return """
                    {"observationSeconds":10,"outcomeSeconds":30,"direction":"LONG"}
                    """;
        }, 1000);
        String question = "黄金过去 5 秒上涨超过 1.25 美元，接下来半分钟更容易顺势吗？";
        var draft = app.assist(question);
        assertEquals("LOCAL_MODEL", draft.source());
        assertEquals(5, draft.card().observationSeconds()); // Explicit input wins over the model.
        assertEquals(30, draft.card().outcomeSeconds());
        assertEquals("LONG", draft.card().direction());
        assertEquals(1.25, draft.card().thresholdMaxUsd());
        assertEquals(question, request.get().get("prompt"));
        assertEquals(false, request.get().get("stream"));
        assertEquals(java.util.Set.of("model", "prompt", "system", "stream", "think", "format", "options"),
                request.get().keySet());
        assertThrows(BizException.class, () -> app.assist("黄金用 2 小时动量或改 EURUSD"));
        assertThrows(BizException.class, () -> app.assist("黄金之前 5 分钟上涨后顺势吗"));
    }

    @Test
    void disabledAndMalformedRepliesFallBackWithoutPassingModelTextToPage() {
        var disabled = new DialogueModelDraft("sample:remote-cloud", body -> {
            throw new AssertionError("No request expected");
        }, 100);
        assertFalse(disabled.available());
        assertEquals("LOCAL_TEMPLATE", disabled.assist("黄金未来会顺势吗").source());

        for (String invalid : new String[]{"", "null",
                "{\"observationSeconds\":5,\"outcomeSeconds\":35,\"direction\":\"LONG\"}",
                "{\"observationSeconds\":5,\"outcomeSeconds\":10,\"direction\":\"SHORT\",\"path\":\"private\"}",
                "{\"observationSeconds\":5,\"observationSeconds\":10,\"outcomeSeconds\":10,\"direction\":null}",
                "{\"observationSeconds\":5,\"outcomeSeconds\":30,\"direction\":null} {}"}) {
            var model = new DialogueModelDraft("local-model", unused -> invalid, 1000);
            var result = model.assist("黄金未来顺势吗");
            assertEquals("LOCAL_TEMPLATE", result.source());
            assertTrue(result.needsReview().stream().anyMatch(note -> note.contains("本地模板")));
            assertFalse(result.toString().contains("private"));
        }
    }

    @Test
    void suspectedSensitiveInputDoesNotReachEvenTheLocalModel() {
        var app = new DialogueModelDraft("local", body -> {
            throw new AssertionError("Sensitive content must not enter the model");
        }, 1000);
        for (String question : new String[]{"黄金未来顺势吗？密码请勿记录", "黄金 2548 UTC 测试", "黄金 https://example.invalid"}) {
            var result = app.assist(question);
            assertEquals("LOCAL_TEMPLATE", result.source());
            assertTrue(result.needsReview().stream().anyMatch(note -> note.contains("未发送")));
        }
    }

    @Test
    void timeoutRecoversAndDoesNotQueueAnotherModelRequestWhileWorkerRemainsActive() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var app = new DialogueModelDraft("local-model", body -> {
            entered.countDown();
            // Simulates a local transport still unwinding after an interruption.
            while (release.getCount() > 0) {
                try { release.await(2, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { }
            }
            return "{}";
        }, 100);
        try {
            var fallback = app.assist("黄金未来顺势吗");
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertEquals("LOCAL_TEMPLATE", fallback.source());
            assertTrue(fallback.needsReview().stream().anyMatch(note -> note.contains("超时")));
            assertTrue(app.assist("黄金未来继续顺势吗").needsReview().stream().anyMatch(note -> note.contains("正在")));
        } finally {
            release.countDown();
        }
    }

    @Test
    void loopbackWireUsesOllamaEnvelopeAndRejectsNonLocalTransport() throws Exception {
        var received = new AtomicReference<String>();
        var listener = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        listener.createContext("/api/generate", ex -> {
            try (ex) {
                received.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] body = JsonYamlUtils.jsonMapper().writeValueAsBytes(Map.of("done", true, "response",
                        "{\"observationSeconds\":10,\"outcomeSeconds\":30,\"direction\":\"BOTH\"}"));
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            }
        });
        listener.start();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + listener.getAddress().getPort() + "/api/generate");
            var draft = new DialogueModelDraft("fake-local", OllamaDraftTransport.local(endpoint), 1500)
                    .assist("黄金，观察十秒，往后三十秒，双向都想研究");
            assertEquals("LOCAL_MODEL", draft.source());
            assertEquals(10, draft.card().observationSeconds());
            assertEquals(30, draft.card().outcomeSeconds());
            assertTrue(JsonYamlUtils.jsonMapper().readTree(received.get()).path("format").isObject());
            assertThrows(IllegalArgumentException.class,
                    () -> OllamaDraftTransport.local(URI.create("http://example.invalid:11434/api/generate")));
        } finally {
            listener.stop(0);
        }
    }
}
