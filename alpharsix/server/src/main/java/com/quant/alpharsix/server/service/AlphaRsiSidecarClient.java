package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.Optional;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.normalizeBaseUrl;

/**
 * Single typed loopback HTTP adapter for the Python α-Rsi AI Harness sidecar (127.0.0.1:8095).
 * Centralizes base-URL loopback enforcement, X-Internal-Service-Token authentication,
 * JSON serialization, and uniform degradation logging across all α-Rsi collaborators.
 */
@Slf4j
@Component
public class AlphaRsiSidecarClient {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AlpharsixServerProperties properties;
    private final RestClient restClient;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();

    @Autowired
    public AlphaRsiSidecarClient(
            AlpharsixServerProperties properties,
            @Qualifier("alphaRsiLoopbackClient") RestClient restClient) {
        this.properties = properties;
        this.restClient = restClient;
    }

    public HealthProbeResult probeHealth() {
        try {
            String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
            String body = restClient.get()
                    .uri(baseUrl + "/internal/rsi/health")
                    .retrieve()
                    .body(String.class);
            if (body != null && !body.isBlank()) {
                Map<String, Object> parsed = mapper.readValue(body, MAP_TYPE);
                return new HealthProbeResult(true, parsed, null);
            }
            return new HealthProbeResult(false, Map.of(), "Empty health payload");
        } catch (Exception ex) {
            return new HealthProbeResult(false, Map.of(), ex.getMessage());
        }
    }

    public Optional<Map<String, Object>> postJsonOptional(String path, Object payload, String operation) {
        try {
            Map<String, Object> result = postJsonStrict(path, payload);
            return result.isEmpty() ? Optional.empty() : Optional.of(result);
        } catch (Exception ex) {
            log.debug("Python AI Harness unavailable for {} ({}): {}", operation, path, ex.getMessage());
            return Optional.empty();
        }
    }

    public Map<String, Object> postJsonStrict(String path, Object payload) throws Exception {
        String baseUrl = normalizeBaseUrl(properties.getRsiAgentUrl());
        String normalizedPath = path.startsWith("/") ? path : ("/" + path);
        var spec = restClient.post()
                .uri(baseUrl + normalizedPath)
                .contentType(MediaType.APPLICATION_JSON);
        String token = properties.getRsiInternalToken();
        if (token != null && !token.isBlank()) {
            spec = spec.header("X-Internal-Service-Token", token.trim());
        }
        String respBody = spec
                .body(mapper.writeValueAsString(payload))
                .retrieve()
                .body(String.class);
        if (respBody == null || respBody.isBlank()) {
            return Map.of();
        }
        return mapper.readValue(respBody, MAP_TYPE);
    }

    // --- Semantic Endpoint Helpers ---

    public Optional<Map<String, Object>> computeExitDiagnostics(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/attribution/exit-diagnostics", payload, "exit-diagnostics");
    }

    public Optional<Map<String, Object>> reconcile(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/attribution/reconcile", payload, "reconcile");
    }

    public Optional<Map<String, Object>> runAiDiagnose(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/attribution/ai-diagnose", payload, "ai-diagnose");
    }

    public Optional<Map<String, Object>> runFactorMining(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/attribution/factor-mining", payload, "factor-mining");
    }

    public Optional<Map<String, Object>> reflectTrial(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/agents/reflect", payload, "reflect-trial");
    }

    public Optional<Map<String, Object>> auditMql5(String source) {
        return postJsonOptional("/internal/rsi/guardrails/audit-mql5", Map.of("source", source), "audit-mql5");
    }

    public Optional<Map<String, Object>> verifySlotBoundary(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/guardrails/verify-slot-boundary", payload, "verify-slot-boundary");
    }

    public Optional<Map<String, Object>> runCausalCheck(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/guardrails/causal-check", payload, "causal-check");
    }

    public Map<String, Object> runDualLoopStrict(Map<String, Object> payload) throws Exception {
        return postJsonStrict("/internal/rsi/evolution/run-dual-loop", payload);
    }

    public Optional<Map<String, Object>> proposeL1(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/evolution/propose-l1", payload, "propose-l1");
    }

    public Optional<Map<String, Object>> evaluateGates(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/verification/evaluate-gates", payload, "evaluate-gates");
    }

    public Optional<Map<String, Object>> decideFunnel(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/verification/funnel-decide", payload, "funnel-decide");
    }

    public Optional<Map<String, Object>> runMonteCarlo(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/verification/monte-carlo", payload, "monte-carlo");
    }

    public Optional<Map<String, Object>> evaluateDrift(Map<String, Object> payload) {
        return postJsonOptional("/internal/rsi/monitoring/evaluate-drift", payload, "evaluate-drift");
    }

    public record HealthProbeResult(boolean reachable, Map<String, Object> payload, String error) {}
}
