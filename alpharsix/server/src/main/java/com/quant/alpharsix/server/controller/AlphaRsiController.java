package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.web.ApiAuthFilter;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import com.quant.alpharsix.server.service.AlphaRsiService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Tag(name = "Alpha-Rsi Self-Evolution", description = "α-Rsi 特征快照归因实验室、受控进化战役与 Harness 门禁配置")
@RestController
@RequestMapping("/api/mt5/alpha-rsi")
@RequiredArgsConstructor
public class AlphaRsiController {

    private final AlphaRsiService service;
    private final SseEventGateway sseGateway;

    @GetMapping("/health")
    public AlphaRsiDtos.AlphaRsiHealth health(HttpServletRequest request) {
        return service.getHealth(resolveRole(request));
    }

    private static String resolveRole(HttpServletRequest request) {
        if (request != null && Boolean.TRUE.equals(request.getAttribute(ApiAuthFilter.DASHBOARD_VIEWER_ATTRIBUTE))) {
            return "VIEWER";
        }
        return "ADMIN";
    }

    private static String resolveActor(HttpServletRequest request) {
        if (request != null && request.getUserPrincipal() != null && !request.getUserPrincipal().getName().isBlank()) {
            return request.getUserPrincipal().getName();
        }
        return "VIEWER".equals(resolveRole(request)) ? "viewer" : "admin";
    }

    @PostMapping("/snapshots/import")
    @AuditLog(module = "ALPHA_RSI", action = "importSnapshots")
    public AlphaRsiDtos.ImportSnapshotsResult importSnapshots(
            @RequestBody AlphaRsiDtos.ImportSnapshotsRequest req) {
        return service.importSnapshots(req);
    }

    @PostMapping("/snapshots/import-sample")
    @AuditLog(module = "ALPHA_RSI", action = "importSyntheticFixture")
    public AlphaRsiDtos.ImportSnapshotsResult importSample() {
        return service.importSyntheticFixture();
    }

    @PostMapping("/snapshots/import-from-mt5-archive")
    @AuditLog(module = "ALPHA_RSI", action = "importFromMt5Archive")
    public AlphaRsiDtos.ImportSnapshotsResult importFromMt5Archive(
            @RequestBody AlphaRsiDtos.ImportFromMt5ArchiveRequest req) {
        return service.importFromMt5Archive(req);
    }

    @PostMapping("/snapshots/backfill-shadow")
    @AuditLog(module = "ALPHA_RSI", action = "backfillShadowOutcomes")
    public AlphaRsiDtos.BackfillShadowResult backfillShadow(
            @RequestBody AlphaRsiDtos.BackfillShadowRequest req) {
        return service.backfillShadowOutcomes(req);
    }

    @GetMapping("/attribution/summary")
    public AlphaRsiDtos.AttributionSummary summary(
            @RequestParam(required = false) String symbol,
            @RequestParam(required = false) String runMode,
            @RequestParam(required = false) Long magicNumber,
            @RequestParam(required = false) String signalAction,
            @RequestParam(required = false) Long fromUtcMs,
            @RequestParam(required = false) Long toUtcMs) {
        return service.getSummary(symbol, runMode, magicNumber, signalAction, fromUtcMs, toUtcMs);
    }

    @PostMapping("/attribution/heatmap")
    public AlphaRsiDtos.HeatmapResponse heatmap(@RequestBody AlphaRsiDtos.HeatmapRequest req) {
        return service.computeHeatmap(req);
    }

    @PostMapping("/attribution/exit-diagnostics")
    public AlphaRsiDtos.ExitDiagnosticsResponse exitDiagnostics(
            @RequestBody(required = false) AlphaRsiDtos.ExitDiagnosticsRequest req) {
        return service.computeExitDiagnostics(req != null
                ? req
                : new AlphaRsiDtos.ExitDiagnosticsRequest(null, null, null, null, null));
    }

    @PostMapping("/attribution/reconcile")
    public AlphaRsiDtos.ReconcileResponse reconcile(
            @RequestBody(required = false) AlphaRsiDtos.ReconcileRequest req) {
        return service.reconcileLiveVsBacktest(req != null
                ? req
                : new AlphaRsiDtos.ReconcileRequest(null, null, null, null, null, null, 5));
    }

    @PostMapping("/attribution/ai-diagnose")
    @AuditLog(module = "ALPHA_RSI", action = "aiDiagnose")
    public AlphaRsiDtos.DiagnosisRecord aiDiagnose(
            @RequestBody AlphaRsiDtos.AiDiagnoseRequest req,
            HttpServletRequest request) {
        return service.runAiDiagnosis(req, resolveActor(request));
    }

    @GetMapping("/diagnoses")
    public List<AlphaRsiDtos.DiagnosisRecord> diagnoses(
            @RequestParam(required = false) String symbol,
            @RequestParam(defaultValue = "20") int limit) {
        return service.listDiagnoses(symbol, limit);
    }

    @GetMapping("/profiles")
    public List<AlphaRsiDtos.EaProfileRecord> listProfiles() {
        return service.listProfiles();
    }

    @PostMapping("/profiles")
    @AuditLog(module = "ALPHA_RSI", action = "saveProfile")
    public AlphaRsiDtos.EaProfileRecord saveProfile(@RequestBody AlphaRsiDtos.EaProfileRequest req) {
        return service.saveProfile(req);
    }

    @GetMapping("/harness-config")
    public AlphaRsiDtos.HarnessConfig getHarnessConfig() {
        return service.getHarnessConfig();
    }

    @PutMapping("/harness-config")
    @AuditLog(module = "ALPHA_RSI", action = "updateHarnessConfig")
    public AlphaRsiDtos.HarnessConfig updateHarnessConfig(@RequestBody AlphaRsiDtos.HarnessConfig cfg) {
        return service.updateHarnessConfig(cfg);
    }

    @GetMapping("/campaigns")
    public List<AlphaRsiDtos.CampaignRecord> listCampaigns() {
        return service.listCampaigns();
    }

    @PostMapping("/campaigns")
    @AuditLog(module = "ALPHA_RSI", action = "createCampaign")
    public AlphaRsiDtos.CampaignRecord createCampaign(
            @RequestBody AlphaRsiDtos.CreateCampaignRequest req,
            HttpServletRequest request) {
        return service.createCampaign(req, resolveActor(request));
    }

    @GetMapping("/campaigns/{campaignId}/trials")
    public List<AlphaRsiDtos.TrialRecord> listTrials(@PathVariable String campaignId) {
        return service.listTrials(campaignId);
    }

    @GetMapping("/campaigns/{campaignId}/memories")
    public List<AlphaRsiDtos.EvolutionMemoryRecord> listMemories(
            @PathVariable String campaignId,
            @RequestParam(defaultValue = "30") int limit) {
        return service.listMemories(campaignId, limit);
    }

    @PostMapping("/campaigns/{campaignId}/step")
    @AuditLog(module = "ALPHA_RSI", action = "stepCampaign")
    public AlphaRsiDtos.TrialRecord stepCampaign(
            @PathVariable String campaignId,
            @RequestBody AlphaRsiDtos.StepCampaignRequest req,
            HttpServletRequest request) {
        return service.stepCampaign(campaignId, req, resolveActor(request));
    }

    @PostMapping("/campaigns/{campaignId}/start")
    @AuditLog(module = "ALPHA_RSI", action = "startCampaign")
    public AlphaRsiDtos.CampaignControlResponse startCampaign(
            @PathVariable String campaignId,
            HttpServletRequest request) {
        var res = service.startCampaign(campaignId, resolveActor(request));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("campaignId", res.campaignId());
        payload.put("status", res.status());
        payload.put("message", res.message());
        payload.put("updatedAtUtcMs", res.updatedAtUtcMs());
        sseGateway.broadcast(new SseEventGateway.PortalEvent("ALPHA_RSI_CAMPAIGN_STATE", payload));
        return res;
    }

    @PostMapping("/campaigns/{campaignId}/stop")
    @AuditLog(module = "ALPHA_RSI", action = "stopCampaign")
    public AlphaRsiDtos.CampaignControlResponse stopCampaign(
            @PathVariable String campaignId,
            HttpServletRequest request) {
        var res = service.stopCampaign(campaignId, resolveActor(request));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("campaignId", res.campaignId());
        payload.put("status", res.status());
        payload.put("message", res.message());
        payload.put("updatedAtUtcMs", res.updatedAtUtcMs());
        sseGateway.broadcast(new SseEventGateway.PortalEvent("ALPHA_RSI_CAMPAIGN_STATE", payload));
        return res;
    }

    @GetMapping(value = "/campaigns/{campaignId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamCampaign(@PathVariable String campaignId) throws IOException {
        return sseGateway.registerClient(event -> {
            if (event == null || event.type() == null || !event.type().startsWith("ALPHA_RSI_")) {
                return false;
            }
            Map<String, Object> payload = event.payload();
            Object targetId = payload != null ? payload.get("campaignId") : null;
            return targetId != null && campaignId.equals(String.valueOf(targetId));
        });
    }

    @PostMapping("/campaigns/{campaignId}/receipt")
    @AuditLog(module = "ALPHA_RSI", action = "ingestTesterReceipt")
    public AlphaRsiDtos.TesterReceiptResponse ingestTesterReceipt(
            @PathVariable String campaignId,
            @RequestBody AlphaRsiDtos.TesterReceiptRequest req) {
        var res = service.ingestTesterReceiptAndAdvance(campaignId, req, "mt5-tester-agent");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("campaignId", campaignId);
        payload.put("trialId", res.trial().trialId());
        payload.put("generation", res.trial().generation());
        payload.put("finalVerdict", res.trial().finalVerdict());
        payload.put("fitnessScore", res.trial().fitnessScore());
        payload.put("campaignStatus", res.campaignStatus());
        payload.put("autoAdvancedNextGen", res.autoAdvancedNextGen());
        sseGateway.broadcast(new SseEventGateway.PortalEvent("ALPHA_RSI_TRIAL_EVALUATED", payload));
        return res;
    }

    @PostMapping("/verification/monte-carlo")
    public AlphaRsiDtos.MonteCarloResponse monteCarlo(@RequestBody AlphaRsiDtos.MonteCarloRequest req) {
        return service.runMonteCarlo(req);
    }

    @GetMapping("/holdout-slots")
    public List<AlphaRsiDtos.HoldoutSlotRecord> listHoldoutSlots(
            @RequestParam(required = false) String symbol) {
        return service.listHoldoutSlots(symbol);
    }

    @PostMapping("/holdout-slots")
    @AuditLog(module = "ALPHA_RSI", action = "registerHoldoutSlot")
    public AlphaRsiDtos.HoldoutSlotRecord registerHoldoutSlot(
            @RequestBody AlphaRsiDtos.CreateHoldoutSlotRequest req) {
        return service.registerHoldoutSlot(req);
    }

    @PostMapping("/holdout-slots/{slotId}/consume")
    @AuditLog(module = "ALPHA_RSI", action = "consumeHoldoutSlot")
    public AlphaRsiDtos.HoldoutSlotRecord consumeHoldoutSlot(
            @PathVariable String slotId,
            @RequestBody AlphaRsiDtos.ConsumeHoldoutSlotRequest req) {
        return service.consumeHoldoutSlot(slotId, req != null ? req.promotionId() : null);
    }

    @GetMapping("/drift-snapshots")
    public List<AlphaRsiDtos.DriftSnapshotRecord> listDriftSnapshots(
            @RequestParam(required = false) String promotionId,
            @RequestParam(defaultValue = "30") int limit) {
        return service.listDriftSnapshots(promotionId, limit);
    }

    @PostMapping("/drift-snapshots/evaluate")
    @AuditLog(module = "ALPHA_RSI", action = "evaluateDriftRadar")
    public AlphaRsiDtos.DriftSnapshotRecord evaluateDrift(
            @RequestBody AlphaRsiDtos.EvaluateDriftRequest req) {
        return service.evaluateAndSaveDrift(req);
    }

    @GetMapping("/candidates")
    public List<AlphaRsiDtos.CandidatePromotionRecord> listCandidates() {
        return service.listCandidates();
    }

    @PostMapping("/candidates/{promotionId}/transition")
    @AuditLog(module = "ALPHA_RSI", action = "transitionCandidate")
    public AlphaRsiDtos.CandidatePromotionRecord transitionCandidate(
            @PathVariable String promotionId,
            @RequestBody AlphaRsiDtos.TransitionCandidateRequest req,
            HttpServletRequest request) {
        return service.transitionCandidate(promotionId, req, resolveActor(request));
    }

    @GetMapping("/candidates/{promotionId}/export-manifest")
    @AuditLog(module = "ALPHA_RSI", action = "exportBundleManifest")
    public AlphaRsiDtos.ExportBundleManifest exportBundleManifest(
            @PathVariable String promotionId,
            HttpServletRequest request) {
        return service.buildExportBundleManifest(promotionId, resolveActor(request));
    }
}
