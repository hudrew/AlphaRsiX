package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** File verification runs between short, independently authorized database calls. */
@Slf4j
@Service
public class ResearchTaskService {
    private final boolean enabled;
    private final ObjectProvider<JdbcClient> db;
    private final ResearchArtifactService artifacts;
    private final ResearchInputReadiness inputReadiness;

    public ResearchTaskService(@Value("${alpharsix.research.enabled:false}") boolean enabled,
                               ObjectProvider<JdbcClient> db, ResearchArtifactService artifacts,
                               ResearchInputReadiness inputReadiness) {
        this.enabled = enabled;
        this.db = db;
        this.artifacts = artifacts;
        this.inputReadiness = inputReadiness;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public JsonNode execute(String key, String action, Map<String, ?> body) throws IOException {
        var database = enabled ? db.getIfAvailable() : null;
        if (database == null) return error(503);
        if (key == null || key.isBlank()) return error(403);
        String fingerprint = CryptoHashUtils.sha256Hex(key);
        return switch (action) {
            case "complete", "publish" -> verifyAndExecute(database, fingerprint, action, body);
            case "factor_list" -> devTask(database, fingerprint, "list", body);
            case "factor_retry" -> retryFactorTask(database, fingerprint, body);
            case "fail" -> body.containsKey("reason") ? devTask(database, fingerprint, "fail", body)
                    : request(database, fingerprint, action, body);
            case "factor_readiness", "factor_submit" -> checkFactorInput(database, fingerprint, action, body);
            default -> request(database, fingerprint, action, body);
        };
    }

    private JsonNode verifyAndExecute(JdbcClient database, String fingerprint, String action, Map<String, ?> body)
            throws IOException {
        UUID task = (UUID) body.get("id");
        boolean complete = "complete".equals(action);
        var reference = complete ? Map.of("id", task, "epoch", body.get("epoch")) : Map.of("id", task);
        JsonNode prepared = request(database, fingerprint, "prepare_" + action, reference);
        if (prepared.has("error")) return prepared;
        var attempt = new ResearchArtifactService.Attempt(UUID.fromString(prepared.path("workspace").textValue()),
                task, prepared.path("epoch").intValue(), prepared.path("input").textValue(),
                prepared.path("plan").textValue(), prepared.path("classification").textValue(),
                prepared.path("bundle").textValue());
        ResearchArtifactService.Verified verified;
        try {
            verified = artifacts.verify(attempt, complete ? (JsonNode) body.get("summary") : null);
        } catch (IOException ex) {
            log.warn("Research artifact verification failed for action={}, task={}, epoch={}, failure={}",
                    action, task, attempt.epoch(), ex.getClass().getSimpleName());
            return error(409);
        }

        var proof = Map.of("workspace", attempt.workspace(), "epoch", attempt.epoch(), "input", attempt.input(),
                "plan", attempt.plan(), "classification", attempt.classification(), "bundle", verified.seal());
        var verifiedBody = new LinkedHashMap<String, Object>(reference);
        verifiedBody.put("proof", proof);
        if (complete) verifiedBody.put("summary", verified.summary());
        return request(database, fingerprint, action, verifiedBody);
    }

    private static JsonNode request(JdbcClient database, String fingerprint, String action, Map<String, ?> body)
            throws IOException {
        var json = JsonYamlUtils.jsonMapper();
        try {
            String response = database.sql("select ah.request(?,?,cast(? as jsonb))::text")
                    .params(fingerprint, action, json.writeValueAsString(body)).query(String.class).single();
            return json.readTree(response);
        } catch (DataAccessException ex) {
            if (ex.getMostSpecificCause() instanceof SQLException sqlError) {
                if ("publish".equals(action) && "P0409".equals(sqlError.getSQLState())) return error(409);
                if ("complete".equals(action) && "42501".equals(sqlError.getSQLState())) return error(403);
            }
            throw ex;
        }
    }

    private JsonNode retryFactorTask(JdbcClient database, String fingerprint, Map<String, ?> body) throws IOException {
        var identity = devTask(database, fingerprint, "retry_lookup", body);
        if (identity.has("error")) return identity;
        var status = inputReadiness.check(identity);
        if (status != ResearchInputReadiness.Status.READY) {
            return JsonYamlUtils.jsonMapper().createObjectNode().put("error", 409).put("reason", status.name());
        }
        var checked = new LinkedHashMap<String, Object>(body);
        checked.put("checked", identity);
        return devTask(database, fingerprint, "retry", checked);
    }

    private static JsonNode devTask(JdbcClient database, String fingerprint, String operation, Map<String, ?> body)
            throws IOException {
        var json = JsonYamlUtils.jsonMapper();
        try {
            String response = database.sql("select ah.dev_task_control(?,?,cast(? as jsonb))::text")
                    .params(fingerprint, operation, json.writeValueAsString(body)).query(String.class).single();
            return json.readTree(response);
        } catch (DataAccessException ex) {
            if (ex.getMostSpecificCause() instanceof SQLException sqlError
                    && ("42501".equals(sqlError.getSQLState()) || "42883".equals(sqlError.getSQLState()))) {
                return error(503);
            }
            throw ex;
        }
    }

    private JsonNode checkFactorInput(JdbcClient database, String fingerprint, String action, Map<String, ?> body)
            throws IOException {
        var identity = factorGuard(database, fingerprint, "lookup", Map.of("experiment", body.get("experiment")));
        if (identity.has("error")) return identity;
        var status = inputReadiness.check(identity);
        if ("factor_readiness".equals(action)) {
            return JsonYamlUtils.jsonMapper().createObjectNode()
                    .put("ready", status == ResearchInputReadiness.Status.READY).put("reason", status.name());
        }
        if (status != ResearchInputReadiness.Status.READY) {
            return JsonYamlUtils.jsonMapper().createObjectNode().put("error", 409).put("reason", status.name());
        }
        var authorized = new LinkedHashMap<String, Object>(body);
        authorized.put("checked", identity);
        return factorGuard(database, fingerprint, "submit", authorized);
    }

    private static JsonNode factorGuard(JdbcClient database, String fingerprint, String operation, Map<String, ?> body)
            throws IOException {
        var json = JsonYamlUtils.jsonMapper();
        try {
            String response = database.sql("select ah.factor_train_guard(?,?,cast(? as jsonb))::text")
                    .params(fingerprint, operation, json.writeValueAsString(body)).query(String.class).single();
            return json.readTree(response);
        } catch (DataAccessException ex) {
            if (ex.getMostSpecificCause() instanceof SQLException sqlError
                    && ("42501".equals(sqlError.getSQLState()) || "42883".equals(sqlError.getSQLState()))) {
                return error(503);
            }
            throw ex;
        }
    }

    private static JsonNode error(int code) {
        return JsonYamlUtils.jsonMapper().createObjectNode().put("error", code);
    }
}
