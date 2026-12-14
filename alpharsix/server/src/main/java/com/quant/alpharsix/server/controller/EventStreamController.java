package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.server.framework.web.RawResponse;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

/**
 * Real-time Server-Sent Events (SSE) push stream controller.
 */
@Tag(name = "Event Stream", description = "SSE 实时事件流推送")
@RestController
@RequestMapping("/api/stream")
@RequiredArgsConstructor
public class EventStreamController {

    private final SseEventGateway sseGateway;

    @RawResponse
    @Operation(summary = "订阅实时事件流 (SSE)")
    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        return sseGateway.registerClient();
    }
}
