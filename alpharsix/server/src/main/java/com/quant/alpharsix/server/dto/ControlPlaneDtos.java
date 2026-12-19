package com.quant.alpharsix.server.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;

/**
 * Strongly-typed Java 25 record request DTOs with Jakarta Bean Validation & OpenAPI 3.1 schemas.
 */
public final class ControlPlaneDtos {

    private ControlPlaneDtos() {}

    @Schema(description = "配置历史回滚请求")
    public record RollbackConfigRequest(
            @NotBlank(message = "snapshotId 不能为空") String snapshotId
    ) {}

    @Schema(description = "PostgreSQL 探活请求（所有字段可选，缺省读环境变量）")
    public record DbProbeRequest(
            String dbUrl,
            String dbUser,
            String dbPassword
    ) {}

    @Schema(description = "激活或切换 AI 模型路由请求")
    public record ActivateAiModelRequest(
            String modelId,
            String target
    ) {}

    @Schema(description = "远端 AI 模型自动发现请求")
    public record DiscoverAiModelsRequest(
            String modelId,
            String protocol,
            String baseUrl,
            String baseUrlEnv,
            String apiKeyInput,
            String apiKeyEnv
    ) {}

    @Schema(description = "准实时行情重算刷新请求")
    public record LiveRefreshRequest(
            List<String> symbols,
            String aiMode,
            @Min(1) @Max(8) Integer threads
    ) {}

    @Schema(description = "同步外部最新 K 线并刷新请求")
    public record LiveSyncRequest(
            List<String> symbols,
            @Min(120) @Max(1440) Integer totalMinutes,
            @Min(0) Integer warmupCacheSec,
            String aiMode,
            @Min(1) @Max(8) Integer threads,
            String sourceId
    ) {}

    @Schema(description = "2D 参数敏感性热力图实验请求")
    public record SensitivityGridRequest(
            String symbol,
            String timeframe,
            String xParam,
            String yParam,
            Object xValues,
            Object yValues,
            @Min(1) @Max(720) Integer demoHours,
            String sourceMode
    ) {}

    @Schema(description = "Walk-Forward 样本外滚窗验证请求")
    public record WalkForwardRequest(
            String symbol,
            String timeframe,
            @Min(2) @Max(12) Integer folds,
            @Min(1) @Max(720) Integer demoHours,
            String sourceMode
    ) {}

    @Schema(description = "数据文件流式体检请求")
    public record InspectDataFileRequest(
            String kind,
            @NotBlank(message = "filename 不能为空") String filename
    ) {}

    @Schema(description = "消息提醒生命周期确认/忽略请求")
    public record AlertAckRequest(
            List<String> alertIds,
            String alertId,
            String status,
            String note
    ) {}

    @Schema(description = "测试 Webhook 推送请求")
    public record TestWebhookRequest(
            String webhookUrl
    ) {}

    @Schema(description = "财经日历同步请求")
    public record SyncCalendarRequest(
            Boolean fallbackToSeed
    ) {}

    @Schema(description = "生成亚/欧/美三盘 AI 前瞻简报请求")
    public record SessionBriefingRequest(
            String session,
            String symbol,
            Boolean force,
            Boolean pushWebhook
    ) {}

    @Schema(description = "实时切换活跃数据源请求")
    public record SwitchDataSourceRequest(
            @NotBlank(message = "sourceId 不能为空") String sourceId,
            String reason,
            Boolean triggerSync,
            List<String> symbols,
            String aiMode
    ) {}

    @Schema(description = "通用布尔开关请求")
    public record ToggleEnabledRequest(
            @NotNull(message = "请求必须包含布尔字段 enabled") Boolean enabled
    ) {}

    @Schema(description = "健康检查请求")
    public record HealthCheckRequest(
            Boolean allowAutoSwitch
    ) {}

    @Schema(description = "数据源策略配置更新请求")
    public record DataSourceSettingsRequest(
            Boolean autoSwitchEnabled,
            Boolean autoFailbackEnabled,
            Boolean autoHealthCheckEnabled,
            @Min(10) @Max(3600) Integer healthCheckIntervalSec,
            @Min(1) @Max(20) Integer failureThreshold,
            @Min(1) @Max(20) Integer recoveryThreshold,
            @Min(30) @Max(86400) Integer maxStaleSec,
            Boolean perSymbolFallbackEnabled,
            String healthCheckSymbol
    ) {}

    @Schema(description = "切换 MT5 单策略运行模式请求")
    public record Mt5StrategyModeRequest(
            String desiredMode,
            String mode,
            String reason
    ) {}

    @Schema(description = "K 线复盘标注图钉新增请求")
    public record ChartNoteCreateRequest(
            @NotBlank(message = "symbol 不能为空") String symbol,
            String timeframe,
            Long barUtcMs,
            Double price,
            String tag,
            String content
    ) {}

    @Schema(description = "MT5 回测存档 A/B 对比请求")
    public record CompareArchivesRequest(
            List<String> archiveIds,
            String modelId
    ) {}

    @Schema(description = "MT5 回测存档 AI 深度诊断请求")
    public record AiReviewRequest(
            String customFocus,
            String modelId,
            Boolean forceRefresh
    ) {}

    @Schema(description = "一键回填 AI 推荐参数请求")
    public record ApplyAiParamsRequest(
            List<String> paramNames
    ) {}

    @Schema(description = "将 AI 推荐行情护盾同步至实盘策略请求")
    public record SyncAlpharsixShieldRequest(
            @NotBlank(message = "请选择要同步护盾配置的目标实盘策略 strategyId") String strategyId,
            String recommendedTimeframe,
            List<String> recommendedAllowedAlpharsixs,
            Boolean enableHaltAutoPause,
            Double recommendedDailyLossUsd,
            Boolean switchToAutoAlpharsix
    ) {}

    @Schema(description = "代理连通性探测请求")
    public record ProxyTestRequest(
            String testUrl
    ) {}

    @Schema(description = "宏观外部数据源策略更新请求")
    public record MacroSettingsRequest(
            Boolean autoSwitchEnabled,
            @Min(10) @Max(86400) Integer cacheTtlSec
    ) {}

    @Schema(description = "外部数据源（宏观/财经日历）手动切换请求")
    public record ExternalSourceSwitchRequest(
            @NotBlank(message = "sourceId 不能为空") String sourceId,
            String reason,
            Boolean triggerRefresh
    ) {}

    @Schema(description = "财经日历外部源策略更新请求")
    public record CalendarSettingsRequest(
            Boolean autoSwitchEnabled,
            Boolean fallbackToSeedOnFailure
    ) {}

    @Schema(description = "Webhook 通知策略更新请求")
    public record WebhookSettingsRequest(
            Boolean notifyOnDataSourceFailover
    ) {}

    @Schema(description = "统一外部源中心 AI 模式/模型切换请求")
    public record ExternalAiSwitchRequest(
            String mode,
            String activeModelId,
            String fallbackModelId
    ) {}

    @Schema(description = "MT5 .set 参数文本/Base64 解析请求")
    public record Mt5SetParseRequest(
            String base64,
            String content
    ) {}

    @Schema(description = "MT5 本机回测代理拉取任务请求")
    public record Mt5AgentPollRequest(
            String agentId
    ) {}

    @Schema(description = "提交异步多品种全周期回测任务请求")
    public record TaskSubmitRequest(
            List<@NotBlank String> symbols,
            String sourceMode,
            String aiMode,
            int demoHours,
            int threads,
            boolean exportFeatures
    ) {}

    @Schema(description = "页面 Copilot 上下文")
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CopilotPageContext(String page, String intent, String jobId) {}

    @Schema(description = "按需 AI 认知诊断请求")
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DiagnoseRequest(
            @NotBlank(message = "symbol 不能为空") String symbol,
            @NotBlank(message = "timeframe 不能为空") String timeframe,
            Long utcTimestampMs,
            CopilotPageContext pageContext
    ) {
        public DiagnoseRequest(String symbol, String timeframe, Long utcTimestampMs) {
            this(symbol, timeframe, utcTimestampMs, null);
        }
    }

    @Schema(description = "宏观财经新闻语义冲击评估请求")
    public record NewsImpactRequest(
            @NotBlank(message = "symbol 不能为空") String symbol,
            String currency,
            String country,
            String importance,
            @NotBlank(message = "eventName 不能为空") String eventName,
            long eventUtcMs,
            String actual,
            String forecast,
            String previous
    ) {}
}
