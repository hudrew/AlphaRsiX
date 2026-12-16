package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.web.RawResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.sql.SQLException;
import java.util.*;

/** Database credentials stay server-side. Single SQL statements own the complete state transition. */
@RestController
@RawResponse
@RequestMapping("/api/research")
public class ResearchController {
    private static final String PUBLICATION_CONFLICT_SQLSTATE = "P0409";

    private final boolean enabled;
    private final ObjectProvider<JdbcClient> db;
    private final ObjectMapper json = JsonYamlUtils.jsonMapper();

    public ResearchController(@Value("${alpharsix.research.enabled:false}") boolean enabled,
                              ObjectProvider<JdbcClient> db) {
        this.enabled = enabled;
        this.db = db;
    }

    @GetMapping
    public ResponseEntity<?> list(HttpServletRequest request) throws Exception {
        if (!enabled) return reply(200,Map.of("disabled",true));
        return execute(request,"list",Map.of());
    }

    record Submission(UUID experiment) {}
    @PostMapping("/tasks")
    public ResponseEntity<?> submit(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key,
                                    @RequestBody Submission body) throws Exception {
        if (body.experiment()==null) return reply(400,Map.of("error","缺少预登记实验"));
        return execute(request,"submit",Map.of("key",key,"experiment",body.experiment()));
    }

    @PostMapping("/tasks/{id}/{action:cancel|publish}")
    public ResponseEntity<?> change(HttpServletRequest request, @PathVariable UUID id,
                                    @PathVariable String action) throws Exception {
        return execute(request,action,Map.of("id",id));
    }

    record WorkerCommand(String action, UUID id, Integer epoch, Map<String,Object> summary) {}
    @PostMapping("/worker")
    public ResponseEntity<?> worker(HttpServletRequest request, @RequestBody WorkerCommand body) throws Exception {
        if (body.action()==null || !Set.of("claim","renew","complete","fail").contains(body.action())
                || (!body.action().equals("claim") && (body.id()==null || body.epoch()==null)))
            return reply(400,Map.of("error","无效执行器请求"));
        return execute(request,body.action(),body);
    }

    private ResponseEntity<?> execute(HttpServletRequest request, String op, Object body) throws Exception {
        if (!enabled || db.getIfAvailable()==null) return reply(503,Map.of("error","研究库未启用"));
        String key = (String)request.getAttribute("research.key");
        if (key == null || key.isBlank()) return reply(403,Map.of("error","需要研究授权"));
        String fingerprint = CryptoHashUtils.sha256Hex(key);
        String payload = json.writeValueAsString(body);
        if (payload.length()>65536) return reply(413,Map.of("error","摘要过大"));
        String response;
        try {
            response = db.getObject().sql("select ah.request(?,?,cast(? as jsonb))::text")
                    .params(fingerprint,op,payload).query(String.class).single();
        } catch (DataAccessException ex) {
            if ("publish".equals(op) && ex.getMostSpecificCause() instanceof SQLException sqlError
                    && PUBLICATION_CONFLICT_SQLSTATE.equals(sqlError.getSQLState())) {
                return reply(409,Map.of("error","发布需要已批准且独立核验的制品回执"));
            }
            throw ex;
        }
        JsonNode result = json.readTree(response);
        if (result.has("error")) {
            int status = result.get("error").asInt();
            return reply(status,Map.of("error",status==403 ? "没有研究权限或凭据已失效" : "请求与实验或任务状态不符"));
        }
        return reply(200,json.readValue(response,Map.class));
    }

    private static ResponseEntity<?> reply(int status,Object data) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(data);
    }
}
