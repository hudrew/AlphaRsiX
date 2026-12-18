# 监控接口：行情发布链路

`GET /api/system/status` 的 `status=UP` 仅表示本次后台请求成功。行情监控使用独立的 `marketPipeline`，不发起外部行情请求，也不改变 MT5 策略或保护条件。

- `publicationState`：`PUBLISHED`（已由 active pointer 指向的不可变批次）、`LEGACY`（可读历史平铺目录，不能认定为实时批次）、`UNAVAILABLE`（没有可读的已发布目录或清单）。只读一次发布指针，不把 staging、未激活批次或 Redis 缓存记作已发布。
- `generation`、`runId`、`publishedAtUtcMs`：批次标识、运行标识和清单中的导出时间。发布批次不意味着任一浏览器已经读到它；客户端实际图表批次单独由最后一次成功读取证实。
- `symbols`：定时器配置与已发布图表目录品种的并集。行上的 `scheduled` 表示列在调度配置里（不表示定时器正在运行）；`includedInPublication` 表示该批次的图表目录包含此品种。
- 行字段 `sourceId`、`sourceName`、`fallback` 来自批次清单，而非当前首选源；`lastBarUtcMs` 是上游最新 M1 **开盘**时间而非 Tick、任务完成时间或文件修改时间，`quoteAgeSec` 是截至本次响应的延迟。未纳入图表的失败品种如果有时间，只代表该批次记录的尝试，不代表图表显示过。
- `state`：`LIVE`（时效验证通过）、`FALLBACK`（及时的备用源）、`STALE`（过时）、`OFFLINE`（静态文件）、`MARKET_CLOSED`（**发布时**上游标为休市，非当前券商时段确认）、`UNAVAILABLE`（批次未覆盖、源不可用或无批次）、`UNKNOWN`（旧格式、缺来源、缺有效时间或未配置时效检查）。缺失值用 null；无时效能力不显示绿色。没有验证的券商时段/节假日不会由此接口推断。
- `liveSyncScheduler.lastSuccessUtcIso` 是进程内上次成功完成调度的时间，区别于任意尝试的 `lastFinishedUtcIso` 和实际发布的批次时间；未成功或重启时为 null。
- `taskQueue` 汇总本服务 BACKTEST 队列的 `queued`、最早排队时间和最早正在运行的任务起始时间。它不是研究 DEV/BLIND 的租约监控。
- `storage.output` 报告服务进程可见的输出目录所在文件系统的 `usableBytes` 与 `totalBytes`；目录不存在或不可读时为 `UNKNOWN` + null，不误报为满盘。独立监控仍需部署在不同故障域。
