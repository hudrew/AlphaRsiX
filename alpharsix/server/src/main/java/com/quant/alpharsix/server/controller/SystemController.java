package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.admin.InMemoryLogBufferAppender;
import com.quant.alpharsix.backtest.scheduler.SchedulerConfig;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SecretMaskUtils;
import com.quant.alpharsix.server.service.AlphaRsiService;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import com.quant.alpharsix.server.service.ResilientMarketOpsService;
import com.quant.alpharsix.server.service.UiPreferencesService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * System observability, live log ring buffer, YAML config history/rollback, and PostgreSQL 8-table probe APIs.
 */
@Tag(name = "System & Operations", description = "系统运行监控、配置版本回滚、实时日志与 PG 探活")
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class SystemController {

    private static final List<String> CORE_TABLES = List.of(
            "t_instrument_spec", "t_engine_run", "t_market_bar", "t_alpharsix_segment",
            "t_alpharsix_event", "t_eval_metric", "t_calendar_event", "t_ai_assessment");

    private static final List<String> PHASE4_TABLES = List.of(
            "t_ui_preference", "t_chart_drawing", "t_chart_note",
            "t_macro_factor_snapshot", "t_datasource_health_log", "t_alert_event");

    private final AlpharsixPortalContext ctx;
    private final ResilientMarketOpsService resilientOps;
    private final ObjectProvider<JdbcClient> jdbcClient;
    private final ObjectProvider<AlphaRsiService> alphaRsiService;
    private volatile UiPreferencesService uiPreferencesService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUiPreferencesService(UiPreferencesService uiPreferencesService) {
        this.uiPreferencesService = uiPreferencesService;
    }

    @Value("${server.address:127.0.0.1}")
    private String bindHost;

    @Operation(summary = "获取系统运行态总览")
    @GetMapping("/system/status")
    public Map<String, Object> status() {
        return ctx.buildSystemStatus(bindHost);
    }

    @Operation(summary = "预览 PostgreSQL 8 表 DDL（Caffeine 缓存）")
    @GetMapping("/system/schema")
    public Map<String, Object> sqlSchema() throws IOException {
        return resilientOps.readSqlSchemaCached();
    }

    @Operation(summary = "检索在线环形日志缓冲区")
    @GetMapping("/system/logs")
    public Map<String, Object> logs(
            @RequestParam(defaultValue = "ALL") String level,
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "200") int limit
    ) {
        return Map.of(
                "counts", InMemoryLogBufferAppender.levelCounts(),
                "logs", InMemoryLogBufferAppender.queryLogs(level, keyword, limit)
        );
    }

    @Operation(summary = "列出 YAML 配置文件历史快照")
    @GetMapping("/system/config-history")
    public Map<String, Object> configHistory(@RequestParam(defaultValue = "ALL") String configKey) {
        return Map.of(
                "managedConfigs", ctx.getConfigHistoryService() != null ? ctx.getConfigHistoryService().managedConfigFiles() : Map.of(),
                "snapshots", ctx.getConfigHistoryService() != null ? ctx.getConfigHistoryService().listHistory(configKey) : List.of()
        );
    }

    @Operation(summary = "对比历史快照与当前配置 Diff")
    @GetMapping("/system/config-history/diff")
    public Map<String, Object> configHistoryDiff(@RequestParam(defaultValue = "") String snapshotId) throws IOException {
        return ctx.getConfigHistoryService().diffWithCurrent(snapshotId);
    }

    @AuditLog(module = "SYSTEM", action = "ROLLBACK_CONFIG")
    @Operation(summary = "一键回滚 YAML 配置至指定历史快照")
    @PostMapping("/system/config-history/rollback")
    public Map<String, Object> rollbackConfig(@Valid @RequestBody ControlPlaneDtos.RollbackConfigRequest req) throws IOException {
        String snapshotId = req.snapshotId().trim();
        Map<String, Object> res = ctx.getConfigHistoryService().rollback(snapshotId);
        String configKey = String.valueOf(res.getOrDefault("configKey", ""));
        if (ctx.getNotificationConfigService() != null) {
            ctx.getNotificationConfigService().syncAfterConfigRollback(configKey);
        }
        if ("alpha_rsi_harness".equals(configKey)) {
            alphaRsiService.ifAvailable(AlphaRsiService::reloadHarnessConfigFromDisk);
        }
        if ("ui_preferences".equals(configKey) && uiPreferencesService != null) {
            uiPreferencesService.syncAfterConfigRollback();
        }
        ctx.invalidateLiveRefreshFingerprint();
        ctx.publishEvent("CONFIG_CHANGED", Map.of(
                "configKey", configKey,
                "rolledBack", true,
                "snapshotId", snapshotId
        ));
        return res;
    }

    @Operation(summary = "探活可选 PostgreSQL 16 连接与 8 张核心表行数")
    @PostMapping("/system/db-probe")
    public Map<String, Object> dbProbe(@RequestBody(required = false) ControlPlaneDtos.DbProbeRequest req) {
        JdbcClient configured = jdbcClient.getIfAvailable();
        if (configured != null && (req == null || req.dbUrl() == null || req.dbUrl().isBlank())) {
            return probeConfiguredDatabase(configured);
        }
        String dbUrl = req != null && req.dbUrl() != null && !req.dbUrl().isBlank()
                ? req.dbUrl().trim()
                : SecretMaskUtils.firstNonBlank(System.getenv("PG_URL"), System.getenv("DB_URL"), "jdbc:postgresql://postgres:5432/alpharsix_db");
        String dbUser = req != null && req.dbUser() != null && !req.dbUser().isBlank()
                ? req.dbUser().trim()
                : SecretMaskUtils.firstNonBlank(System.getenv("PG_USER"), System.getenv("POSTGRES_USER"), "quant");
        String dbPass = req != null && req.dbPassword() != null && !req.dbPassword().isBlank()
                ? req.dbPassword()
                : SecretMaskUtils.firstNonBlank(System.getenv("PG_PASSWORD"), System.getenv("POSTGRES_PASSWORD"), "quant123");

        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dbUrl", dbUrl.split("[?;]", 2)[0]);
        out.put("dbUser", dbUser);
        try {
            var options = new java.util.Properties();
            options.setProperty("user", dbUser);
            options.setProperty("password", dbPass);
            options.setProperty("connectTimeout", "3");
            options.setProperty("socketTimeout", "5");
            try (Connection conn = DriverManager.getConnection(dbUrl, options);
                 Statement st = conn.createStatement()) {
                List<Map<String, Object>> tableStats = new ArrayList<>();
                for (String tbl : allProbedTables()) {
                    try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tbl)) {
                        long cnt = rs.next() ? rs.getLong(1) : 0L;
                        tableStats.add(Map.of("table", tbl, "exists", true, "rowCount", cnt));
                    } catch (Exception missingTbl) {
                        tableStats.add(Map.of("table", tbl, "exists", false, "rowCount", 0L));
                    }
                }
                out.put("connected", true);
                out.put("latencyMs", System.currentTimeMillis() - t0);
                out.put("databaseProduct", conn.getMetaData().getDatabaseProductName() + " " + conn.getMetaData().getDatabaseProductVersion());
                out.put("tables", tableStats);
                out.put("message", "PostgreSQL 连接正常");
            }
        } catch (Exception err) {
            out.put("connected", false);
            out.put("latencyMs", System.currentTimeMillis() - t0);
            out.put("tables", allProbedTables().stream().map(t -> Map.<String, Object>of("table", t, "exists", false, "rowCount", 0L)).toList());
            out.put("message", "未连接 PostgreSQL（默认零外部数据库模式正常；如需启用请运行 docker compose --profile db up -d postgres）");
        }
        return out;
    }

    private static List<String> allProbedTables() {
        List<String> all = new ArrayList<>(CORE_TABLES.size() + PHASE4_TABLES.size());
        all.addAll(CORE_TABLES);
        all.addAll(PHASE4_TABLES);
        return all;
    }

    private Map<String, Object> probeConfiguredDatabase(JdbcClient jdbc) {
        long start = System.currentTimeMillis();
        try {
            String version = jdbc.sql("SELECT version()").query(String.class).single();
            List<Map<String, Object>> tables = new ArrayList<>();
            for (String table : allProbedTables()) {
                try {
                    long count = jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
                    tables.add(Map.of("table", table, "exists", true, "rowCount", count));
                } catch (org.springframework.dao.DataAccessException missing) {
                    tables.add(Map.of("table", table, "exists", false, "rowCount", 0L));
                }
            }
            return Map.of("connected", true, "databaseProduct", version, "tables", tables,
                    "latencyMs", System.currentTimeMillis() - start, "message", "PostgreSQL 连接正常");
        } catch (org.springframework.dao.DataAccessException ex) {
            return Map.of("connected", false, "tables", List.of(), "latencyMs",
                    System.currentTimeMillis() - start, "message", "配置的 PostgreSQL 探活失败");
        }
    }

    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();

    @GetMapping("/scheduler/status")
    public Object getSchedulerStatus() throws IOException {
        if (ctx.getLiveSyncScheduler() == null) {
            throw new BizException(ErrorCode.SCHEDULER_UNAVAILABLE, "Quartz 调度器尚未初始化");
        }
        return ctx.getLiveSyncScheduler().getStatus();
    }

    @PutMapping("/scheduler/config")
    @AuditLog(module = "SYSTEM", action = "putSchedulerConfig")
    public Object putSchedulerConfig(@RequestBody(required = false) String rawBody) throws IOException {
        if (ctx.getLiveSyncScheduler() == null) {
            throw new BizException(ErrorCode.SCHEDULER_UNAVAILABLE, "Quartz 调度器尚未初始化");
        }
        String body = rawBody;
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        Map<String, Object> raw = jsonMapper.readValue(body, new TypeReference<>() {});
        SchedulerConfig current = ctx.getLiveSyncScheduler().getConfig();
        SchedulerConfig nextCfg = new SchedulerConfig();
        nextCfg.setLiveMarketSync(current.getLiveMarketSync());
        nextCfg.setSessionBriefing(current.getSessionBriefing());

        if (raw.containsKey("liveMarketSync") || raw.containsKey("sessionBriefing")) {
            if (raw.containsKey("liveMarketSync")) {
                nextCfg.setLiveMarketSync(jsonMapper.convertValue(raw.get("liveMarketSync"), SchedulerConfig.LiveMarketSyncConfig.class));
            }
            if (raw.containsKey("sessionBriefing")) {
                nextCfg.setSessionBriefing(jsonMapper.convertValue(raw.get("sessionBriefing"), SchedulerConfig.SessionBriefingScheduleConfig.class));
            }
        } else {
            SchedulerConfig.LiveMarketSyncConfig syncCfg =
                    jsonMapper.convertValue(raw, SchedulerConfig.LiveMarketSyncConfig.class);
            nextCfg.setLiveMarketSync(syncCfg);
        }
        nextCfg.validateAndNormalize();
        if (ctx.getConfigHistoryService() != null) ctx.getConfigHistoryService().snapshotBeforeWrite("scheduler", "ui_save");
        SchedulerConfig.saveYamlAtomic(ctx.getSchedulerConfigPath(), nextCfg);
        ctx.getLiveSyncScheduler().applyConfig(nextCfg);
        if (ctx.getEventBus() != null) ctx.getEventBus().publish("CONFIG_CHANGED", Map.of("configKey", "scheduler"));
        return ctx.getLiveSyncScheduler().getStatus();
    }

    @PostMapping("/scheduler/trigger")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @AuditLog(module = "SYSTEM", action = "triggerScheduler")
    public Object triggerScheduler() throws IOException {
        if (ctx.getLiveSyncScheduler() == null) {
            throw new BizException(ErrorCode.SCHEDULER_UNAVAILABLE, "Quartz 调度器尚未初始化");
        }
        ctx.getLiveSyncScheduler().triggerNow();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("triggered", true);
        resp.put("scheduler", ctx.getLiveSyncScheduler().getSummary());
        return resp;
    }

    @PostMapping("/scheduler/pause")
    @AuditLog(module = "SYSTEM", action = "pauseScheduler")
    public Object pauseScheduler() throws IOException {
        if (ctx.getLiveSyncScheduler() == null) {
            throw new BizException(ErrorCode.SCHEDULER_UNAVAILABLE, "Quartz 调度器尚未初始化");
        }
        ctx.getLiveSyncScheduler().pause();
        return ctx.getLiveSyncScheduler().getStatus();
    }

    @PostMapping("/scheduler/resume")
    @AuditLog(module = "SYSTEM", action = "resumeScheduler")
    public Object resumeScheduler() throws IOException {
        if (ctx.getLiveSyncScheduler() == null) {
            throw new BizException(ErrorCode.SCHEDULER_UNAVAILABLE, "Quartz 调度器尚未初始化");
        }
        ctx.getLiveSyncScheduler().resume();
        return ctx.getLiveSyncScheduler().getStatus();
    }
}
