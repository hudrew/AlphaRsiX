package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.backtest.admin.ChartNotesService;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.service.DurableChartNotesService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/**
 * Chart annotation pin CRUD endpoints.
 */
@Tag(name = "Chart Notes", description = "K 线复盘图钉标注")
@RestController
@RequestMapping("/api/chart/notes")
@RequiredArgsConstructor
public class ChartNotesController {

    private final DurableChartNotesService chartNotesService;

    @Operation(summary = "查询 K 线图钉标注")
    @GetMapping
    public Map<String, Object> listNotes(
            @RequestParam(required = false) String symbol,
            @RequestParam(required = false) String timeframe
    ) {
        return Map.of(
                "notes", chartNotesService.listNotes(symbol, timeframe),
                "storageBackend", chartNotesService.storageBackend()
        );
    }

    @AuditLog(module = "CHART_NOTES", action = "ADD_NOTE")
    @Operation(summary = "新增 K 线图钉标注")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> addNote(@Valid @RequestBody ControlPlaneDtos.ChartNoteCreateRequest req) throws IOException {
        String sym = req.symbol().trim();
        String tf = req.timeframe() != null && !req.timeframe().isBlank() ? req.timeframe() : "H1";
        long barUtcMs = req.barUtcMs() != null ? req.barUtcMs() : System.currentTimeMillis();
        double price = req.price() != null ? req.price() : 0.0;
        String tag = req.tag() != null && !req.tag().isBlank() ? req.tag() : "复盘标注";
        String content = req.content() != null ? req.content() : "";
        ChartNotesService.ChartNote created = chartNotesService.addNote(sym, tf, barUtcMs, price, tag, content);
        return Map.of(
                "created", true,
                "note", created,
                "notes", chartNotesService.listNotes(sym, tf),
                "storageBackend", chartNotesService.storageBackend()
        );
    }

    @AuditLog(module = "CHART_NOTES", action = "DELETE_NOTE")
    @Operation(summary = "删除指定图钉标注")
    @DeleteMapping("/{noteId}")
    public Map<String, Object> deleteNote(@PathVariable String noteId) throws IOException {
        boolean deleted = chartNotesService.deleteNote(noteId);
        return Map.of("deleted", deleted, "storageBackend", chartNotesService.storageBackend());
    }
}
