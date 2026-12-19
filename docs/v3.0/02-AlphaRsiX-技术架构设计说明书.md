# AlphaRsiX 技术架构设计说明书

[AlphaRsiX 文档索引](README.md) · [05 工程目录与重构边界](05-AlphaRsiX-工程目录与重构边界.md) · [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) · [10 XAUUSD 先行与多市场扩展](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)

[产品需求规格说明书](01-AlphaRsiX-产品需求规格说明书.md) · **技术架构设计说明书** · [数据库与表字段设计说明书](03-AlphaRsiX-数据库与表字段设计说明书.md) · [项目实施与验收方案](04-AlphaRsiX-项目实施与验收方案.md)

> v3.0 设计草案 · 2026-12-12（2026-12-20 同步现状） · 基础文档 2 / 4
>
> 当前实施依据为 [第一阶段 v2.2](../phase1-requirements-design.md) 与 [工程约束](../../AGENTS.md)。以下目标按阶段评审、实施和验收，提出的接口、表和性能预算均需以对应验收记录为准。
>
> **现状同步**：原独立盈利因子研究目录（`alpharsix-research/`）与控制面受管研究执行器已于 `b645107` 退场移除；Python 离线协处理能力现由可选本机服务 `alpharsix-rsi-agent`（FastAPI，`127.0.0.1:8095`，Compose `rsi` profile）承接，详见 [05 工程目录](05-AlphaRsiX-工程目录与重构边界.md) 与 [18–19 α-Rsi 架构文档](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)。

## 1. 架构决策

选择 **Java 25 模块化单体、独立批处理进程、文件化研究数据集**。Java 在线进程按品种串行更新有状态内核。相同版本的 Java 库用于 CLI 与批任务。Python 按冻结的数据版本研究因子。Spring Boot 独占业务状态变更与授权，Vue 通过同源 Nginx 接入。单机可独立运行，执行器可按负载增加。

决策前提是个人或小团队维护、外汇及贵金属先行、WSL2 部署、计算密集且状态有序。将每个 Tick 在服务间发送会增加排序、重放、延迟和状态恢复工作。微服务的独立发布价值在当前阶段小于这些成本。独立进程已经能隔离最重的回放和训练负载。

| 决策 | 当前选择与代价 | 何时复审 |
|---|---|---|
| D01 代码边界 | Java 单仓 Maven Reactor；前端与 Python 各一仓。跨仓变更需契约兼容矩阵 | 独立 SDK 使用者、API 兼容测试和单独发布节奏均已形成，再拆引擎仓 |
| D02 内核运行 | 本地方法调用，离线回放独立 JVM。两套进程要锁定引擎和配置摘要 | 限制离线并发后在线延迟仍不达标，先拆独立计算进程，压测重放和故障恢复 |
| D03 业务存储 | 受管模式 PostgreSQL 16、Flyway、HikariCP；个人 CLI 保留无库用法 | 热点索引和归档优化后仍有实测慢查询，再评估读副本或专用分析库 |
| D04 研究数据 | 原始不可变归档，Parquet 分区，DuckDB 本地扫描，Polars/NumPy 批处理 | 多用户并发分析导致磁盘饱和，再对比 ClickHouse 与对象存储 |
| D05 调度与 MQ | Quartz 负责到点触发，PostgreSQL 队列承载批任务，进程内事件和 SSE 刷新界面 | 多消费者独立重放、跨机高吞吐持续出现时验证 Kafka。仅复杂路由需求可比较 RabbitMQ |
| D06 缓存 | Caffeine 本地缓存，Redis 可选保存可重建热点。增加失效和版本治理成本 | 依据命中率与数据库压力启用。控制授权始终核对权威状态 |
| D07 认证 | 本机兼容现有令牌，受管团队模式引入 Spring Security、服务端会话与资源授权 | 需要统一身份时接 OIDC，角色范围仍由后端执行 |
| D08 运维 | Compose、Actuator、Micrometer 优先，按需启用 Prometheus、Grafana、Loki、OpenTelemetry | 多主机调度和滚动发布确有需要再评估 Kubernetes |

## 2. 从现有系统迁移

| 现有证据 | 行为或风险 | 目标处理 |
|---|---|---|
| [父 POM](../../alpharsix/pom.xml)、[构建文件](../../alpharsix/Dockerfile) | 六模块、同镜像内有 CLI 与 Server 两个启动产物 | 保留直接库调用与离线入口，逐步分离镜像、资源限制和版本 |
| [后台上下文](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlpharsixPortalContext.java) | 后台线程池运行回测；文件仅保留近 100 条任务，重启把运行和排队记录标为中断 | 受管任务进入持久队列；老历史导入只读，禁止启动时隐式重跑 |
| [回测模块](../../alpharsix/backtest/pom.xml) | admin、scheduler、Quartz 与回测共存 | 将任务、配置、MT5、日志和定时器迁至应用层，保留兼容门面并检查 Logback 类路径 |
| [聚合器](../../alpharsix/engine/src/main/java/com/quant/alpharsix/engine/buffer/MultiTimeframeBarAggregator.java)、[指标](../../alpharsix/indicator/src/main/java/com/quant/alpharsix/indicator/calc/TimeframeIndicatorTracker.java) | 纽约本地 17 时日切随夏令时变动，部分指标固定 UTC 22 时 | 使用显式版本化会话表；对夏令时的差异单独审批和重建 |
| [行情同步](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/datasource/KlineDataSourceManager.java)、[证据判定](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/report/ProductionEvidenceGate.java) | M1 可合成固定路径 Tick；格式名 MT5_CSV 不能证明来源 | 输入 manifest 区分原始、重建、演示、未知；独立验收要求逐层核验 |
| [回测管道](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/SymbolBacktestPipeline.java)、[实验比较](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/admin/RunComparisonService.java) | 默认按记录比例切分，Walk-Forward 现按片段评价；线上图表对 M1 有裁剪 | 研究管道单独生成未裁剪样本，UTC 边界、逐折拟合、标签清除和最终揭盲独立 |
| [收益换算](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/signal/PnlConverter.java)、[方向探针](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/signal/StandardHorizonSignalProbe.java) | 入场点差近似往返成本，部分汇率为静态兜底，PF 展示有截顶 | 标记旧口径；新结算用可执行双端价格和有效历史汇率，保留分子分母 |
| [授权过滤](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/framework/web/ApiAuthFilter.java)、[代理](../../alpharsix-web/nginx.conf) | 同源 SSE、查看令牌、管理令牌与桥接身份已有边界，/data 共享静态目录 | 团队模式通过受权文件接口读取私有资源，阻断跨工作空间静态文件直读 |

## 3. 部署与依赖

```mermaid
flowchart TD
    U[浏览器] --> N[同源 Nginx 和 Vue]
    N -->|REST 和 SSE| S[Spring Boot 应用]
    M[本机 MT5 Bridge] <-->|心跳和开关表| S
    T[本机 Tester Agent] <-->|独立测试协议| S
    S --> E[进程内计算内核]
    S --> DB[(PostgreSQL 元数据和租约)]
    S -.-> C[(Redis 可选)]
    J[Java 执行器] -->|领取 续租 提交| S
    P[Python 执行器] -->|领取 续租 提交| S
    J --> E2[同版内核及独立标签器]
    E2 --> F[(分区数据与版本化产物)]
    P --> F
    S -->|校验清单并授权下载| F
    S --> O[指标和审计]
```

| 模式 | 启用的组件 | 数据与恢复边界 |
|---|---|---|
| local | 现有 Java、Nginx、可选 CLI，默认回环 | 文件模式兼容既有单用户流程。中断如实显示，数据库不可用时禁止将受管任务自动切成本地执行 |
| managed | 同一后台 + PostgreSQL + 受限执行器 | 数据库是任务、权限、配置发布和结果指针的权威来源；批处理采用短租约和独立目录 |
| research | 在 managed 上启动 Python 批处理镜像，或本机只读探索副本 | 训练与最终验证为两套身份和挂载。隔离运行时只开放指定输入和输出目录 |
| observability | 单独的监控组合 | 仅管理网络抓取指标和日志。采集故障不阻塞 Tick 及 MT5 心跳 |

当前入口为 127.0.0.1:8088 和 127.0.0.1:8089。远程访问显式启用固定域名、HTTPS 和分离凭据。控制台、报告和事件使用同一来源。前端拆仓时保留反代、健康探测、SSE 无缓冲和升级兼容；主仓 Compose 默认使用锁定摘要的 Web 镜像，本地覆盖文件指向相邻源码。现有镜像和服务名称在兼容版本中保留映射。迁移时锁定 Compose 项目名、挂载源和卷名，禁止因目录更名误用空库。

### 3.1 Java 模块与仓库

下表描述目标职责。当前的三个工程位于同一工作区，实际目录、构建归属和仍待迁出的服务见 [05 §2](05-AlphaRsiX-工程目录与重构边界.md)。

| 仓库 / 域 | 目标职责 | 允许依赖和禁止回流 |
|---|---|---|
| alpharsix / common | InstrumentId、事件、Bar、快照、日历只读视图与 SPI | 仅 JDK。保留 MarketDataFeed、AlpharsixClassifier、AlpharsixEventPublisher、AiAlpharsixAdvisor、StrategyRouter、AlertNotifier |
| engine / alpharsix、indicator | 纯 Java 25 状态更新、指标、提醒判定 | 各自仅引用 common。规则编译结果经参数传入。禁止 SQL、HTTP、Spring、标签、AI 或 MT5 引用 |
| markets、adapters | 市场规则编译、数据格式转换、校历与规范版本解析 | 依赖 common。运行前读取配置，编译为不可变规格、区间表和查找表 |
| factor、backtest、cli | 因子只读特征；回测生成标签、成本和标准度量；CLI 装配 | 仅标签器可访问未来窗口。因子包的编译路径排除标签器和结果包；具体 EA 数据留在独立适配器 |
| application、server | 任务、审计、权限、配置、REST/SSE 和定时触发 | application 经接口调用内核和适配器，Spring 在外层装配。Quartz 作业只提交任务 |
| extensions | AI、通知、MT5 桥接、测试器与归档 | 经 SPI 和受控服务调用，外部 IO 使用独立执行器。原 v2.2 类位置变更经兼容评审 |
| alpharsix-web | Vue 3、TypeScript、Pinia、ECharts、Vitest | 只用发布的 API、事件和报告 Schema，离线静态资源，按路由与日期切片 |
| alpharsix-rsi-agent | Python 3.12+、FastAPI、确定性归因统计、AI Harness 门禁、Pytest | 可选本机离线协处理器（仅回环 REST/SSE 通信），物理隔离 `HOLDOUT`，无实盘权限（替代已退场的 `alpharsix-research`） |

[主工程契约目录](../../alpharsix/contracts) 已收录 OpenAPI 快照、合成清单和跨语言样例，JSON Schema、Parquet 字段表及正式发布仍待完成。语义版本小版本只加可选字段，大版本通过双读和能力协商升级。发布清单记录三仓提交、镜像摘要、契约版本及数据库迁移版本。GitHub 组织和制品坐标须在实际取得命名空间后启用。

### 3.2 Market 规则与事件处理

1. 数据适配器将来源代码映射到场所、金融工具和规格版本。报价、成交、深度、资金费、持仓量、公司行为、交易状态分型；旧 Tick 适配仅声明真实存在的能力。没有成交时成交量缺失；报价次数单独计数。
2. 统一 UTC 毫秒作为跨语言时间，保留更高精度的源内排序号。记录事件发生时间、可用时间、接收时间和原始序号。跨源同时点通过固定来源顺序与源内序号打破平局。缺序号的离线文件保留文件摘要与行序，价格相同也可为不同事件。
3. 同一场所、工具、来源、运行 ID 固定分片单写。输入用原始数组、环形缓冲和已有一秒栅格。在线水位之前的晚到消息进入修订流；离线修订新建数据版本。已发布快照不可追写。跨品种使用已可见值 as-of 关联，超龄置缺失，携带年龄。
4. 日历按场所本地日期编译为 UTC 半开区间。明确交易日、会话、Bar 锚点、部分 Bar 和交易中断。纽约日切、固定 UTC 22 点和 UTC 零点分别标版本。收盘时刻归属以该 Bar 的交易日为准。按同一可用时点完成各周期状态提交后，统一构造多周期样本。新 Bar 首笔报价触发上根收盘时，信号可用时刻不得回填到理论收盘。
5. 计划休市、停牌、断源分别记因。保留原 FX 超过 300 秒后的 MICRO 短窗、BOCPD、未闭合 M1 重置和 300 秒保护，保留 60 分钟基线及 M5 至 D1 历史。交易时段间不补空 Bar；新市场的开市保护在版本化规则中定义。历史预热结束时间必须 ≤ 首 Tick，预热不发送提醒。
6. 价格尺度继续由 InstrumentSpec 控制，pipSize 与最小报价单位区分。rawTickSize 只用于体检，价格保护量沿用 pipSize × 0.1。允许非正价格的产品需另测 TR、对数收益和相对比例的定义域；未支持的特征输出缺失并阻断依赖它的结论。
7. 核心保留中位数 TR、H1 托底、双窗 Tick 强度、回撤守卫、ADX 增量、Donchian 边缘以及 Pos 极端区规则。灵敏度按全局、画像、极少数覆盖继承，先做零覆盖基线。指标的 VPVR 边界、前置关键位和执行层 HALT 静默在同一事件顺序验证。公式与阈值依据 [v2.2 §5](../phase1-requirements-design.md)，变化须带新算法版本。

### 3.3 定价与结算接口

通过 Calendar、PriceModel、FeeModel、SlippageModel、SettlementModel、CurrencyConverter 组合规则；后续按能力加载 Margin、Roll、Funding 和 CorporateAction。引擎只读定价口径，结算器处理账户单位。模型与生效期写入数据清单。

| 环节 | 规则与例外 |
|---|---|
| 入场和退出 | 信号可用时间加冻结延迟后取首个满足序号条件的可执行报价。多头买 Ask 卖 Bid，空头卖 Bid 买 Ask。缺价、超龄、停牌或不可成交单列原因 |
| 成本 | 线性产品净额为方向乘以出入价差、数量和乘数，经有效汇率换算，再扣双边滑点、佣金税费及带符号的融资净支出。报价已含点差。保留零、常态、压力三档和逐项明细；反向合约按专属模型。计价币与账户币一致时（如 USD 账户交易 `XAUUSD`）汇率恒为 1，按需加载外部汇率对；`FeeModel` 须同时兼容每手固定佣金（`PER_LOT`）与按成交额比例收费（`BPS_OF_NOTIONAL`），以支持单品种先行与后续跨市场扩展（见 [10 方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)） |
| 屏障 | 对称 ±1.5 ATR，按真实事件顺序判断首触及，跳空按下一可执行价处理。仅有 Bar 且双触时标歧义并报告覆盖，禁止乐观择优 |
| 多资产 | 股票以原价结算、按已知公司事件调整研究序列；期货按实际合约和换月两腿计费；永续按资金费时点持仓及产品定义结算。缺少规则时仅出可支持的研究层级 |
| 数值 | 金额和数量在边界使用 BigDecimal，币种精度、舍入阶段和规则固化。中间指标使用 double。跨品种汇总按共同账户币种或标准化风险单位，禁止直接累加不同币种 |

**可复核算例。** 线性多头数量 2、乘数 10、入场 Ask 100.10、出场 Bid 100.60、汇率 1，毛额 10。单边不利滑点 0.01 价格单位，双边滑点金额 0.40，合计佣金 1.20，净额 8.40。无亏损时 PF 为空并附原因。该算例单独作为结算测试夹具。

## 4. 研究数据与盲测

| 阶段 | 输入、计算 | 隔离与可复现条件 |
|---|---|---|
| 导入 | BufferedReader 流式读取，转换券商时间，记录重复、倒序、单边补值、异常和缺口 | 原件只读，SHA-256 和来源证明分别保存。真实、重建、演示和未知输入分级。参考 [MT5 Tick 说明](https://www.metatrader5.com/en/terminal/help/algotrading/tick_generation) |
| 生成 | Java 回放输出原始精度特征；独立标签器处理未来窗口 | 初期可按显式类型用中间文件转 Parquet。现有显示 CSV 与裁剪后的图表不得作为完整训练集 |
| 探索 | Python 由样本键只关联已授权标签。特征构造阶段无标签挂载 | 切分、视界、延迟和保留规则进入实验清单；遇缺列、错类型和非唯一键即停止 |
| 筛选 | 连续因子做秩相关、分层与衰减，事件做条件差，波动因子预测幅度 | 每折仅训练期拟合变换。按日或周成块重采样，记录相关性、多重检验族及调整方法。失败候选也归档 |
| 盲测 | 受控执行器读取独立保留区，复用冻结方案 | 盲测授权绑定数据家族、区间、候选集合与实现摘要。首次读取即登记消耗，重试仅限原任务相同输入。普通 Worker 无目录、数据库或下载权限 |
| 发布 | Java 独立回放核对入场、退出及成本，汇总与报告哈希一起登记 | 只发布脱敏汇总。模型与因子更新走新版本和人工审批；不得把报告转换为开仓指令 |

统一全品种日期边界；每折训练→验证→向前移动。训练窗口中剔除标签可用时间达到或越过验证起点的样本；按预登记隔离带留出额外间隔。最终两个月的原始行情、派生特征和标签均隔离。六个月示例可取前四个月内滚动训练、后两个月盲测。研发数据不足时只做流程检查。

时间序列 IC 为单品种因子与前瞻收益的 Pearson 相关，RankIC 对平均秩计算。采用训练窗分位点，报告并列秩、样本数和每组标准误。同步抽样保留品种相关。多因子实验先给等权及线性对照，再评估树模型；模型需冻结输入顺序、空值策略、变换参数及推理环境。跨语言对照要求时间、状态、样本键、方向完全一致；浮点建议绝对加相对误差各 1e−10，触发交易边界的差异一律失败。模型另定精度预算。

**受控研究自进化演进（P1/P2 提案）。** 在 P0 真实数据闭环完成后，可通过“Java 一次导出全闭合 Bar 基础特征宽表与预物化真实 Tick 双边可执行标签 + Python 插件式因子评测与未来扰动自检 + `alpharsix-ai` 离线假设生成与失败归因记忆”构建离线自进化闭环，详见 [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md)。进化器仅可见训练与滚动验证区，严禁触碰保留区、绕过试错次数惩罚或自动发布至实盘。

## 5. 任务状态、并发与消息

### 5.1 一次提交的全流程

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> RUNNING: 领取并增加租约号
    QUEUED --> CANCELLED: 取消
    RUNNING --> SUCCEEDED: 引用已校验产物
    RUNNING --> QUEUED: 可安全重试且仍有预算
    RUNNING --> FAILED: 永久错误或超限
    RUNNING --> CANCELLING: 请求停止
    CANCELLING --> CANCELLED: 确认退出或租约到期
    RUNNING --> UNKNOWN: 外部副作用待核对
    UNKNOWN --> FAILED: 对账并封存
    UNKNOWN --> SUCCEEDED: 凭回执补记
```

1. 接口先鉴权和校验数据范围，再将工作空间、主体、操作和 Idempotency-Key 作为请求唯一键。对解析后的规范参数求摘要。同键同体返回原任务，同键异体报 409。另以空间、任务种类、冻结输入摘要及复跑编号做业务去重。主动复跑显式创建新编号并关联旧任务。
2. 在同一短事务保存幂等映射、任务、审计和必要的 outbox 事件。并发冲突回读权威记录。事务由独立 Spring Bean 的公开方法代理，显式处理受检异常回滚，禁止自调用绕开事务。外部 IO、长计算和异步线程不占提交事务。提交后才发送界面事件。
3. 执行器只通过服务端领用授权队列。服务端用 [PostgreSQL 16 行锁与 SKIP LOCKED](https://www.postgresql.org/docs/16/sql-select.html) 领取到期任务，锁内核对配额、创建 attempt、增加 lease_epoch。建议租期 60 秒，每 15 秒续租，均以数据库时钟为准。排队按可运行时间、优先级和 ID 稳定排序。多空间轮询防止饥饿。
4. 领取者将产物写入独立 staging 路径。服务端校验清单、摘要、行数、Schema 和关联输入，再将文件提升到执行器不可修改的不可变路径。同一文件系统用原子重命名，跨存储用写新对象、校验后切指针。事务内校验空间、持有者、任务状态、未过期租约和 epoch，写结果唯一键、审计与成功状态。影响零行即失去资格。重复完成只返回原回执。
5. 过期回收器与取消操作都锁相同任务行。取消先成功时禁止结果发布；发布先成功时取消返回已完成。未引用产物延时清理并保护备份引用。对纯计算暂定总计三次尝试，指数退避加抖动。坏输入直接失败。对外发送结果不明时按回执对账；禁止自动重启 Tester、重放敏感开关或再次揭盲。

### 5.2 容量与背压

| 资源 | 控制方法 | 过载行为 |
|---|---|---|
| 在线 Tick | 每分片一个写者；按品种横向并行，快照不可变 | 达水位暂停可回压上游；无法暂停则记录缺口、撤销新鲜度、回放修复。禁止静默丢 Tick |
| Java/Python 计算 | 初始各一并发，按可用 CPU、每任务实测峰值内存及磁盘吞吐取最小上限。限制 BLAS 线程 | 在线和桥接保留独立资源。满载排队，超过用户配额返回 429 和重试时间 |
| HTTP 和 SQL | 虚拟线程配合连接池、外调信号量与请求截止时间。各实例池上限之和小于数据库可分配连接 | 短查询优先，批量取关联项；导出走任务。队列与超时均有界 |
| SSE 和日志 | 每订阅者按权限过滤，设置发送队列上限 | 展示层可合并同品种快照，慢客户端断开后重新取状态；审计永不依赖 SSE |
| 外部 AI、通知和行情 | 按提供商和渠道隔离并发、超时、重试预算 | 拒绝低优先级解释任务，行情失效显式降级；控制面继续响应 |

### 5.3 MQ 使用条件

P0 进程事件用于页面刷新，事务 outbox 用于需可靠投递的通知和跨进程事件。发布器短租约领取，外部确认后标记已发，超限进入待处理区。事件载荷含 eventId、workspaceId、aggregateId、sequence、schemaVersion、occurredAt、traceId 与受限资源引用。消费者按 consumer 与 eventId 唯一，在同一事务写 inbox 和业务变更。按聚合序号拒绝旧值，遇缺号先取快照。消息语义为至少一次，外部渠道缺少幂等能力时保留不确定状态。

引入 Kafka 时沿用 outbox，按聚合分区，消费事务提交后再确认位点。测试重复、乱序、断点、死信和人工重放。禁止将原始 Tick、AI 密钥、账户明细及开仓授权当作普通业务事件广播。单机不要求消息中间件。

## 6. 接口与版本兼容

保留当前 /api、桥接原始响应、事件流、二进制和报告下载语义。新增业务接口拟用 `/api/v3/workspaces/{wid}`，下表为相对路径。常规响应沿用 code、message、data、traceId、timestamp；错误附稳定业务码。机器接口使用独立鉴权链，任务 ID 不能代替身份。接口和样例先发布到 contracts，再由两端生成类型并做消费者测试。

| 方法与路径 | 关键契约 | 成功与冲突 |
|---|---|---|
| GET /instruments、/datasets | 按市场、时间、能力、可见范围筛选，游标绑定排序及过滤摘要 | 200，最多 100 条。结果不暴露真实存储地址 |
| POST /datasets/{id}/freeze | 输入清单、质量报告、规则版本，If-Match 校验修订 | 201 或复用已有版本，412 版本冲突，422 质量不符 |
| POST /factors/{id}/versions、/experiments | 因子代码摘要、特征版本、切分、预登记参数及成本模型 | 201，冻结后只新增版本 |
| POST /experiments/{id}/approve-holdout | 验证员、清单摘要、保留区与审批依据 | 201，已消耗或重叠拒绝。审批与实际读取分开记录 |
| POST /tasks、GET /tasks/{id} | 创建需 Idempotency-Key；查询返回进度、尝试、错误和可执行操作 | 202 返回 taskId 与状态地址；复用相同 ID |
| POST /tasks/{id}/cancel | 版本、原因、幂等键 | 202 或已取消，已发布返回 409 |
| POST /worker/claim、/worker/{id}/heartbeat、/worker/{id}/complete | 绑定机器、任务种类、epoch、结果清单；不接受任意本地路径 | 无任务 204，租约过期 409，撤权 403 |
| GET /reports/{id}、/artifacts/{id}/content | 按报告可见级别鉴权，下载携带长度、文件名与哈希 | 200，文件损坏隔离。跨空间不可枚举 |
| GET /events | 同源 SSE，事件 ID 及状态版本，断线支持 Last-Event-ID | 超过缓存窗口发送 RESET，客户端先拉权威快照再追增量 |

创建研究任务请求体示例。服务端通过实验版本解析数据、时间与费用，禁止用户覆盖冻结值。

```json
{
  "kind": "FACTOR_EVAL",
  "experimentId": "4afc23b5-d674-4111-b13c-1662c0aa90c9",
  "stage": "VALIDATION",
  "rerunNo": 0
}
```

前端使用 OpenAPI 客户端，列表按游标翻页。相同路由切换时取消过期查询，按 runId、workspaceId、版本过滤异步结果。失败显示 traceId、原因和允许的下一步。重复提交复用原键，用户主动复跑重新申请编号。兼容版本先加字段、并行读旧格式、停用旧写入，最后按明确的大版本边界移除。

## 7. 权限、安全与特殊链路

### 7.1 认证和数据隔离

- 默认仅监听回环。启用远程访问时分开查看、管理、桥接和测试器身份，强制 TLS、受信主机和来源白名单，禁止凭据进入 URL、前端包或日志。团队会话使用 Secure、HttpOnly、SameSite、CSRF 防护，密钥托管并可轮换。远程查看者不可改变配置。
- 参考 [OWASP 授权指南](https://cheatsheetseries.owasp.org/cheatsheets/Authorization_Cheat_Sheet.html)，默认拒绝。后端逐次验证主体、空间、角色、资源范围及状态；从授权上下文拼接查询条件。机器身份额外限制任务、队列、账户与有效期。下载、SSE 重连、后台批处理与缓存命中也执行同一策略。撤权关闭现有订阅。
- 归档只接收限长、允许类型的文件，校验实际内容、解压比例和规范路径，拒绝路径穿越与符号链接。外部 HTML 原件强制下载，预览隔离且禁脚本。数据源 URL 须按协议、目标域、解析地址及重定向逐跳校验，限制访问内部网络。导出表格防公式注入。
- 研究任务采用固定镜像和入口、非特权用户、只读根目录、限定 CPU/内存/时限，无 Docker Socket，网络仅通受限任务接口。探索代码不加载到线上 JVM。托管数据库迁移、运行和审计只读分配不同账户。

### 7.2 AI、通知与 MT5

| 边界 | 实现和失效处理 |
|---|---|
| AI | 保留 Spring AI Alibaba 2.1.0.1 和 LangChain4j 分工。低频事件异步触发，按品种隔离 ThreadLocal 并在 finally 清理；异步显式传递上下文。离线提示只含相对步长、盘口和归一化序列。RAG 原型视界必须严格早于 OOS 起点。模型、工具和模板版本纳入 SHA-256 缓存。CI 使用 Mock。超过 2 秒或无有效响应就退回量化，AI 永远不能解除 HALT |
| 通知 | 先评估 HALT、有效期、静音与渠道去重，再独立投递。失败只影响该渠道。恢复时跳过过期提醒，记录确认、忽略与失效 |
| MT5 心跳 | 保留 POST /api/mt5/bridge/heartbeat、X-MT5-Bridge-Token 和 `X-MT5-Control-Protocol: 2` 的 MR2 文本协议。完整校验账户、版本、控制 ID、时效、条数及结束标记后提交；完整实际表回报才确认。旧协议不可获得新授权 |
| MT5 护盾 | 期望模式 ON、PAUSE_NEW、OFF、AUTO_ALPHARSIX。全局控制、MICRO HALT、账户或单策略日亏、策略模式依次裁决。首次、错账、过期、无效、断线均禁止新开仓，已有保护独立执行。恢复需在线重新授权，备份恢复、重试与旧回执均不可复用许可。展示 SYNCED、SYNCING、OFFLINE、UNBOUND。后续 P1/P2 按行情五态与波动分位切换预冻结多 Magic 槽位（[09 §2.2](09-AlphaRsiX-受控自进化研究与自适应策略方案.md)）严格服从上述优先级与人工版本审批，严禁盘中自动改参 |
| 本机 Tester | 独立任务、Agent 身份、白名单路径和报告空间。按任务及 SHA-256 去重，曲线按任务和采样序号幂等写入，时间经 BrokerTimeConverter 转 UTC。仅集成采样的单次回测显示实时曲线。优化、前向、无采样任务提示不可用。原件及账户数据禁止公开 |

## 8. 故障处理与观测

[应用配置](../../alpharsix/server/src/main/resources/application.yml) 中 externalMarketApi 为最多 3 次尝试、间隔 500ms，熔断窗 10、失败率 60%、打开 30 秒；aiAdvisor 为窗 10、70%、20 秒；webhookNotify 最多 2 次、间隔 300ms。须核验调用实际经过装饰器、最小样本数、超时及半开探测。目标限制总耗时，仅瞬时可重试错误进入退避逻辑，拒绝嵌套重试放大。鉴权、校验和非幂等写失败立即返回。

| 故障 | 服务行为 | 恢复检查 |
|---|---|---|
| 行情源错误 | 按能力和质量切换，记录来源变化；不兼容时停止计算并标过期 | 对齐最后序号、缺口、连续性与预热状态 |
| Redis 故障 | 回退本地或限流直读。缓存键包含空间、资源、配置与数据版本；短时负缓存、随机 TTL、同键合并加载抑制穿透和击穿 | 权威写提交后发布失效，版本键防旧值覆盖。授权与风控不读过期值 |
| 数据库不可用 | 受管模式停止领取、发布和授权扩大。运行任务本地暂存，不再持有有效租约时放弃发布 | 核对时钟、租约、指针、Outbox 积压和审计连续性 |
| 磁盘将满或哈希不符 | 拒绝新写，保留上一成功清单，标记损坏文件 | 依据清单复原或重算，未通过核对前隐藏下载 |
| 进程崩溃 | 只恢复可重试计算；控制开关回到安全状态 | 检查孤儿产物、过期任务、消息回执及在线授权 |

建议初始告警值在压测后校准。指标仅使用场所、任务类型、状态等有限枚举标签。traceId、taskId、runId、attempt、配置摘要和脱敏资源 ID 进入结构化日志与追踪。

| 仪表与指标建议 | 初始触发条件 | 处置 |
|---|---|---|
| 数据新鲜度 feed_age_seconds、gap_total | 活跃时段连续两个采样超过来源 SLA | 查日历、源、延迟和最近序号，失效数据隔离 |
| 任务 queue_oldest_seconds、lease_expired_total | 最旧可执行任务超过 5 分钟或同任务连续两次超租 | 查 CPU 限额、磁盘、GC 与执行器健康 |
| 交付 outbox_pending、delivery_unknown_total | 到期积压 5 分钟或出现不确定回执 | 按渠道对账后再决定是否重投 |
| 服务请求耗时、5xx、连接池等待、SSE 断开 | 连续 5 分钟列表 P95 超预算或 5xx >1% | 查 SQL、线程转储、连接等待与慢订阅，削减离线负载 |
| 安全 control_ack_age、invalid_grant_total | 超过控制 TTL 或出现非法授权 | 立即本地禁止新开仓，告警并人工复核。告警系统不参与许可判定 |
| 系统堆、GC、磁盘、备份年龄 | 磁盘余量 <15%，备份链落后恢复目标 | 停止新增重任务，验证备份链并扩容 |

数据库采用定期基准备份和连续 WAL 归档，参见 [PostgreSQL 时间点恢复](https://www.postgresql.org/docs/16/continuous-archiving.html)。产物与清单独立备份。恢复到隔离实例，按引用检查文件、撤销旧租约及敏感凭据，关闭外部发送，人工核对后再恢复服务。验收与回退演练见 [实施方案](04-AlphaRsiX-项目实施与验收方案.md)。
