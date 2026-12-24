# 黄金三秒顺势：独立模拟账户 EA

本目录是宏观事件驱动研究的 DEMO 采集入口，与原 `AlphaRsi/Core` 隔离。**不修改实盘 EA，不允许真实账户运行，不由 AlphaRsiX 远程下单或自动更新正在运行的 EA。** 上一阶段 [离线回放](../../../docs/news-event-momentum-pilot.md) 是假想报价收益，不能混入本模块的 DEMO 成交。以下只在有权使用的独立 Windows/MT5 模拟账户测试。没有 MetaEditor 编译及隔离模拟终端验收证据之前不要挂载启用交易。

## 目录职责

- `AlphaRsiNewsDemo.mq5`：初始化、时钟、事件循环。
- `DemoConfig.mqh` / `DemoState.mqh`：明确参数和单实例状态。
- `DemoGuards.mqh`：账户、独立性、时钟及报价校验。
- `CalendarGate.mqh`：订阅高重要度 USD 实际数据变化，严格事件 ID 白名单。用 [MT5 CalendarValueLast](https://www.mql5.com/en/docs/calendar/calendarvaluelast) 的更新机制；不假定计划发布时间等于实际发布或收到消息时间。
- `MomentumExecution.mqh`：实际收到更新时的报价为参考；至少等待配置的观察时长，冲击达到门槛后才尝试模拟成交；检查点差、报价有效性、账户、保护止损止盈、最大持仓时长。仅操作自己的模拟仓位。
- `DemoJournal.mqh`：订单前持久化待确认记录，完整平仓后归集实际成交历史、加权成交价及净盈亏（profit、commission、swap、fee），保留事件、观察和决策时刻；缺失字段不伪造。部分平仓不提前写成已完成。
- `ListUsdHighImpactEvents.mq5`：只读列出 MT5 日历高重要度 USD 项的 ID，供人工选择。讲话等无数值发布不在第一版范围。

## 首次 Windows 验收

1. 使用独立 MT5 安装、独立 USD **DEMO** 账户、唯一 magic 及唯一不含账号号码的 sourceRef。先手动登录模拟账户，核对交易服务器及当前服务器 UTC 偏移（夏令时改变后重新确认）。公司设备须遵守公司 IT 政策。当前未动任何电脑或账户。
2. 在终端选择「文件 → 打开数据文件夹」。将本目录复制到 `MQL5/Experts/AlphaRsiNewsDemo/`，在 MetaEditor 中编译主 EA；编译 0 error/0 warning 及模拟端防护测试是下一步验收，而非本次云端测试结果。只读 ID 列表脚本可以单独复制到 `MQL5/Scripts/` 编译运行。
3. 从脚本日志选择明确的 CPI/非农等数字发布 ID 放入 `InpCalendarEventIds`。配置唯一 `InpSourceRef`、`InpExpectedDemoLogin`（仅本机填写）、`InpSymbol`（券商真实名称，例如 XAUUSD.s）、`InpConfirmClock`、`InpServerUtcOffsetMinutes`。观察时间默认 3000ms 是用户提出的研究假设；阈值、点差、手数、SL/TP 必须另行显式输入，不提供声称盈利的默认参数，手数上限为 0.01；若券商最小手数更大则拒绝启动。挂载后先保持 `InpEnableDemoOrders=false`，确认无订单、日志正常。复测使用不同事件与独立源，不复制真实账户凭据。
4. 只有确认独立 DEMO 和保护配置之后，才由用户在本机开启模拟下单。原版规则固定，不让自进化直接修改它。遇消息过时、多个重叠更新、已有其他仓位、数据空窗、过宽点差、时钟异常、订单回执不确定等均跳过或阻塞新开仓。记录的“观察时刻”是终端接到日历更新后取得的最新报价时间，并以本机单调时钟防止不足三秒；不是官方精确到毫秒的发布时间。新闻网络延迟仍需专门校准。关闭后尚不能保证历史记录立刻同步，保护 SL/TP 常驻服务器且超时平仓仅在终端在线时可尝试。
5. 未完成的订单持久化在本机 `FILE_COMMON/ar_news_<source>_pending.csv`。例如订单返回不确定或崩溃后无法证明归属，必须在 DEMO 客户端核对历史，不要删除 journal、重新下单或把未知收益记零。完整记录本地追加 `ar_news_<source>_closed.csv`；事件及跳过原因记录在 `ar_news_<source>_events.csv`，不假称真实成交。

## 自动同步至 AlphaRsi

使用仓库 `scripts/alpha-rsi-demo-sync/demo_news_snapshot_sync.py`（Python 标准库）。选择已经登记的 EA Profile，独立本地 AlphaRsiX 服务；只允许显式 loopback 地址，禁用代理和重定向。首先验证本地 CSV，默认**不上传**：

```powershell
$src = 'news-demo-01' # 与 EA 的 sourceRef 一致
$csv = Join-Path $env:APPDATA "MetaQuotes\Terminal\Common\Files\ar_news_${src}_closed.csv"
python scripts\alpha-rsi-demo-sync\demo_news_snapshot_sync.py --csv $csv --state "$env:LOCALAPPDATA\ar-news-demo-01.sqlite" --source $src --symbol XAUUSD.s --magic 26024001 --profile "REPLACE_WITH_PROFILE_ID"
```

MT5 可在日志中确认实际 Common Files 路径；以上为常见配置。验证通过后配置本地服务的授权 token 至环境变量 `ALPHARSI_DEMO_IMPORT_TOKEN`（不要贴到聊天、代码、日志或 Git），加入 `--send --watch` 开启定时同步。默认本地端点 `http://127.0.0.1:8088`，需按照独立部署实际端口指定 `--endpoint`。明确授权后才上传，网络失败不会推进 SQLite 状态，服务端去重以 mode/source/signal UID 为键。禁止复用 source 或本地同步状态作为另一账户或 profile 的标识。完整平仓记录以 DEMO / TRAIN 明确隔离，其他角色拒绝，HOLDOUT 不接触。原始 Tick 不入数据库，未测 ATR、R、MFE/MAE、pip 滑点保持未知；实际 bps 滑点及新闻事件信息保存在 extra_features_json。

在 AlphaRsi → 归因实验室中筛选 DEMO、品种和**独立 magic**，确保显示与 MT5 历史一致后才运行人工审核的归因诊断。当前主分支归因查询仍可能汇总同 magic 的其他来源/配置；还必须修复合成污染、未平仓口径及 source/profile 隔离之后才能将数据用于正式自进化增益评价。新闻 bps 扩展字段已保存，但专用新闻因子热力图与完整事件样本检验仍应另行接入。此同步不自动启动战役、不自动部署候选。

## 验收边界

本次云端只验证 Python 同步协议和拒绝/重试/去重场景；MQL5 编译、真实消息传递、订单与平仓归档、服务端实际接收以及完整 Tester/自进化尚待独立 Windows DEMO 联调。不宣称任何胜率和盈利。
