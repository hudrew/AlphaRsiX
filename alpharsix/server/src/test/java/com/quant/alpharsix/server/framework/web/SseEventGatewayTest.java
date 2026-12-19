package com.quant.alpharsix.server.framework.web;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SseEventGatewayTest {

    @Test
    void concurrentRegisterBroadcastAndIdempotentShutdown() throws Exception {
        SseEventGateway gateway = new SseEventGateway(JsonMapper.builder().build());
        int clientCount = 16;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(clientCount);
        List<SseEmitter> emitters = java.util.Collections.synchronizedList(new ArrayList<>());

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < clientCount; i++) {
                pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        SseEmitter emitter = gateway.registerClient();
                        assertNotNull(emitter);
                        emitters.add(emitter);
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
        }

        assertEquals(clientCount, emitters.size());
        assertEquals(clientCount, gateway.activeClientCount());

        gateway.broadcast(new SseEventGateway.PortalEvent("PING", Map.of("ok", true)));
        gateway.shutdown();
        gateway.shutdown();

        assertEquals(0, gateway.activeClientCount());
        assertThrows(IOException.class, gateway::registerClient);
    }
}
