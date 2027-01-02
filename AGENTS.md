# AGENTS.md — AlphaRsiX 开发与验收规则

本文件约束参与本仓库开发的工程师与代理。开工前先查工作区状态和目标分支；不覆盖别人的未提交变更，不把无关分支带入交付。

## 1. 先读什么

- [Phase 1 v2.2 与已生效的研究增量](docs/phase1-requirements-design.md)定义产品范围、算法和红线。[v3.0 导航](docs/v3.0/README.md)是专题入口；其中的提案、设计目标和待验收参数不自动成为生效规格。
- **规格说明应做什么，代码与测试说明已实现什么，运行证据说明验证到了哪一步。** 三者冲突时先列出差异，不擅自改规格或降低门槛。
- 当前系统是八周期行情识别、研究回放、MT5 策略开关与只读监控的模块化单体；XAUUSD 是先行验收品种，不是允许在通用内核加特判的例外。不得把具体业务 EA 源码耦合进策略无关的评估实验室（仓内仅允许公共无业务逻辑的插槽/埋点 SDK 模板 `scripts/mql5/AlphaRsi/` 与显式隔离的模拟盘研究试点 `scripts/mql5/AlphaRsiNewsDemo/`；私有实盘 EA 源码、实盘 `.set` 与实盘成交明细严禁入 Git）；Java 核心保持模块化单体不拆微服务。经批准的独立 Python 离线研究/AI Harness 协处理服务（`alpharsix-rsi-agent`，仅通过本机回环 REST/SSE 与 `alpharsix-server` 通信）作为可选协处理器存在，同样严格遵守本文件全部安全、盲测隔离、统计防过拟合与零实盘干预红线。

## 1.1 跨 Agent 项目记忆

- 每次开始、恢复或接手任务时，先读 [PROJECT_STATE.md](PROJECT_STATE.md)，通过 `git status --short` 与 `python scripts/project-memory/project_memory.py check` 核对工作区、远端 main 和其他分支的实际变化。检查失败必须标明未知，不沿用旧版本声称最新。
- 若远端发生变化，按 [协作与交接手册](docs/project-memory.md) 只读查看相关提交与 PR；确认任务范围及其他代理在途修改再编辑。只在适合的独立分支同步，禁止自动 pull、merge、reset 或覆盖未提交改动。支持 GitHub 连接器的云端 Agent 可直接核对 main SHA、活动分支及 PR。
- 完成任务时，将改动、基线 SHA、验证结果/未验证项、剩余风险写入对应 PR；只有长期架构或关键入口变化才更新 PROJECT_STATE 与对应权威文档。跨会话不依赖聊天记录，不把私有聊天、凭据、实盘数据或 HOLDOUT 写入公开仓库。

## 1.2 意图对齐与协作

- 多步骤、架构或风险相关任务先用自己的话复述真实目标、底层问题、范围、非目标与可观察验收标准；从第一性原理审视需求，不把症状当根因、手段当目标，发现更值得解决的问题直接指出。仅对影响目标或用户偏好的实质歧义提问；重大取舍在可行时比较三种方案、收益、代价及推荐。提供实施方案，经用户确认再改动；可通过只读调查、隔离原型或测试自行消除的疑问不反复追问。范围扩大或不可逆操作另行授权。
- 仅在任务独立且并行收益超过上下文与协调成本时拆分 Agent。并行任务必须共享接口和验收合同，分配独立文件范围、分支或 worktree，遵循既有分工与授权，禁止多个 Agent 同时写同一核心模块。只调取必要的项目上下文，不重复扫描整个仓库；用户要求同步时报告上次更新后的进展、证据、阻塞及待拍板事项。

## 2. 不可违背的红线

### 2.1 核心隔离与因果
- `common` 零非测试依赖；`engine`、`indicator` 仅依赖 `common`，不引入 AI、控制面、数据库、网络或框架依赖。保留现有 SPI（如 `MarketDataFeed`、`StrategyRouter`、`AlertNotifier`）；不得反向依赖实现层。
- 决策只消费当时可用的数据。预热 Bar 须满足 `closeTimeUtcMs <= firstTickUtcMs`，预热不告警；已收盘数据不得被未来输入改写。改特征、指标、聚合或 FSM 时检查全 8 周期前缀逐位不变（追加至少 5,000 个 Tick）、`VAL <= POC <= VAH` 与 `HALT` 静默。
- 数值、阈值、时区或特征公式按生效规格和冻结配置执行。采用 `InstrumentSpec.pipSize` 计算价格尺度，不用观测到的 `rawTickSize` 缩放阈值，也不为黄金写死点差。券商数据按经核实的服务器时钟换算 UTC；未核实的夏令时或休市规则标未知，不猜测。
- Tick 热路径流式读、复用原始类型窗口和增量聚合，不在 `onTick()` 同步调用网络、数据库或大模型。缺报价不补合成平盘；冷启动、断流和换源不得借用未来数据或未经校验的其他源预热数据。长间隔只重置 MICRO 短窗、BOCPD 与未闭合 M1，保留 60 分钟基线和大周期历史；性能验收按 v2.2 的输入规模与资源预算。`HALT` 抢占 MICRO，但不抹掉 M5–D1 的既有状态。

### 2.2 研究与数据安全
- 保持 `TRAIN → VALID → 独立 HOLDOUT` 的角色隔离、训练期选择和验证前冻结；时间序列切分须保留持仓隔断期（Purge/Embargo），保留预热、清洗、因果时间边界、真实成本与可复现证据。禁止用 HOLDOUT 选阈值、校准或喂给模型/RAG；**HOLDOUT 盲测一次性消耗即废**，不得重复用于同族策略筛选。合成 Tick 只验证流程，不证明盈利、真实准确率或可交易阈值。
- 自进化循环必须维护**不可擦除的全量试错账本（`t_rsi_trial`）**，适应度与晋升审核须计入**累计试验次数 N 惩罚（Deflated Penalty）**；候选须通过最小 OOS 样本量、WFA 衰减、滑点/点差压力测试与参数高原四道硬闸门（及跨策略相关性约束与 Stage-0 预筛），禁止只保留优胜记录或事后调低门槛。
- 受管执行器只领 `DEV`。研究完成、发布前按隔离流程核验签名、文件、审批与租约；文件 I/O 在事务外，最终写入短事务重新检查权限与版本。原始报价、盲测数据、私有实盘 EA 源码/实盘 `.set`/实盘明细、密钥和执行器凭据不进 Git、看板、制品挂载、模型或日志。单笔信号/成交级特征快照（`FeatureSnapshot`）可入关系库，**原始高频 Tick 序列严禁入关系库**。
- 普通库基线是 `alpharsix/server/src/main/resources/db/schema.sql`，普通增量在 `alpharsix/server/src/main/resources/db/migration/`（当前覆盖 `V2`–`V13`）。版本以 Flyway 和仓库文件为准，不重写历史迁移，不新增根目录 `sql/`。

### 2.3 AI 与 MT5
- AI 仅做辅助判断或研究草稿；按已有白名单和脱敏策略提供上下文，保留哈希复现、限时降级及 Mock 测试，**没有权限解除 HALT、调整实盘参数、盘中实时自动拟合或自动批准策略**。任何候选策略进入实盘前必须走完 `BACKTEST_PASS → OOS_REQUESTED → OOS_PASS → DEMO_OBSERVE → APPROVED_EXPORT（人工签发）` 晋升门禁，签发制品须绑定源码、`.set` 与数据版本哈希；在线衰退仅触发告警与离线再进化排队，不自动热改实盘。
- 网页/Java 后端不得远程下单、改单、强平或接入实盘交易网关。MT5 桥接保留向后兼容的心跳与本机策略开关协议、只读账户监控、审计和原有优先级：全局开关 → MICRO HALT → 日亏熔断 → 单策略/AUTO。首连、失联、无效响应按现有规则只平不开；恢复后在线重授权，不因监控恢复自动开仓。
- 本机 MT5 Tester 与实盘物理隔离，自动回测强制运行在独立 Portable 实例与**真实 Tick 模式（`Model=4`）**，叠加实盘校准后的佣金、隔夜库存费（Swap）、动态点差与压力滑点；保持零 DLL、原始报告与实际 `.set` 的可核验归档。禁止把合成夹具比对或 MetaEditor 编译成功写成实际 Tester 逐事件一致，更不能当作实盘验收。
- `α-Rsi` 策略特征与规则必须**无量纲/相对化**（严禁硬编码绝对价位），共享无量纲因子单一真源位于 `config/alpha-rsi-factors.yaml`；MQL5 特征与信号严格基于已收盘 K 线（`shift >= 1`）与已到达 Tick，实盘与回测同源输出特征快照。严格执行 **`Core/` 只读（SHA-256 锁定）+ `Slots/` 受控变异**；`Slots/` 内严禁 `OrderSend`、`CTrade`、DLL 或 `WebRequest`/`ShellExecute` 等外部逃逸调用。

## 3. 按任务找入口

| 改动 | 入口与边界 |
|---|---|
| Java 内核、回放、控制面 | `alpharsix/pom.xml`、[05 工程目录](docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md)。六模块保持标准 Maven 目录；`extensions` 放 AI，`backtest` 放数据、回放和 MT5 领域，`server` 放 REST/SSE、鉴权和持久化。 |
| 看板和发布 | `alpharsix-web/`、`DashboardGeneration`、[14 行情链路监控](docs/v3.0/14-AlphaRsiX-行情链路监控.md)。读者锁定同一代；校验完成后原子切换，不能覆盖活跃批次或绕过只读挂载/鉴权。历史回放和平铺 CLI 输出独立。 |
| 运维监控 | `SystemView.vue`、`SystemStatusService`、[独立探活手册](scripts/monitoring/README.md)。默认不部署探活、不启用通知或公开端口。监控不控制 MT5。 |
| α-Rsi 策略自进化 | `alpharsix-rsi-agent/`、`config/alpha-rsi-factors.yaml`、`scripts/mql5/AlphaRsi/`、`scripts/mt5-tester-agent/`、`AlphaRsiController`（门面 `AlphaRsiService` 委派至 `AlphaRsiAttributionService` / `AlphaRsiCampaignOrchestrator` / `AlphaRsiPromotionService` / `AlphaRsiPolicyGuard` 等协作组件）、`AlphaRsiView.vue`、[18 总体架构](docs/v3.0/18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)、[19 Python AI Harness](docs/v3.0/19-AlphaRsiX-Python-AI-Harness工程架构设计说明书.md)、[22 全链路闭环方案](docs/v3.0/22-AlphaRsiX-AlphaRsi全链路整改与闭环实施方案.md)。仅离线归因与受控候选产出，物理隔离 `HOLDOUT`，严禁自动改实盘或越权下单。 |
| 黄金事件三秒顺势试点 | `alpharsix-rsi-agent/src/alpharsix_rsi/analytics/news_event_pilot.py`、`scripts/mql5/AlphaRsiNewsDemo/`、`scripts/alpha-rsi-demo-sync/`、[试点文档](docs/news-event-momentum-pilot.md)。严格限定于离线研究与隔离 DEMO 账户验证，严禁与实盘控制面耦合。 |

## 4. 实现与复用

### 4.1 控制改动范围
- 用声明式配置表达品种、阈值、日历、成本和数据源差异；复用现有机制，只改任务所需的代码。控制器做校验和委派，不把跨域流程塞进巨型类或 Vue 页面。
- 现有抽象能解决就复用；没有真实复用点不新增模式层。清理被替换的死代码，但保留测试锁定的兼容路由、接口和数据口径。架构、指标算法、热路径或安全边界的变化单独评审。

### 4.2 动手前先查已有资产
- 后端优先复用 `common/util`、`engine/buffer`、`BrokerTimeConverter`、`JsonYamlMappers` / `JsonYamlUtils`、`OutboundHttpClientFactory`、`ConfigHistoryService`、`AdminEventBus`、`SseEventGateway`、`AlphaRsiFactorRegistry` 和 `AlphaRsiSidecarClient`。不散写 `ObjectMapper`、时间换算、日志脱敏或原子写；不重复手拼 API 包络与异常处理。
- 前端通过 `api/client.ts` 调接口，不裸写 `fetch('/api/...')`；复用 `usePolling`、`useSseStream`、Pinia、`healthStatus.ts`、`chartTheme.ts` 与图表生命周期工具。ECharts 走 `utils/echarts.ts` 按需引入，不全量导入。
- 依赖与版本以各 POM、锁文件和镜像为准；新增外部依赖须单独说明必要性。

### 4.3 根因、结构与可维护性
- 先复现问题，从基本事实和约束定位首次偏离正确状态的位置。按需追溯 Git 历史、关键 PR 与架构演变，区分有意设计、历史遗留及为已消失问题引入的机制；核实调用者、兼容合同和约束失效证据后再移除。相同假设下两次修复未通过同一验收，先写出并反证该假设，再尝试新方案；不得靠吞异常、弱化断言、绕过门禁或临时补丁制造成功。
- 以能力强但不熟悉项目的新工程师为标尺，识别命名混乱、职责不清、过度抽象和隐式上下文依赖。优先删除已证明无用的复杂度、收敛重复实现及过期注释；保留解释业务约束、外部限制和重要设计取舍的注释。非平凡设计先建模类型、状态机、所有权与接口契约，边界校验外部输入，内部使用明确类型；先消除不必要的共享状态，再选择同步机制。重试、重放、恢复应幂等；迁移调用方后才删除已确认废弃的接口，不破坏现有兼容合同。
- 复杂技术选择或探索式重构先识别常见方案及局限，借鉴其他领域成熟做法，必要时构建差异明显、可丢弃的隔离原型，按明确指标比较不同设计；推演直接、二阶和三阶影响，特别检查跨模块依赖、用户行为、安全、兼容性、性能、系统复杂度和长期维护成本；把性能提高 100 倍、代码减半视为探索目标，不承诺未验证收益，也不以牺牲正确性、可维护性或安全红线换取数字。大型重构拆成可验证、可回退的小批次，每批交付前核对影响范围。
- 对重复操作生成可重跑的脚本或工具。按需复盘指定时间窗的 PR、Bug、返工、回滚及重复修改，以实际时间戳、检查记录和变更证据识别慢 PR 的等待或执行瓶颈，区分事实与推测；寻找共因，优先固化为类型、Lint、运行时检查、测试或自动化，确实无法强制执行的经验才沉淀为精简规则或 Skill。定期审计 Agent 指令，先证明可执行规则等价、再精简冗余文本；需要消融评估时，先冻结客观评分和淘汰标准，在隔离的相同基线上比较全量、领域相关和最简指令，每组至少三次，独立评分并排除泄漏。此类额外评估及删除文档须单独获批，业务红线与权威规格不得被实验降级。
- 工程方法参考 [pstack 工程原则](https://github.com/cursor/plugins/blob/main/pstack/docs/guide/08-principles.md)；使用各 Agent 实际可用的工具和等价方法，不强制安装特定插件或调用未经验证的专用命令。

## 5. 按改动选择验证

| 改动 | 最小验证与升级条件 |
|---|---|
| 纯文档 | `git diff --check`、仓内相对链接和文件范围检查。未跑的项明确写出，不要求业务全回归。 |
| 前端、路由或展示 | 相关 Vitest + `npm run typecheck` + `npm run build`；从实际入口验证交互、深浅主题和窄屏。接口或兼容路由变化加相应契约检查。 |
| Java 核心与控制面 | `mvn -B -ntp -f alpharsix/pom.xml clean verify` 及对应的前缀/时区/HALT/控制面集成测试。 |
| α-Rsi Python 服务、MT5 Agent 与 MQL5 模板 | `alpharsix-rsi-agent` 下 `uv run pytest`（必含 `test_holdout_guard.py`、`test_mql5_auditor.py`、`test_gates_fitness.py`、`test_factor_mining_and_closure.py` 反例与闭环门禁）、`uv run ruff check` 与 `uv run mypy src`；涉及 MT5 代理时跑 `scripts/mt5-tester-agent` 下 `pytest`；涉及 Java↔Python 契约变更时联跑 `AlphaRsiControllerTest` / `AlphaRsiServiceTest`。 |
| 发布、迁移、隔离边界 | 对应模块测试与集成测试（含 PostgreSQL 迁移测试 `AlphaRsiStorePgIT`）；必须有失败路径和回退证据。MT5、实盘数据或生产验收另走授权流程。 |

```bash
mvn -B -ntp -f alpharsix/pom.xml clean verify
cd alpharsix-web && npm run typecheck && npm test && npm run build
cd alpharsix-rsi-agent && uv run pytest && uv run ruff check && uv run mypy src
cd scripts/mt5-tester-agent && pytest
```

测试使用隔离配置、夹具和必要的 Stub，不把开发命令当部署指令，不自行开启 GitHub Actions 或调用正式通知通道。

### 5.1 实证与防复发

- 提交重要建议或方案前，主动复核关键假设与证据；先假设当前最佳方案错误，从最强反对者角度寻找足以推翻它的反例、失败路径和边界条件，再重新评估。筛除未经验证的判断；对无法实证的结论明确说明不确定性及验证方法。不得以主观自信代替实际测试、运行结果或可靠来源。
- 先锁定可复现基线，再修复、验证；历史 Bug 在相关改动中补行为回归、属性测试或反例，优先覆盖不变量和边界，而不绑定内部实现。测试应在行为破坏时失败，在等价重构后仍通过。无法证明的不变量列出假设、反例范围及未验证部分，不声称完成形式化证明。
- 性能优化先定位真实瓶颈，使用相同数据、配置、版本、硬件和负载记录优化前后耗时、吞吐、延迟分位、内存及正确性；排除暖缓存、跳过工作、缩小数据集等伪收益，提供可重复运行的方法。
- 通过任务实际入口执行并检查可观察结果（如回测报告、候选参数与周期、版本哈希、数据库记录及异常恢复）。编译成功、Mock、静态预览、AI 自述或新增测试文件不等于真实功能通过。环境不足时如实记录未执行检查与原因，不替代、不伪造、不擅自消耗真实 HOLDOUT 或部署实盘。

## 6. 前端与监控验收

- 新页面先找同域参考，优先用 `AdminPageHeader`、共享 `card-hdr`、Element Plus 和 `theme.css`／`apple-tokens.css`；不用私建配色、按钮和表格体系。保留离线零 CDN，导航通过 `adminMenu.ts`（二级扁平菜单）和 `query.tab` 复用既有入口。
- 一次失败不能显示绿色旧状态。区分**报价时间、服务端发布批次、浏览器加载批次、图表实际重绘**。API UP 或 SSE 在线不等于行情正常；旧快照、离线、备用源和未知需各自标明，不用静态 CSV 冒充实时。策略衰退及实盘-回测滑点/胜率漂移须独立标示，仅触发告警或排队离线重训。
- 保留回环默认、同源鉴权和角色区分（前端写操作统一 Fail-Closed）。通知按 `channelId|alertId` 在接收方确认后去重，保留北京时间免打扰与既有通道规则，失败不阻断指标流、可排查且重试有界；不要把业务拒收误作成功。外部监控须在独立主机按手册验收，不自行发测试消息给真实收件人。

## 7. 完成前

- [ ] 对照改动域对应红线、测试门槛和单一真源。确认范围没有顺带改配置、交易行为或其他分支。
- [ ] PR 记录改动、实际验证命令及结果、没跑的部分和回退点。明确区分**代码实现、测试通过、合入 main、部署、真实验收**。
- [ ] 对非平凡改动，简要说明实际影响决策的工程原则及因此改变的具体选择；以 diff、运行日志、测试命令与结果为证据，不列无关原则或贴大段内部推演。
- [ ] 改入口或边界时，同步对应的权威文档及导航。不要把一次性提交、机器路径、当前运行状态堆进本文件。
