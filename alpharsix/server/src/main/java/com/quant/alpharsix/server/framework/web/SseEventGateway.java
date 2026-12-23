package com.quant.alpharsix.server.framework.web;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

@Slf4j
@Component
@RequiredArgsConstructor
public class SseEventGateway {

    private final JsonMapper jsonMapper;
    private final Set<Client> clients = ConcurrentHashMap.newKeySet();
    private final ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public record PortalEvent(String type, Map<String, Object> payload) {}

    private record Frame(long id, String event, String json) {}

    public int activeClientCount() {
        return clients.size();
    }

    public SseEmitter registerClient() throws IOException {
        return registerClient(event -> true);
    }

    public SseEmitter registerClient(Predicate<PortalEvent> filter) throws IOException {
        if (closed.get() || writers.isShutdown()) throw new IOException("SSE gateway is closing");
        Predicate<PortalEvent> effectiveFilter = filter != null ? filter : event -> true;
        SseEmitter emitter = new SseEmitter(0L);
        Client client = new Client(emitter, effectiveFilter);
        emitter.onCompletion(() -> removeClient(client));
        emitter.onTimeout(() -> removeClient(client));
        emitter.onError(error -> removeClient(client));
        String connectedJson = jsonMapper.writeValueAsString(Map.of(
                "type", "CONNECTED",
                "utcMs", System.currentTimeMillis(),
                "activeClients", clients.size() + 1));
        client.frames.offer(new Frame(0L, "CONNECTED", connectedJson));
        clients.add(client);
        if (closed.get()) {
            removeClient(client);
            throw new IOException("SSE gateway is closing");
        }
        try {
            writers.submit(() -> writeFrames(client));
        } catch (RejectedExecutionException ex) {
            removeClient(client);
            throw new IOException("SSE gateway is closing", ex);
        }
        return emitter;
    }

    @EventListener
    public void broadcast(PortalEvent event) {
        if (closed.get() || clients.isEmpty()) return;
        long id = sequence.incrementAndGet();
        Frame frame;
        try {
            frame = new Frame(id, event.type(), jsonMapper.writeValueAsString(Map.of(
                    "id", id, "type", event.type(), "utcMs", System.currentTimeMillis(), "payload", event.payload())));
        } catch (RuntimeException ex) {
            log.warn("Failed to serialize SSE event {}", event.type(), ex);
            return;
        }
        for (Client client : clients) {
            boolean matches;
            try {
                matches = client.filter.test(event);
            } catch (RuntimeException ex) {
                log.debug("SSE client filter threw exception for {}: {}", event.type(), ex.getMessage());
                matches = false;
            }
            if (!matches) {
                continue;
            }
            if (!client.frames.offer(frame)) {
                removeClient(client);
                try {
                    writers.submit(client.emitter::complete);
                } catch (RejectedExecutionException ignored) {
                    client.emitter.complete();
                }
            }
        }
    }

    private void writeFrames(Client client) {
        try {
            while (clients.contains(client)) {
                Frame frame = client.frames.poll(20, TimeUnit.SECONDS);
                if (!clients.contains(client)) break;
                if (frame == null) {
                    client.emitter.send(SseEmitter.event().comment("keepalive " + System.currentTimeMillis()));
                } else if (frame.id() > 0L) {
                    client.emitter.send(SseEmitter.event().id(Long.toString(frame.id())).name(frame.event())
                            .data(frame.json(), MediaType.APPLICATION_JSON));
                } else if (!frame.event().isEmpty()) {
                    client.emitter.send(SseEmitter.event().name(frame.event())
                            .data(frame.json(), MediaType.APPLICATION_JSON));
                }
            }
        } catch (IOException | IllegalStateException ex) {
            log.debug("SSE connection closed: {}", ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            clients.remove(client);
            client.emitter.complete();
        }
    }

    private void removeClient(Client client) {
        if (clients.remove(client)) {
            client.frames.clear();
            client.frames.offer(new Frame(0, "", ""));
        }
    }

    @PreDestroy
    @EventListener(ContextClosedEvent.class)
    void shutdown() {
        if (!closed.compareAndSet(false, true)) return;
        var open = Set.copyOf(clients);
        clients.clear();
        for (Client client : open) {
            client.emitter.complete();
        }
        writers.shutdownNow();
    }

    private static final class Client {
        private final SseEmitter emitter;
        private final Predicate<PortalEvent> filter;
        private final ArrayBlockingQueue<Frame> frames = new ArrayBlockingQueue<>(64);

        private Client(SseEmitter emitter, Predicate<PortalEvent> filter) {
            this.emitter = emitter;
            this.filter = filter;
        }
    }
}
