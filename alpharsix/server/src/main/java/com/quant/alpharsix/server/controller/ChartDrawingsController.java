package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.service.ChartDrawingsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/**
 * Durable chart drawing persistence endpoints scoped by (symbol, timeframe).
 */
@Tag(name = "Chart Drawings", description = "K 线趋势线与斐波那契绘图持久化")
@RestController
@RequestMapping("/api/chart/drawings")
@RequiredArgsConstructor
public class ChartDrawingsController {

    private final ChartDrawingsService drawingsService;

    @Operation(summary = "查询指定品种与周期的 K 线绘图")
    @GetMapping
    public Map<String, Object> getDrawings(
            @RequestParam String symbol,
            @RequestParam String timeframe
    ) throws IOException {
        return drawingsService.getDrawings(symbol, timeframe);
    }

    @AuditLog(module = "CHART_DRAWINGS", action = "SAVE_DRAWINGS")
    @Operation(summary = "保存指定品种与周期的 K 线绘图")
    @PutMapping
    public Map<String, Object> saveDrawings(@RequestBody(required = false) Object body) throws IOException {
        return drawingsService.saveDrawings(body);
    }
}
