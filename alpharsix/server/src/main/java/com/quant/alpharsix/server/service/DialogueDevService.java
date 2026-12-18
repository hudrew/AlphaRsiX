package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Approved metadata and aggregate DEV results only. This web bean has no input mounts or worker commands. */
@Service
public class DialogueDevService {
    private static final Set<String> BROWSER = Set.of("readiness", "list", "find", "submit", "cancel", "retry");
    private final boolean enabled;
    private final boolean isolatedResearchDb;
    private final ObjectProvider<JdbcClient> db;

    public DialogueDevService(
            @Value("${alpharsix.dialogue.dev-enabled:${ALPHARSIX_DIALOGUE_DEV_ENABLED:false}}") boolean enabled,
            @Value("${alpharsix.research.enabled:false}") boolean isolatedResearchDb,
            ObjectProvider<JdbcClient> db) {
        this.enabled = enabled;
        this.isolatedResearchDb = isolatedResearchDb;
        this.db = db;
    }

    public Object request(String key, String action, Map<String, ?> details) throws IOException {
        if (action == null || !BROWSER.contains(action)) throw new BizException(ErrorCode.FORBIDDEN);
        boolean readiness = "readiness".equals(action);
        if (!enabled) return inaccessible(readiness, "DEV_DISABLED");
        if (!isolatedResearchDb) return inaccessible(readiness, "DEV_STORE_UNAVAILABLE");
        if (key == null || key.isBlank()) throw new BizException(ErrorCode.FORBIDDEN);
        JdbcClient database = db.getIfAvailable();
        if (database == null) return inaccessible(readiness, "DEV_STORE_UNAVAILABLE");
        JsonNode response;
        var json = JsonYamlUtils.jsonMapper();
        try {
            String raw = database.sql("select ah.dialogue_dev_request(?,?,cast(? as jsonb))::text")
                    .params(CryptoHashUtils.sha256Hex(key), action, json.writeValueAsString(details))
                    .query(String.class).single();
            response = json.readTree(raw);
        } catch (DataAccessException ex) {
            return inaccessible(readiness, "DEV_STORE_UNAVAILABLE");
        }
        if (!response.has("error")) return response;
        int status = response.path("error").intValue();
        String reason = response.path("reasonCode").asText("");
        ErrorCode error = switch (status) {
            case 400 -> ErrorCode.BAD_REQUEST;
            case 403 -> ErrorCode.FORBIDDEN;
            case 404 -> ErrorCode.NOT_FOUND;
            case 409 -> ErrorCode.CONFLICT;
            default -> ErrorCode.SCHEDULER_UNAVAILABLE;
        };
        if (Set.of("DEV_QUEUE_DISABLED", "DEV_NO_APPROVED_INPUT").contains(reason)) {
            throw new BizException(error, "正式 DEV 就绪检查未通过", Map.of("reasonCode", reason));
        }
        throw new BizException(error);
    }

    private static Object inaccessible(boolean readiness, String reasonCode) {
        if (readiness) return Map.of("available", false, "reasonCode", reasonCode, "inputs", List.of());
        throw new BizException(ErrorCode.SCHEDULER_UNAVAILABLE, "正式 DEV 未启用或暂不可用",
                Map.of("reasonCode", reasonCode));
    }
}
