package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.admin.Mt5ArchiveAnalytics;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.exception.BizAssert;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.web.RawResponse;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Tag(name = "MT5 Backtest & Archive", description = "本机 MT5 Strategy Tester 调度、回测归档库、五态行情归因与 AI 参数/护盾诊断")
@RestController
@RequiredArgsConstructor
public class Mt5BacktestController {

    private final AlpharsixPortalContext ctx;

    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();

    @GetMapping("/api/mt5/backtest/overview")
    public Object getOverview() throws IOException {
        return ctx.getMt5BacktestService().getOverview();
    }

    @GetMapping("/api/mt5/backtest/config")
    public Object getConfig() throws IOException {
        return ctx.getMt5BacktestService().getConfig();
    }

    @PutMapping("/api/mt5/backtest/config")
    @AuditLog(module = "MT5BACKTEST", action = "putConfig")
    public Object putConfig(@RequestBody String rawBody) throws IOException {
        ctx.snapshotConfigBeforeWrite("mt5_backtest", "update_config");
        Mt5BacktestService.Mt5BacktestConfig cfg =
                jsonMapper.readValue(rawBody, Mt5BacktestService.Mt5BacktestConfig.class);
        return ctx.getMt5BacktestService().updateConfig(cfg);
    }

    @PostMapping("/api/mt5/backtest/set/parse")
    public Object postSetParse(@RequestBody(required = false) ControlPlaneDtos.Mt5SetParseRequest req) {
        String content = "";
        if (req != null && req.base64() != null && !req.base64().isBlank()) {
            String b64 = req.base64();
            int comma = b64.indexOf(',');
            String clean = (b64.startsWith("data:") && comma > 0) ? b64.substring(comma + 1) : b64;
            content = Mt5BacktestReportParser.decodeSmartText(java.util.Base64.getDecoder().decode(clean.trim()));
        } else if (req != null && req.content() != null) {
            content = req.content();
        }
        List<Mt5BacktestReportParser.SetParamItem> params = Mt5BacktestReportParser.parseSetContent(content);
        return Map.of("parameters", params, "count", params.size());
    }

    @GetMapping("/api/mt5/backtest/jobs")
    public Object getJobs() throws IOException {
        return Map.of("jobs", ctx.getMt5BacktestService().listJobs());
    }

    @PostMapping("/api/mt5/backtest/jobs")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "MT5BACKTEST", action = "postJobs")
    public Object postJobs(@RequestBody String rawBody) throws IOException {
        List<Mt5BacktestService.BacktestJob> created = ctx.getMt5BacktestService().submitJobs(JsonYamlUtils.readJsonMap(rawBody));
        return Map.of("ok", true, "count", created.size(), "jobs", created);
    }

    @PostMapping("/api/mt5/backtest/jobs/{jobId}/cancel")
    @AuditLog(module = "MT5BACKTEST", action = "postJobsCancel")
    public Object postJobsCancel(@PathVariable String jobId) throws IOException {
        return ctx.getMt5BacktestService().cancelJob(jobId);
    }

    @GetMapping("/api/mt5/backtest/archives")
    public Object getArchives(@RequestParam Map<String, String> q) throws IOException {
        return Map.of("archives", ctx.getMt5BacktestService().listArchives(q));
    }

    @PostMapping("/api/mt5/backtest/archives/import")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "MT5BACKTEST", action = "postArchivesImport")
    public Object postArchivesImport(@RequestBody String rawBody) throws IOException {
        return ctx.getMt5BacktestService().importManualArchive(JsonYamlUtils.readJsonMap(rawBody));
    }

    @Operation(summary = "只读回测情景模拟")
    @PostMapping("/api/mt5/backtest/jobs/{jobId}/what-if")
    public Mt5ArchiveAnalytics.WhatIfResult simulateWhatIf(@PathVariable String jobId,
            @RequestBody(required = false) Mt5ArchiveAnalytics.WhatIfFilter filter) throws IOException {
        BizAssert.notBlank(jobId, ErrorCode.BAD_REQUEST, "缺少回测任务 ID");
        return ctx.getMt5BacktestService().simulateWhatIf(jobId, filter);
    }

    @Operation(summary = "只读归档组合分析")
    @PostMapping("/api/mt5/backtest/portfolio-analysis")
    public Mt5ArchiveAnalytics.PortfolioResult analyzePortfolio(
            @RequestBody ControlPlaneDtos.CompareArchivesRequest request) throws IOException {
        BizAssert.notNull(request, ErrorCode.BAD_REQUEST, "缺少回测存档");
        return ctx.getMt5BacktestService().analyzePortfolio(request.archiveIds());
    }

    @Operation(summary = "多版本回测存档 A/B 对比")
    @PostMapping("/api/mt5/backtest/compare")
    @AuditLog(module = "MT5BACKTEST", action = "postCompare")
    public Object postCompare(@RequestBody ControlPlaneDtos.CompareArchivesRequest req) throws IOException {
        List<String> ids = req != null && req.archiveIds() != null ? req.archiveIds() : List.of();
        return ctx.getMt5BacktestService().compareArchives(ids);
    }

    @Operation(summary = "对多版本回测存档执行 AI 对比评审")
    @PostMapping("/api/mt5/backtest/compare/ai-review")
    @AuditLog(module = "MT5BACKTEST", action = "postCompareAiReview")
    public Object postCompareAiReview(@RequestBody ControlPlaneDtos.CompareArchivesRequest req) throws IOException {
        List<String> ids = req != null && req.archiveIds() != null ? req.archiveIds() : List.of();
        String modelId = req != null && req.modelId() != null ? req.modelId() : "";
        return ctx.getMt5BacktestService().runAiCompare(ids, modelId, ctx.loadAiConfigSafe());
    }

    @PostMapping("/api/mt5/backtest/agent/heartbeat")
    @RawResponse
    public Object postAgentHeartbeat(@RequestBody String rawBody) throws IOException {
        return ctx.getMt5BacktestService().registerOrHeartbeatAgent(JsonYamlUtils.readJsonMap(rawBody));
    }

    @PostMapping("/api/mt5/backtest/agent/poll")
    @RawResponse
    public Object postAgentPoll(@RequestBody(required = false) ControlPlaneDtos.Mt5AgentPollRequest req) throws IOException {
        String agentId = (req != null && req.agentId() != null && !req.agentId().isBlank())
                ? req.agentId() : "win-agent-default";
        return ctx.getMt5BacktestService().pollNextJobForAgent(agentId);
    }

    @PostMapping("/api/mt5/backtest/agent/jobs/{jobId}/progress")
    @RawResponse
    public Object postAgentJobsProgress(@PathVariable String jobId, @RequestBody String rawBody) throws IOException {
        return ctx.getMt5BacktestService().updateJobProgress(jobId, JsonYamlUtils.readJsonMap(rawBody));
    }

    @PostMapping("/api/mt5/backtest/agent/jobs/{jobId}/report")
    @RawResponse
    public Object postAgentJobsReport(@PathVariable String jobId, @RequestBody String rawBody) throws IOException {
        return ctx.getMt5BacktestService().completeJobFromAgent(jobId, JsonYamlUtils.readJsonMap(rawBody));
    }

    @PostMapping("/api/mt5/backtest/agent/jobs/{jobId}/curve")
    @RawResponse
    public Object postAgentJobCurve(@PathVariable String jobId, @RequestBody String rawBody) throws IOException {
        return ctx.getMt5BacktestService().appendJobCurve(jobId, JsonYamlUtils.readJsonMap(rawBody));
    }

    @GetMapping("/api/mt5/backtest/jobs/{jobId}/curve")
    public Object getJobCurve(@PathVariable String jobId, @RequestParam(defaultValue = "0") long after,
                              @RequestParam(defaultValue = "5000") int limit) throws IOException {
        return ctx.getMt5BacktestService().jobCurve(jobId, after, limit);
    }

    @GetMapping("/api/mt5/backtest/jobs/{jobId}/files")
    public Object getJobFiles(@PathVariable String jobId) throws IOException {
        return Map.of("files", ctx.getMt5BacktestService().listJobOriginals(jobId));
    }

    @GetMapping("/api/mt5/backtest/jobs/{jobId}/files/{fileId}")
    public ResponseEntity<FileSystemResource> downloadJobFile(@PathVariable String jobId, @PathVariable String fileId)
            throws IOException {
        var download = ctx.getMt5BacktestService().jobOriginal(jobId, fileId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(download.size())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(download.filename(), StandardCharsets.UTF_8).build().toString())
                .body(new FileSystemResource(download.path()));
    }

    @PostMapping("/api/mt5/backtest/archives/auto-ingest")
    @RawResponse
    public Object postArchivesAutoIngest(@RequestBody String rawBody) throws IOException {
        return ctx.getMt5BacktestService().autoIngestReport(JsonYamlUtils.readJsonMap(rawBody));
    }

    @GetMapping("/api/mt5/backtest/archives/{archiveId}")
    public Object getArchive(@PathVariable String archiveId) throws IOException {
        return ctx.getMt5BacktestService().getArchiveDetail(archiveId);
    }

    @PutMapping("/api/mt5/backtest/archives/{archiveId}")
    @AuditLog(module = "MT5BACKTEST", action = "putArchive")
    public Object putArchive(@PathVariable String archiveId, @RequestBody String rawBody) throws IOException {
        return ctx.getMt5BacktestService().updateArchiveMetadata(archiveId, JsonYamlUtils.readJsonMap(rawBody));
    }

    @DeleteMapping("/api/mt5/backtest/archives/{archiveId}")
    @AuditLog(module = "MT5BACKTEST", action = "deleteArchive")
    public Object deleteArchive(@PathVariable String archiveId, @RequestParam Map<String, String> q) throws IOException {
        boolean force = "true".equalsIgnoreCase(q.get("force"));
        return ctx.getMt5BacktestService().deleteArchive(archiveId, force);
    }

    @GetMapping("/api/mt5/backtest/archives/{archiveId}/trades")
    public Object getArchiveTrades(@PathVariable String archiveId, @RequestParam Map<String, String> q) throws IOException {
        int page = Integer.parseInt(q.getOrDefault("page", "1"));
        int pageSize = Integer.parseInt(q.getOrDefault("pageSize", "50"));
        return ctx.getMt5BacktestService().getArchiveTrades(archiveId, page, pageSize, q.get("side"), q.get("outcome"));
    }

    @PostMapping("/api/mt5/backtest/archives/{archiveId}/promote")
    @AuditLog(module = "MT5BACKTEST", action = "postArchivePromote")
    public Object postArchivePromote(@PathVariable String archiveId, @RequestBody(required = false) String rawBody) throws IOException {
        return ctx.getMt5BacktestService().promoteToManualArchive(archiveId, JsonYamlUtils.readJsonMap(rawBody));
    }

    @GetMapping("/api/mt5/backtest/archives/{archiveId}/export")
    public ResponseEntity<ByteArrayResource> getArchiveExport(@PathVariable String archiveId,
            @RequestParam(defaultValue = "") String jobId) throws IOException {
        byte[] zip = ctx.getMt5BacktestService().exportArchiveZip(archiveId, jobId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/zip"))
                .contentLength(zip.length)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("mt5_archive_" + archiveId + ".zip").build().toString())
                .body(new ByteArrayResource(zip));
    }

    @Operation(summary = "执行单个回测存档的 AI 深度诊断")
    @PostMapping("/api/mt5/backtest/archives/{archiveId}/ai-review")
    @AuditLog(module = "MT5BACKTEST", action = "postArchiveAiReview")
    public Object postArchiveAiReview(
            @PathVariable String archiveId,
            @RequestBody(required = false) ControlPlaneDtos.AiReviewRequest req
    ) throws IOException {
        String focus = req != null && req.customFocus() != null ? req.customFocus() : "";
        String modelId = req != null && req.modelId() != null ? req.modelId() : "";
        boolean force = req != null && Boolean.TRUE.equals(req.forceRefresh());
        return ctx.getMt5BacktestService().runAiReview(archiveId, focus, modelId, force, ctx.loadAiConfigSafe());
    }

    @Operation(summary = "一键回填 AI 推荐的 EA 参数并导出 .set")
    @PostMapping("/api/mt5/backtest/archives/{archiveId}/apply-ai-params")
    @AuditLog(module = "MT5BACKTEST", action = "postArchiveApplyAiParams")
    public Object postArchiveApplyAiParams(
            @PathVariable String archiveId,
            @RequestBody(required = false) ControlPlaneDtos.ApplyAiParamsRequest req
    ) throws IOException {
        List<String> selected = req != null && req.paramNames() != null ? req.paramNames() : List.of();
        return ctx.getMt5BacktestService().applyAiParamSuggestions(archiveId, selected);
    }

    @Operation(summary = "将 AI 推荐的行情护盾策略同步至实盘策略")
    @PostMapping("/api/mt5/backtest/archives/{archiveId}/sync-alpharsix-shield")
    @AuditLog(module = "MT5BACKTEST", action = "postArchiveSyncAlpharsixShield")
    public Object postArchiveSyncAlpharsixShield(
            @PathVariable String archiveId,
            @Valid @RequestBody ControlPlaneDtos.SyncAlpharsixShieldRequest req
    ) throws IOException {
        BizAssert.notNull(ctx.getMt5ControlService(), ErrorCode.MT5_SERVICE_UNAVAILABLE, "MT5 strategy control service unavailable");
        String strategyId = req.strategyId().trim();
        Mt5StrategyControlService.StrategyConfig existing = ctx.getMt5ControlService().getConfigSnapshot().getStrategies().stream()
                .filter(s -> strategyId.equalsIgnoreCase(s.getStrategyId()))
                .findFirst()
                .orElseThrow(() -> new BizException(ErrorCode.BAD_REQUEST, "未找到实盘策略: " + strategyId));
        ctx.snapshotConfigBeforeWrite("mt5_strategies", "sync_ai_alpharsix_shield");
        Mt5StrategyControlService.StrategyConfig updated = jsonMapper.convertValue(existing, Mt5StrategyControlService.StrategyConfig.class);
        if (req.recommendedTimeframe() != null && !req.recommendedTimeframe().isBlank()) {
            updated.setAlpharsixTimeframe(req.recommendedTimeframe().trim().toUpperCase(Locale.ROOT));
        }
        if (req.recommendedAllowedAlpharsixs() != null && !req.recommendedAllowedAlpharsixs().isEmpty()) {
            updated.setAllowedAlpharsixs(req.recommendedAllowedAlpharsixs());
        }
        if (req.enableHaltAutoPause() != null) {
            updated.setHaltAutoPause(req.enableHaltAutoPause());
        }
        if (req.recommendedDailyLossUsd() != null && req.recommendedDailyLossUsd() > 0) {
            updated.setDailyLossLimitUsd(req.recommendedDailyLossUsd());
        }
        if (Boolean.TRUE.equals(req.switchToAutoAlpharsix())) {
            updated.setDesiredMode(Mt5StrategyControlService.MODE_AUTO_ALPHARSIX);
        }
        return ctx.getMt5ControlService().upsertStrategy(strategyId, updated);
    }

}
