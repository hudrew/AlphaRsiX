package com.quant.alpharsix.common.api;

/**
 * Unified segmented application error codes shared across all backend modules (zero external dependencies).
 * <p>
 * Segments:
 * - 0           : Success
 * - 10000-10099 : Common / Validation / Protocol
 * - 10100-10199 : Authentication & Authorization
 * - 20000-20099 : Configuration & File I/O
 * - 30000-30099 : Backtest Tasks, Runs & Experiments
 * - 40000-40099 : Data Sources, Calendar & Alerts
 * - 50000-50099 : AI Cognitive Advisor & Models
 * - 60000-60099 : MT5 Bridge, Strategy Control & Backtest Agent
 * - 90000-90099 : System / Database / External Upstream Errors
 */
public enum ErrorCode {

    SUCCESS(0, 200, "OK"),

    // 10xxx: Common / Validation / Auth
    BAD_REQUEST(10001, 400, "请求参数不合法"),
    VALIDATION_FAILED(10002, 400, "参数校验失败"),
    MISSING_PARAMETER(10003, 400, "缺少必填请求参数"),
    MALFORMED_JSON(10004, 400, "请求体 JSON 格式错误"),
    METHOD_NOT_ALLOWED(10005, 405, "不支持的 HTTP 请求方法"),
    NOT_FOUND(10006, 404, "请求的资源不存在"),
    CONFLICT(10007, 409, "资源状态冲突"),
    PAYLOAD_TOO_LARGE(10008, 413, "上传文件或请求体超过大小限制"),
    RATE_LIMITED(10009, 429, "请求过于频繁，请稍后重试"),

    UNAUTHORIZED(10101, 401, "未认证或访问令牌无效"),
    FORBIDDEN(10102, 403, "无权限执行当前操作"),
    MT5_BRIDGE_UNAUTHORIZED(10103, 401, "MT5 桥接令牌 X-MT5-Bridge-Token 无效"),

    // 20xxx: Config & Files
    INSTRUMENT_NOT_FOUND(20001, 404, "未找到指定的交易品种规格"),
    CONFIG_INVALID(20002, 400, "配置内容不合法或 YAML 解析失败"),
    CONFIG_SNAPSHOT_NOT_FOUND(20003, 404, "未找到指定的配置历史快照"),
    INVALID_FILE_PATH(20004, 400, "非法的文件名或路径"),
    FILE_NOT_FOUND(20005, 404, "指定的数据文件或报告不存在"),

    // 30xxx: Backtest Tasks & Runs
    RUN_NOT_FOUND(30001, 404, "指定的运行批次不存在"),
    TASK_NOT_FOUND(30002, 404, "指定的回测任务不存在"),
    TICK_DATA_MISSING(30003, 400, "缺少所需的 Tick CSV 数据文件"),
    SCHEDULER_UNAVAILABLE(30004, 503, "Quartz 定时调度器尚未就绪"),

    // 40xxx: Data Sources, Calendar & Alerts
    DATA_SOURCE_NOT_FOUND(40001, 404, "指定的数据源不存在"),
    DATA_SOURCE_ALREADY_EXISTS(40002, 409, "数据源 ID 已存在"),
    CALENDAR_EVENT_NOT_FOUND(40003, 404, "指定的财经日历事件不存在"),
    WEBHOOK_CONFIG_INVALID(40004, 400, "Webhook 或通知通道配置无效"),
    ALERT_RULE_NOT_FOUND(40005, 404, "指定的自定义预警规则不存在"),

    // 50xxx: AI Cognitive
    AI_MODEL_NOT_FOUND(50001, 404, "指定的 AI 模型配置不存在"),
    AI_SERVICE_FAILED(50002, 502, "AI 模型调用失败"),
    AI_TIMEOUT(50003, 504, "AI 认知研判超时，已降级"),

    // 60xxx: MT5 Control & Backtest
    MT5_SERVICE_UNAVAILABLE(60001, 503, "MT5 策略控制或回测服务尚未初始化"),
    MT5_STRATEGY_NOT_FOUND(60002, 404, "未找到指定的 MT5 实盘策略"),
    MT5_ARCHIVE_NOT_FOUND(60003, 404, "未找到指定的 MT5 回测存档"),
    MT5_JOB_NOT_FOUND(60004, 404, "未找到指定的 MT5 回测调度任务"),

    // 90xxx: System & External
    INTERNAL_ERROR(90001, 500, "服务器内部异常"),
    EXTERNAL_UPSTREAM_ERROR(90002, 502, "外部上游服务请求失败"),
    EXTERNAL_UPSTREAM_TIMEOUT(90003, 504, "外部上游服务响应超时"),
    DATABASE_ERROR(90004, 500, "数据库操作异常");

    private final int code;
    private final int httpStatus;
    private final String defaultMessage;

    ErrorCode(int code, int httpStatus, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    public int code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
