# 行情链路监控与排障

入口：系统运维监控。按「接口快照 → 品种时效 → 发布批次 → 浏览器已加载批次」排查；四条信号不能互相替代。

| 看到什么 | 下一步看什么 |
|---|---|
| API 不可达，页面保留旧值 | 先看旧快照时间，再查服务与代理；401/403 清除旧快照，先恢复合法会话 |
| API 可达，但个别品种为 STALE、OFFLINE 或 UNKNOWN | 核对该品种实际源、最近 M1 开盘时间、报价时效与备用源；别用文件更新时间或 MT5 心跳替代行情证据 |
| 服务端已发布新批次，但浏览器仍是旧数据集 | 比较 generation/runId 和最后成功读取时间；不据此推断单张图表重绘 |
| 监控异常但没有收到通知 | 分开核对应用 Webhook 的通道回执和独立探活接收端；回执成功不等于最终送达个人 |

想从第二台机器探活，见 [独立探活手册](../../scripts/monitoring/README.md)。它默认不运行也不发通知。只有现场演练和接收端确认才能证明当前部署的告警链路有效。

## 状态接口和字段

`GET /api/system/status` 的 `status=UP` 仅表示本次后台请求成功。行情监控使用独立的 `marketPipeline`，不发起外部行情请求，也不改变 MT5 策略或保护条件。

- `publicationState`：`PUBLISHED`（已由 active pointer 指向的不可变批次）、`LEGACY`（可读历史平铺目录，不能认定为实时批次）、`UNAVAILABLE`（没有可读的已发布目录或清单）。只读一次发布指针，不把 staging、未激活批次或 Redis 缓存记作已发布。
- `generation`、`runId`、`publishedAtUtcMs`：批次标识、运行标识和清单中的导出时间。发布批次不意味着任一浏览器已经读到它；客户端实际图表批次单独由最后一次成功读取证实。
- `symbols`：定时器配置与已发布图表目录品种的并集。行上的 `scheduled` 表示列在调度配置里（不表示定时器正在运行）；`includedInPublication` 表示该批次的图表目录包含此品种。
- 行字段 `sourceId`、`sourceName`、`fallback` 来自批次清单，而非当前首选源；`lastBarUtcMs` 是上游最新 M1 **开盘**时间而非 Tick、任务完成时间或文件修改时间，`quoteAgeSec` 是截至本次响应的延迟。未纳入图表的失败品种如果有时间，只代表该批次记录的尝试，不代表图表显示过。
- `state`：`LIVE`（时效验证通过）、`FALLBACK`（及时的备用源）、`STALE`（过时）、`OFFLINE`（静态文件）、`MARKET_CLOSED`（**发布时**上游标为休市，非当前券商时段确认）、`UNAVAILABLE`（批次未覆盖、源不可用或无批次）、`UNKNOWN`（旧格式、缺来源、缺有效时间或未配置时效检查）。缺失值用 null；无时效能力不显示绿色。没有验证的券商时段/节假日不会由此接口推断。
- `liveSyncScheduler.lastSuccessUtcIso` 是进程内上次成功完成调度的时间，区别于任意尝试的 `lastFinishedUtcIso` 和实际发布的批次时间；未成功或重启时为 null。
- `taskQueue` 汇总本服务 BACKTEST 队列的 `queued`、最早排队时间和最早正在运行的任务起始时间。它不是研究 DEV/BLIND 的租约监控。
- `storage.output` 报告服务进程可见的输出目录所在文件系统的 `usableBytes` 与 `totalBytes`；目录不存在或不可读时为 `UNKNOWN` + null，不误报为满盘。独立监控仍需部署在不同故障域。

**黄金跨资产栏独立于上述主行情链。** 看 API UP 或浏览器每几秒轮询都不能证明美元、利率、白银等报价已实时。按来源合约、报价时间、快照状态和逐品种拒绝标记分开排查；快照刷新不代表上次失败品种有新价，见[跨资产运行手册](16-AlphaRsiX-黄金跨资产参考与影子研究.md)。
