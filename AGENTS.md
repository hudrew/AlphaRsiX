# AGENTS.md — AlphaRsiX 开发与验收规则

本文件约束参与本仓库开发的工程师与代理。开工前先查工作区状态和目标分支；不覆盖别人的未提交变更，不把无关分支带入交付。

## 1. 先读什么

- [Phase 1 v2.2 与已生效的研究增量](docs/phase1-requirements-design.md)定义产品范围、算法和红线。[v3.0 导航](docs/v3.0/README.md)是专题入口；其中的提案、设计目标和待验收参数不自动成为生效规格。
- **规格说明应做什么，代码与测试说明已实现什么，运行证据说明验证到了哪一步。** 三者冲突时先列出差异，不擅自改规格或降低门槛。
- 当前系统是八周期行情识别、研究回放、MT5 策略开关与只读监控的模块化单体；XAUUSD 是先行验收品种，不是允许在通用内核加特判的例外。不得把具体业务 EA 源码耦合进策略无关的评估实验室，也不拆微服务。

## 2. 不可违背的红线

### 2.1 核心隔离与因果
- `common` 零非测试依赖；`engine`、`indicator` 仅依赖 `common`，不引入 AI、控制面、数据库、网络或框架依赖。保留现有 SPI（如 `MarketDataFeed`、`StrategyRouter`、`AlertNotifier`）；不得反向依赖实现层。
- `AlphaSampler`、`BaseFeatureSampler`、`MicroEventSampler` 只能用核心 SDK 独立编译，不能引用回放、结算、标签、导出或统计评估层。`alpharsix-research/tools/_internal/check_sdk.sh` 与 `alpharsix-research/tests/contracts/check_contracts.py` 锁定物理边界。研究工程根目录仅保留 README、项目配置和锁文件；新增命令注册到 `tools/research_cli.py`，不新增根目录转发脚本。
- 决策只消费当时可用的数据。预热 Bar 须满足 `closeTimeUtcMs <= firstTickUtcMs`，预热不告警；已收盘数据不得被未来输入改写。改特征、指标、聚合或 FSM 时检查全 8 周期前缀逐位不变（追加至少 5,000 个 Tick）、`VAL <= POC <= VAH` 与 `HALT` 静默。
- 数值、阈值、时区或特征公式按生效规格和冻结配置执行。采用 `InstrumentSpec.pipSize` 计算价格尺度，不用观测到的 `rawTickSize` 缩放阈值，也不为黄金写死点差。券商数据按经核实的服务器时钟换算 UTC；未核实的夏令时或休市规则标未知，不猜测。
- Tick 热路径流式读、复用原始类型窗口和增量聚合，不在 `onTick()` 同步调用网络、数据库或大模型。缺报价不补合成平盘；冷启动、断流和换源不得借用未来数据或未经校验的其他源预热数据。长间隔只重置 MICRO 短窗、BOCPD 与未闭合 M1，保留 60 分钟基线和大周期历史；性能验收按 v2.2 的输入规模与资源预算。`HALT` 抢占 MICRO，但不抹掉 M5–D1 的既有状态。

### 2.2 研究与数据安全
- 保持 `TRAIN → VALID → 独立 HOLDOUT` 的角色隔离、训练期选择和验证前冻结；保留预热、清洗、因果时间边界、真实成本与可复现证据。禁止用 HOLDOUT 选阈值、校准或喂给模型/RAG。合成 Tick 只验证流程，不证明盈利、真实准确率或可交易阈值。
- 受管执行器只领 `DEV`。研究完成、发布前按隔离流程核验签名、文件、审批与租约；文件 I/O 在事务外，最终写入短事务重新检查权限与版本。原始报价、盲测数据、密钥和执行器凭据不进 Git、看板、制品挂载、模型或日志。原始 Tick 不入关系库。
- 普通库基线是 `alpharsix/server/src/main/resources/db/schema.sql`，普通增量在 `alpharsix/server/src/main/resources/db/migration/`，隔离研究增量在 `alpharsix/server/src/main/resources/research/`。这两条迁移链不能混跑；版本以 Flyway 和仓库文件为准，不重写历史迁移，不新增根目录 `sql/`。

### 2.3 AI 与 MT5
- AI 仅做辅助判断或研究草稿；按已有白名单和脱敏策略提供上下文，保留哈希复现、限时降级及 Mock 测试，**没有权限解除 HALT、调整实盘参数或自动批准策略**。
- 网页/Java 后端不得远程下单、改单、强平或接入实盘交易网关。MT5 桥接保留向后兼容的心跳与本机策略开关协议、只读账户监控、审计和原有优先级：全局开关 → MICRO HALT → 日亏熔断 → 单策略/AUTO。首连、失联、无效响应按现有规则只平不开；恢复后在线重授权，不因监控恢复自动开仓。
- 本机 MT5 Tester 与实盘隔离。保持零 DLL、原始报告与实际 `.set` 的可核验归档。禁止把合成夹具比对或 MetaEditor 编译成功写成实际 Tester 逐事件一致，更不能当作实盘验收。

## 3. 按任务找入口

| 改动 | 入口与边界 |
|---|---|
| Java 内核、回放、控制面 | `alpharsix/pom.xml`、[05 工程目录](docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md)。六模块保持标准 Maven 目录；`extensions` 放 AI，`backtest` 放数据、回放和 MT5 领域，`server` 放 REST/SSE、鉴权和持久化。 |
| 研究、数据准入与签名 | `alpharsix-research/`、[07 数据准入](docs/v3.0/07-AlphaRsiX-数据准入与实验预登记.md)、[12 路线 A](docs/v3.0/12-AlphaRsiX-路线A实施方案.md)。复用 A/B 准入、归档与回放工具，不复制多年原始报价，不提交交易数据。 |
| 对话因子和 Tester 包 | [13 对话式因子研究](docs/v3.0/13-AlphaRsiX-对话式因子研究.md)、[Tester 源码和验收工具](scripts/mql5/dialogue-factor/README.md)。网页可跑合成演示，以及在独立研究库与受限执行器就绪后提交已预登记的正式 DEV；Web 仅可读摘要，不挂载正式原始报价。本地模型默认关闭、逐次同意、输出仅是草稿。正式流程保持签名数据、成本复核、实际 Tester 事件比对和独立批准；网页不得读取 HOLDOUT 或直接产出可交易 EA。 |
| 看板和发布 | `alpharsix-web/`、`DashboardGeneration`、[14 行情链路监控](docs/v3.0/14-AlphaRsiX-行情链路监控.md)。读者锁定同一代；校验完成后原子切换，不能覆盖活跃批次或绕过只读挂载/鉴权。历史回放和平铺 CLI 输出独立。 |
| 运维监控 | `SystemView.vue`、`SystemStatusService`、[独立探活手册](scripts/monitoring/README.md)。默认不部署探活、不启用通知或公开端口。监控不控制 MT5。 |

## 4. 实现与复用

### 4.1 控制改动范围
- 用声明式配置表达品种、阈值、日历、成本和数据源差异；复用现有机制，只改任务所需的代码。控制器做校验和委派，不把跨域流程塞进巨型类或 Vue 页面。
- 现有抽象能解决就复用；没有真实复用点不新增模式层。清理被替换的死代码，但保留测试锁定的兼容路由、接口和数据口径。架构、指标算法、热路径或安全边界的变化单独评审。

### 4.2 动手前先查已有资产
- 后端优先复用 `common/util`、`engine/buffer`、`BrokerTimeConverter`、`JsonYamlMappers` / `JsonYamlUtils`、`OutboundHttpClientFactory`、`ConfigHistoryService`、`AdminEventBus` 和 `SseEventGateway`。不散写 `ObjectMapper`、时间换算、日志脱敏或原子写；不重复手拼 API 包络与异常处理。
- 前端通过 `api/client.ts` 调接口，不裸写 `fetch('/api/...')`；复用 `usePolling`、Pinia、`healthStatus.ts` 与图表生命周期工具。ECharts 走 `utils/echarts.ts` 按需引入，不全量导入。
- 研究优先复用 `MarketRuleRegistry`、现有采样器/结算器、`io_utils.py`、`statistics_alpha.py`、`factor_harness.py` 等。依赖与版本以各 POM、锁文件和镜像为准；新增外部依赖须单独说明必要性。

## 5. 按改动选择验证

| 改动 | 最小验证与升级条件 |
|---|---|
| 纯文档 | `git diff --check`、仓内相对链接和文件范围检查；根规则变化再跑契约检查。未跑的项明确写出，不要求业务全回归。 |
| 前端、路由或展示 | 相关 Vitest + `npm run build`；从实际入口验证交互、深浅主题和窄屏。接口或兼容路由变化加相应契约检查。 |
| Python 研究或 Java 核心 | 相关单测；契约/研究 Python 用 L1，核心 SDK、三采样器隔离与 Java 口径用对应 L2 和前缀/时区/HALT 测试。 |
| 发布、迁移、租约、隔离边界 | 对应模块测试 + L3 隔离验收；必须有失败路径和回退证据。MT5、实盘数据或生产验收另走授权流程。 |

```bash
python3 alpharsix-research/tests/contracts/check_contracts.py
UV_OFFLINE=1 bash alpharsix-research/tools/verify.sh l1
ALPHA_OFFLINE=1 bash alpharsix-research/tools/verify.sh l2
UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/tools/verify.sh l3
```

测试使用隔离配置、夹具和必要的 Stub，不把开发命令当部署指令，不自行开启 GitHub Actions 或调用正式通知通道。

## 6. 前端与监控验收

- 新页面先找同域参考，优先用 `AdminPageHeader`、共享 `card-hdr`、Element Plus 和 `theme.css`／`apple-tokens.css`；不用私建配色、按钮和表格体系。保留离线零 CDN，导航通过 `adminMenu.ts` 和 `query.tab` 复用既有入口。
- 一次失败不能显示绿色旧状态。区分**报价时间、服务端发布批次、浏览器加载批次、图表实际重绘**。API UP 或 SSE 在线不等于行情正常；旧快照、离线、备用源和未知需各自标明，不用静态 CSV 冒充实时。
- 保留回环默认、同源鉴权和角色区分。通知按 `channelId|alertId` 在接收方确认后去重，保留北京时间免打扰与既有通道规则，失败不阻断指标流、可排查且重试有界；不要把业务拒收误作成功。外部监控须在独立主机按手册验收，不自行发测试消息给真实收件人。

## 7. 完成前

- [ ] 对照改动域对应红线、测试门槛和单一真源。确认范围没有顺带改配置、交易行为或其他分支。
- [ ] PR 记录改动、实际验证命令及结果、没跑的部分和回退点。明确区分**代码实现、测试通过、合入 main、部署、真实验收**。
- [ ] 改入口或边界时，同步对应的权威文档及导航。不要把一次性提交、机器路径、当前运行状态堆进本文件。
