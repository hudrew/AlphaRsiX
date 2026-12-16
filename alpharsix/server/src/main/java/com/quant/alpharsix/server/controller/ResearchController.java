package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.web.RawResponse;
import com.quant.alpharsix.server.service.ResearchTaskService;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RawResponse
@RequestMapping("/api/research")
public class ResearchController {
    private static final Set<String> WORKER_ACTIONS = Set.of("claim", "renew", "complete", "fail");
    private static final Set<String> FACTOR_IDS = Set.of("mtf_01", "rev_01");
    private static final Set<String> FAILURE_CODES = Set.of("INPUT_NOT_MOUNTED", "INPUT_INVALID", "STAGING_UNAVAILABLE",
            "RECONCILIATION_TIMEOUT", "RECONCILIATION_FAILED", "ARTIFACT_INVALID");
    private final ResearchTaskService tasks;

    public ResearchController(ResearchTaskService tasks) {
        this.tasks = tasks;
    }

    @GetMapping
    public ResponseEntity<?> list(HttpServletRequest request) throws IOException {
        if (!tasks.isEnabled()) return reply(200, Map.of("disabled", true));
        return execute(request, "list", Map.of());
    }

    record FactorSubmission(UUID experiment, String factor) {}

    @GetMapping("/factor-train")
    public ResponseEntity<?> factorTrain(HttpServletRequest request) throws IOException {
        if (!tasks.isEnabled()) return reply(200, Map.of("disabled", true));
        return execute(request, "factor_list", Map.of());
    }

    @GetMapping("/factor-train/{experiment}/readiness")
    public ResponseEntity<?> factorReadiness(HttpServletRequest request, @PathVariable UUID experiment)
            throws IOException {
        return execute(request, "factor_readiness", Map.of("experiment", experiment));
    }

    @PostMapping("/factor-train")
    public ResponseEntity<?> submitFactorTrain(HttpServletRequest request, @RequestBody FactorSubmission body)
            throws IOException {
        if (body.experiment() == null || body.factor() == null || !FACTOR_IDS.contains(body.factor())) {
            return reply(400, Map.of("error", "请选择内置因子和已登记的训练实验"));
        }
        return execute(request, "factor_submit", Map.of("experiment", body.experiment(), "factor", body.factor()));
    }

    record RetrySubmission(Integer epoch) {}

    @PostMapping("/factor-train/tasks/{id}/retry")
    public ResponseEntity<?> retryFactorTrain(HttpServletRequest request, @PathVariable UUID id,
                                              @RequestBody RetrySubmission body) throws IOException {
        if (body.epoch() == null || body.epoch() < 1) return reply(400, Map.of("error", "缺少失败尝试编号"));
        return execute(request, "factor_retry", Map.of("id", id, "epoch", body.epoch()));
    }

    record Submission(UUID experiment) {}

    @PostMapping("/tasks")
    public ResponseEntity<?> submit(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key,
                                    @RequestBody Submission body) throws IOException {
        if (body.experiment() == null) return reply(400, Map.of("error", "缺少预登记实验"));
        return execute(request, "submit", Map.of("key", key, "experiment", body.experiment()));
    }

    @PostMapping("/tasks/{id}/{action:cancel|publish}")
    public ResponseEntity<?> change(HttpServletRequest request, @PathVariable UUID id,
                                    @PathVariable String action) throws IOException {
        return execute(request, action, Map.of("id", id));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record WorkerCommand(String action, UUID id, Integer epoch, JsonNode summary, String queue, String reason) {
        Map<String, ?> parameters() {
            return switch (action) {
                case "claim" -> queue == null ? Map.of() : Map.of("queue", queue);
                case "complete" -> Map.of("id", id, "epoch", epoch, "summary", summary);
                case "fail" -> reason == null ? Map.of("id", id, "epoch", epoch)
                        : Map.of("id", id, "epoch", epoch, "reason", reason);
                default -> Map.of("id", id, "epoch", epoch);
            };
        }

        boolean isValid() {
            return action != null && WORKER_ACTIONS.contains(action)
                    && ("claim".equals(action) || (id != null && epoch != null && epoch > 0))
                    && (reason == null || ("fail".equals(action) && FAILURE_CODES.contains(reason)))
                    && (!"complete".equals(action) || (summary != null && summary.isObject()));
        }
    }

    @PostMapping("/worker")
    public ResponseEntity<?> worker(HttpServletRequest request,
                                    @io.swagger.v3.oas.annotations.parameters.RequestBody(
                                            content = @Content(schema = @Schema(implementation = WorkerCommand.class)))
                                    @RequestBody String raw) throws IOException {
        if (raw.getBytes(StandardCharsets.UTF_8).length > 65536) return reply(413, Map.of("error", "摘要过大"));
        WorkerCommand body;
        try {
            body = JsonYamlUtils.strictJsonReader().forType(WorkerCommand.class).readValue(raw);
        } catch (JsonProcessingException ex) {
            return reply(400, Map.of("error", "无效执行器请求"));
        }
        if (body == null || !body.isValid()) return reply(400, Map.of("error", "无效执行器请求"));
        return execute(request, body.action(), body.parameters());
    }

    private ResponseEntity<?> execute(HttpServletRequest request, String action, Map<String, ?> body) throws IOException {
        var result = tasks.execute((String) request.getAttribute("research.key"), action, body);
        if (!result.has("error")) return reply(200, JsonYamlUtils.jsonMapper().convertValue(result, Map.class));
        int status = result.path("error").intValue();
        if (status == 409 && ("factor_submit".equals(action) || "factor_retry".equals(action)) && result.path("reason").isTextual()) {
            return reply(409, Map.of("error", "输入就绪检查未通过", "reason", result.path("reason").textValue()));
        }
        String message = switch (status) {
            case 403 -> "没有研究权限或凭据已失效";
            case 503 -> "研究库未启用";
            default -> "请求与实验、制品或任务状态不符";
        };
        return reply(status, Map.of("error", message));
    }

    private static ResponseEntity<?> reply(int status, Object data) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(data);
    }
}
