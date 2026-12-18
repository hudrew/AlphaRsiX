package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.service.DialogueDevService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/research/dialogue/dev")
public class DialogueDevController {
    private final DialogueDevService dev;

    public DialogueDevController(DialogueDevService dev) { this.dev = dev; }

    @GetMapping("/readiness")
    public Object readiness(HttpServletRequest request) throws IOException {
        return dev.request(credential(request), "readiness", Map.of());
    }

    @GetMapping("/runs")
    public Object list(HttpServletRequest request) throws IOException {
        return dev.request(credential(request), "list", Map.of());
    }

    @PostMapping("/runs")
    public Object submit(HttpServletRequest request, @RequestBody Map<String, Object> body) throws IOException {
        if (body == null || !body.keySet().equals(Set.of("inputId", "confirmation", "idempotencyKey"))
            || !(body.get("inputId") instanceof String inputId) || !Boolean.TRUE.equals(body.get("confirmation"))
            || !(body.get("idempotencyKey") instanceof String key) || !key.matches("[A-Za-z0-9_-]{8,100}"))
            throw badRequest();
        UUID input;
        try { input = UUID.fromString(inputId); }
        catch (IllegalArgumentException ex) { throw badRequest(); }
        if (!input.toString().equals(inputId)) throw badRequest();
        return dev.request(credential(request), "submit",
                Map.of("inputId", input, "confirmation", true, "idempotencyKey", key));
    }

    @GetMapping("/runs/{id}")
    public Object find(HttpServletRequest request, @PathVariable UUID id) throws IOException {
        return dev.request(credential(request), "find", Map.of("id", id));
    }

    @PostMapping("/runs/{id}/cancel")
    public Object cancel(HttpServletRequest request, @PathVariable UUID id) throws IOException {
        return dev.request(credential(request), "cancel", Map.of("id", id));
    }

    @PostMapping("/runs/{id}/retry")
    public Object retry(HttpServletRequest request, @PathVariable UUID id,
                        @RequestBody Map<String, Object> body) throws IOException {
        if (body == null || !body.keySet().equals(Set.of("attempt")) || !(body.get("attempt") instanceof Integer attempt)
                || attempt < 1 || attempt >= 3) throw badRequest();
        return dev.request(credential(request), "retry", Map.of("id", id, "attempt", attempt));
    }

    private static String credential(HttpServletRequest request) {
        return (String) request.getAttribute("research.key");
    }

    private static BizException badRequest() {
        return new BizException(ErrorCode.BAD_REQUEST, "正式 DEV 请求字段不符合协议");
    }
}
