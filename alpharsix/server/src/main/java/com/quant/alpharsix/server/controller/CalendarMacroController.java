package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.admin.SessionBriefingService;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import com.quant.alpharsix.server.service.MarketDataPersistenceService;
import com.quant.alpharsix.server.service.ResilientMarketOpsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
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
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Tag(name = "Calendar, Macro & Briefings", description = "财经日历事件、跨资产宏观避险风向与三盘 AI 前瞻简报")
@RestController
@RequiredArgsConstructor
public class CalendarMacroController {

    private final AlpharsixPortalContext ctx;
    private final MacroFactorService macroFactorService;
    private final SessionBriefingService sessionBriefingService;
    private final ResilientMarketOpsService resilientOps;
    private final MarketDataPersistenceService marketDataPersistence;
    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();

    @Operation(summary = "查询财经日历事件（Caffeine 缓存 + 多维过滤）")
    @GetMapping("/api/calendar/events")
    public Map<String, Object> getCalendarEvents(
            @RequestParam(defaultValue = "") String symbol,
            @RequestParam(defaultValue = "") String importance,
            @RequestParam(defaultValue = "") String category,
            @RequestParam(defaultValue = "false") boolean goldOnly
    ) throws IOException {
        AlpharsixEngineConfig engCfg = ctx.loadEngineConfigSafe();
        EconomicCalendarService svc = ctx.createCalendarService();
        List<EconomicCalendarService.CalendarItem> all = resilientOps.listCalendarEventsCached();

        String symbolFilter = symbol.trim().toUpperCase(Locale.ROOT);
        String impFilter = importance.trim().toUpperCase(Locale.ROOT);
        String catFilter = category.trim().toUpperCase(Locale.ROOT);

        List<EconomicCalendarService.CalendarItem> filtered = all.stream()
                .filter(e -> !goldOnly || e.affectedSymbols().contains("XAUUSD"))
                .filter(e -> symbolFilter.isEmpty() || "ALL".equals(symbolFilter) || e.affectedSymbols().contains(symbolFilter))
                .filter(e -> impFilter.isEmpty() || "ALL".equals(impFilter) || e.importance().equalsIgnoreCase(impFilter))
                .filter(e -> catFilter.isEmpty() || "ALL".equals(catFilter) || e.category().equalsIgnoreCase(catFilter))
                .toList();

        long now = System.currentTimeMillis();
        long upcomingHighGold = all.stream()
                .filter(e -> e.affectedSymbols().contains("XAUUSD"))
                .filter(e -> "HIGH".equalsIgnoreCase(e.importance()))
                .filter(e -> e.eventUtcMs() >= now - 3600_000L && e.eventUtcMs() <= now + 7L * 86_400_000L)
                .count();
        long imminent24hGold = all.stream()
                .filter(e -> e.affectedSymbols().contains("XAUUSD"))
                .filter(e -> "HIGH".equalsIgnoreCase(e.importance()))
                .filter(e -> e.eventUtcMs() >= now - 1800_000L && e.eventUtcMs() <= now + 86_400_000L)
                .count();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("csvPath", svc.calendarCsvPath().toString());
        resp.put("blackoutBeforeSec", engCfg.getNewsBlackoutBeforeSec());
        resp.put("blackoutAfterSec", engCfg.getNewsBlackoutAfterSec());
        resp.put("totalCount", filtered.size());
        resp.put("allCount", all.size());
        resp.put("upcomingHighGoldCount", upcomingHighGold);
        resp.put("imminent24hGoldCount", imminent24hGold);
        resp.put("events", filtered);
        return resp;
    }

    @Operation(summary = "新增财经日历事件")
    @PostMapping("/api/calendar/events")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "CALENDARMACRO", action = "createCalendarEvent")
    public Map<String, Object> createCalendarEvent(@RequestBody Map<String, Object> body) throws IOException {
        EconomicCalendarService.CalendarUpsertRequest req =
                jsonMapper.convertValue(body, EconomicCalendarService.CalendarUpsertRequest.class);
        EconomicCalendarService svc = ctx.createCalendarService();
        EconomicCalendarService.CalendarItem saved = svc.upsertEvent(req, ctx.loadRegistrySafe());
        resilientOps.evictCalendarCache();
        marketDataPersistence.persistCalendarEvents(List.of(saved));
        return Map.of("saved", true, "event", saved);
    }

    @Operation(summary = "更新指定财经日历事件")
    @PutMapping("/api/calendar/events/{eventId}")
    @AuditLog(module = "CALENDARMACRO", action = "updateCalendarEvent")
    public Map<String, Object> updateCalendarEvent(@PathVariable String eventId, @RequestBody Map<String, Object> body) throws IOException {
        String safeId = SafePathUtils.sanitizeSegment(eventId);
        EconomicCalendarService.CalendarUpsertRequest raw =
                jsonMapper.convertValue(body, EconomicCalendarService.CalendarUpsertRequest.class);
        EconomicCalendarService.CalendarUpsertRequest merged = new EconomicCalendarService.CalendarUpsertRequest(
                safeId,
                raw.eventUtcMs(),
                raw.eventUtcIso(),
                raw.currency(),
                raw.country(),
                raw.importance(),
                raw.eventName(),
                raw.actual(),
                raw.forecast(),
                raw.previous(),
                raw.category(),
                raw.goldImpactMode(),
                raw.source(),
                raw.notes()
        );
        EconomicCalendarService svc = ctx.createCalendarService();
        EconomicCalendarService.CalendarItem saved = svc.upsertEvent(merged, ctx.loadRegistrySafe());
        resilientOps.evictCalendarCache();
        marketDataPersistence.persistCalendarEvents(List.of(saved));
        return Map.of("saved", true, "event", saved);
    }

    @Operation(summary = "删除指定财经日历事件")
    @DeleteMapping("/api/calendar/events/{eventId}")
    @AuditLog(module = "CALENDARMACRO", action = "deleteCalendarEvent")
    public Map<String, Object> deleteCalendarEvent(@PathVariable String eventId) throws IOException {
        String safeId = SafePathUtils.sanitizeSegment(eventId);
        EconomicCalendarService svc = ctx.createCalendarService();
        boolean deleted = svc.deleteEvent(safeId, ctx.loadRegistrySafe());
        if (!deleted) {
            throw new IllegalArgumentException("Calendar event not found: " + safeId);
        }
        resilientOps.evictCalendarCache();
        marketDataPersistence.deleteCalendarEvent(safeId);
        return Map.of("deleted", true, "eventId", safeId);
    }

    @Operation(summary = "同步外部财经日历（Resilience4j 熔断重试 + 自动故障切换）")
    @PostMapping("/api/calendar/sync")
    @AuditLog(module = "CALENDARMACRO", action = "syncCalendar")
    public Map<String, Object> syncCalendar(@RequestBody(required = false) ControlPlaneDtos.SyncCalendarRequest req) throws IOException {
        Boolean fallback = req != null ? req.fallbackToSeed() : null;
        Map<String, Object> res = resilientOps.syncCalendarWithFailover(fallback);
        if (marketDataPersistence.isAvailable()) {
            EconomicCalendarService svc = ctx.createCalendarService();
            marketDataPersistence.persistCalendarEvents(svc.listEvents(ctx.loadRegistrySafe(), false));
        }
        return res;
    }

    @Operation(summary = "生成标准宏观日历种子数据")
    @PostMapping("/api/calendar/seed-macro")
    @AuditLog(module = "CALENDARMACRO", action = "seedMacroCalendar")
    public Map<String, Object> seedMacroCalendar() throws IOException {
        EconomicCalendarService svc = ctx.createCalendarService();
        Map<String, Object> report = svc.seedStandardMacroSchedule(ctx.loadRegistrySafe(), Instant.now());
        resilientOps.evictCalendarCache();
        if (marketDataPersistence.isAvailable()) {
            marketDataPersistence.persistCalendarEvents(svc.listEvents(ctx.loadRegistrySafe(), false));
        }
        return report;
    }

    @Operation(summary = "查询重大财经事件与当前指标联动前瞻")
    @GetMapping("/api/calendar/outlook")
    public Map<String, Object> calendarOutlook(
            @RequestParam(defaultValue = "XAUUSD") String symbol,
            @RequestParam(defaultValue = "") String eventId
    ) throws IOException {
        EconomicCalendarService svc = ctx.createCalendarService();
        return svc.buildIndicatorLinkageOutlook(
                symbol,
                eventId,
                DashboardGeneration.active(ctx.getOutputDir()),
                ctx.loadRegistrySafe(),
                System.currentTimeMillis(), macroFactorService
        );
    }

    @Operation(summary = "获取跨资产宏观避险风向（Caffeine 缓存 + Resilience4j 保护）")
    @GetMapping("/api/macro/context")
    public Map<String, Object> getMacroContext() {
        return resilientOps.getMacroContextCached();
    }

    @Operation(summary = "强制刷新跨资产宏观避险风向（Resilience4j 熔断重试）")
    @PostMapping("/api/macro/refresh")
    @AuditLog(module = "CALENDARMACRO", action = "refreshMacroContext")
    public Map<String, Object> refreshMacroContext() {
        Map<String, Object> snapshot = resilientOps.refreshMacroContext();
        marketDataPersistence.recordMacroSnapshot(snapshot);
        return snapshot;
    }

    @Operation(summary = "查询亚/欧/美三盘 AI 前瞻简报列表")
    @GetMapping("/api/briefings")
    public Map<String, Object> listBriefings() {
        return Map.of(
                "currentSession", SessionBriefingService.inferCurrentSessionCode(Instant.now()),
                "briefings", sessionBriefingService.listBriefings()
        );
    }

    @Operation(summary = "生成或刷新三盘 AI 前瞻作战计划")
    @PostMapping("/api/briefings/generate")
    @AuditLog(module = "CALENDARMACRO", action = "generateSessionBriefing")
    public Map<String, Object> generateSessionBriefing(@RequestBody(required = false) ControlPlaneDtos.SessionBriefingRequest req) throws IOException {
        String session = req != null && req.session() != null && !req.session().isBlank() ? req.session() : "AUTO";
        String symbol = req != null && req.symbol() != null && !req.symbol().isBlank() ? req.symbol() : "XAUUSD";
        boolean force = req != null && Boolean.TRUE.equals(req.force());
        boolean pushWebhook = req != null && Boolean.TRUE.equals(req.pushWebhook());
        return ctx.generateTrackedBriefing(session, symbol, force, pushWebhook);
    }
}
