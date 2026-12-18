package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.service.DialogueModelDraft;
import com.quant.alpharsix.server.service.DialogueResearchService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/research/dialogue")
@RequiredArgsConstructor
public class DialogueResearchController {
    private final DialogueResearchService service;
    private final DialogueModelDraft model;

    @GetMapping("/capabilities")
    @Operation(summary = "查看秒级对话研究演示范围")
    public DialogueResearchService.Capabilities capabilities() { return service.capabilities(model.available()); }

    @PostMapping("/draft")
    @Operation(summary = "从中文研究问题生成受限草稿；可明确选用本机模型")
    public DialogueResearchService.Draft draft(@RequestBody Map<String, Object> body) {
        if (body.keySet().equals(Set.of("question"))) return service.draft(string(body, "question"));
        requireKeys(body, Set.of("question", "useModel"));
        if (!(body.get("useModel") instanceof Boolean useModel)) throw requestError();
        String question = string(body, "question");
        return useModel ? model.assist(question) : service.draft(question);
    }

    @PostMapping("/runs")
    @Operation(summary = "确认研究卡并排队运行隔离合成回放")
    public DialogueResearchService.Task start(@RequestBody Map<String, Object> body) {
        requireKeys(body, Set.of("sessionId", "card", "dataVersion", "confirmed"));
        return service.start(string(body, "sessionId"), body.get("card"),
                string(body, "dataVersion"), Boolean.TRUE.equals(body.get("confirmed")));
    }

    @GetMapping("/runs")
    @Operation(summary = "列出当前会话的演示版本")
    public List<DialogueResearchService.Task> list(@RequestParam String sessionId) {
        return service.list(sessionId);
    }

    @PostMapping("/runs/{id}/retry")
    @Operation(summary = "用相同研究卡重试失败或已取消的演示任务")
    public DialogueResearchService.Task retry(@PathVariable String id, @RequestBody Map<String, Object> body) {
        requireKeys(body, Set.of("sessionId"));
        return service.retry(id, string(body, "sessionId"));
    }

    @GetMapping("/runs/{id}")
    @Operation(summary = "读取当前会话内的合成回放")
    public DialogueResearchService.Task find(@PathVariable String id, @RequestParam String sessionId) {
        return service.find(id, sessionId);
    }

    @PostMapping("/runs/{id}/cancel")
    @Operation(summary = "取消当前会话内尚未完成的合成回放")
    public DialogueResearchService.Task cancel(@PathVariable String id, @RequestBody Map<String, Object> body) {
        requireKeys(body, Set.of("sessionId"));
        return service.cancel(id, string(body, "sessionId"));
    }

    private static void requireKeys(Map<String, Object> body, Set<String> keys) {
        if (body == null || !body.keySet().equals(keys)) throw requestError();
    }

    private static String string(Map<String, Object> body, String key) {
        if (!(body.get(key) instanceof String value)) throw requestError();
        return value;
    }

    private static BizException requestError() {
        return new BizException(ErrorCode.BAD_REQUEST, "对话研究请求字段不符合协议");
    }
}
