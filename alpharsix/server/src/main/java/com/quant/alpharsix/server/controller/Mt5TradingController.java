package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.web.RawResponse;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

@Tag(name = "MT5 Strategy Control", description = "本机 MT5 策略启停开关控制、MICRO HALT 护盾与只读实盘盈亏监控")
@RestController
@RequiredArgsConstructor
public class Mt5TradingController {

    private final AlpharsixPortalContext ctx;
    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();

    @Operation(summary = "接收本机 MT5 Bridge EA 秒级心跳并下发有效开关（@RawResponse 零破坏协议）")
    @PostMapping("/api/mt5/bridge/heartbeat")
    @RawResponse
    public Object postBridgeHeartbeat(@RequestBody String rawBody,
            @RequestHeader(value = "X-MT5-Control-Protocol", required = false) String protocol) throws IOException {
        Mt5StrategyControlService.HeartbeatPayload payload =
                jsonMapper.readValue(rawBody, Mt5StrategyControlService.HeartbeatPayload.class);
        boolean controlV2 = "2".equals(protocol);
        boolean controlV3 = "3".equals(protocol);
        boolean wireProtocol = controlV2 || controlV3;
        if (payload != null && !wireProtocol) payload.setControlAck(null);
        Map<String, Object> state = ctx.getMt5ControlService().processHeartbeat(payload);
        if (!wireProtocol) return state;

        Map<?, ?> modes = (Map<?, ?>) state.get("effectiveModes");
        String prefix = controlV3 ? "MR3" : "MR2";
        Object payloadCsv = controlV3 ? state.get("effectiveRiskPackCsv") : state.get("effectiveModesCsv");
        String body = "%s|%s|%s|%s|%s|%d|%s|END".formatted(prefix, state.get("controlId"),
                state.get("configVersion"), state.get("controlTtlSec"), state.get("globalModeCode"),
                modes.size(), modes.isEmpty() ? "-" : payloadCsv);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_PLAIN).body(body);
    }

    @Operation(summary = "获取 MT5 策略控制面与实盘盈亏总览")
    @GetMapping("/api/mt5/overview")
    public Map<String, Object> getOverview(@RequestParam(required = false) String accountId) {
        return ctx.getMt5ControlService().getOverview(accountId);
    }

    @Operation(summary = "更新全局总开关与账户级日亏保护设置")
    @PutMapping("/api/mt5/global")
    @AuditLog(module = "MT5TRADING", action = "putGlobal")
    public Map<String, Object> putGlobal(@RequestBody Map<String, Object> body) throws IOException {
        ctx.snapshotConfigBeforeWrite("mt5_strategies", "global_update");
        return ctx.getMt5ControlService().updateGlobalSettings(body);
    }

    @Operation(summary = "新增 MT5 策略 MagicNumber 映射")
    @PostMapping("/api/mt5/strategies")
    @ResponseStatus(HttpStatus.CREATED)
    @AuditLog(module = "MT5TRADING", action = "postStrategies")
    public Map<String, Object> postStrategies(@RequestBody Map<String, Object> body) throws IOException {
        ctx.snapshotConfigBeforeWrite("mt5_strategies", "create_strategy");
        Mt5StrategyControlService.StrategyConfig st =
                jsonMapper.convertValue(body, Mt5StrategyControlService.StrategyConfig.class);
        return ctx.getMt5ControlService().upsertStrategy(null, st);
    }

    @Operation(summary = "切换单策略运行模式（ON / PAUSE_NEW / OFF / AUTO_ALPHARSIX）")
    @PutMapping("/api/mt5/strategies/{strategyId}/mode")
    @AuditLog(module = "MT5TRADING", action = "putStrategiesMode")
    public Map<String, Object> putStrategiesMode(
            @PathVariable String strategyId,
            @RequestBody ControlPlaneDtos.Mt5StrategyModeRequest req
    ) throws IOException {
        ctx.snapshotConfigBeforeWrite("mt5_strategies", "switch_mode");
        String mode = req.desiredMode() != null && !req.desiredMode().isBlank()
                ? req.desiredMode()
                : (req.mode() != null ? req.mode() : "");
        String reason = req.reason() != null ? req.reason() : "";
        return ctx.getMt5ControlService().updateStrategyMode(strategyId, mode, reason);
    }

    @Operation(summary = "更新指定 MT5 策略配置")
    @PutMapping("/api/mt5/strategies/{strategyId}")
    @AuditLog(module = "MT5TRADING", action = "putStrategies")
    public Map<String, Object> putStrategies(
            @PathVariable String strategyId,
            @RequestBody Map<String, Object> body
    ) throws IOException {
        ctx.snapshotConfigBeforeWrite("mt5_strategies", "update_strategy");
        Mt5StrategyControlService.StrategyConfig st =
                jsonMapper.convertValue(body, Mt5StrategyControlService.StrategyConfig.class);
        return ctx.getMt5ControlService().upsertStrategy(strategyId, st);
    }

    @Operation(summary = "删除指定 MT5 策略映射")
    @DeleteMapping("/api/mt5/strategies/{strategyId}")
    @AuditLog(module = "MT5TRADING", action = "deleteStrategies")
    public Map<String, Object> deleteStrategies(@PathVariable String strategyId) throws IOException {
        ctx.snapshotConfigBeforeWrite("mt5_strategies", "delete_strategy");
        return ctx.getMt5ControlService().deleteStrategy(strategyId);
    }

    @Operation(summary = "启停内置本机 MT5 联调模拟器")
    @PostMapping("/api/mt5/mock")
    @AuditLog(module = "MT5TRADING", action = "postMock")
    public Map<String, Object> postMock(@Valid @RequestBody ControlPlaneDtos.ToggleEnabledRequest req) throws IOException {
        return ctx.getMt5ControlService().setMockEnabled(Boolean.TRUE.equals(req.enabled()));
    }

    @Operation(summary = "查询策略开关与风控触发审计日志")
    @GetMapping("/api/mt5/audit")
    public Map<String, Object> getAudit() {
        return Map.of("auditLog", ctx.getMt5ControlService().getAuditLog());
    }

    @Operation(summary = "获取 MQL5 零 DLL 接入代码片段与指南")
    @GetMapping("/api/mt5/mql5-snippet")
    public Map<String, Object> getMql5Snippet() {
        return ctx.getMt5ControlService().getMql5IntegrationSnippet();
    }
}
