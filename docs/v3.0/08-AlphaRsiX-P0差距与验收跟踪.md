# AlphaRsiX P0 差距与验收跟踪

[文档索引](README.md) · [04 工作包与 AT 用例](04-AlphaRsiX-项目实施与验收方案.md) · [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) · [10 XAUUSD 先行方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md) · [上轮验收原件](../alpha-p0-acceptance.md) · [复现指南](../../alpharsix-research/README.md)

> 2026-12-13 · 工程目录迁移复核。保留原有 R、B、D、S、W、O、E、AT 编号。原验收记录保持独立，本轮增量见下文。

**目录迁移复验。** WSL2 隔离构建通过 104 项 JUnit、17 项 Vitest 和 5 项 pytest。SDK 与因子分别独立编译，四品种八份历史基线摘要一致。两次合成回放输出及报告一致，并与 contracts 清单及样例逐字节吻合。18 条页面路径、权限拒绝、100 次并发提交、租约与恢复演练通过。Compose 展开值仅构建上下文变化。未切换运行实例，未验证真实 MT5。

## 2026-12-18 主分支验收状态

以下按代码合入记录与已有验证分开列出。未列为已验收的现场条件继续保持未通过；历史记录保留在下方，不能当作最新主分支状态。

| 范围 | 已合入和可复核证据 | 下一道门槛 |
|---|---|---|
| 路线 A 与统计门槛 | [路线 A 实施](12-AlphaRsiX-路线A实施方案.md)已覆盖多品种离线研究、受限公式、组合和回测归因；PR #15–17 的隔离验证及置换精度修复不代表发现盈利因子 | 准入真实样本、复核券商成本与时钟，按冻结计划校验独立样本外表现 |
| 对话研究与 MT5 Tester | PR #19 有管理员合成演示和独立签名评审/Tester 打包工具；[对话研究手册](13-AlphaRsiX-对话式因子研究.md)写明各入口 | 正式签名报价、固定 EA 机会账本与成本、真实 Tester 逐事件比对；仍无自动发布 |
| 行情发布与系统监控 | PR #18 / #21 有分品种时效、同批次发布、状态界面及独立探活工具，完成定向离线验证；[监控手册](14-AlphaRsiX-行情链路监控.md)定义信号来源 | 部署前按现场环境验证断流、恢复、告警送达与实际数据时效；默认不开独立探活 |
| 交易、生产与数据授权 | 仓库合入不是运行服务切换。五分钟 Bybit 样本仍只用于诊断；网页合成结果不能替代 TRAIN/HOLDOUT 证据 | 保留用途和留存证明，按 [TRAIN 准入](../training-tick-admission.md)物理隔离并签署；独立身份验收后才决定盲测 |

<a id="1-当前停在哪一步"></a>

## 1. P0 基线与原始工作包

**当前可以继续开发训练区研究和隔离演练。** 上轮完成合成开发链路、受管任务子集和隔离发布演练。真实研究、P0 整体退出、生产部署和公开分发仍分别缺证据。原有运行服务、历史批次、MT5 开关均不因本计划发生变化。

| 工作包与用例 | 已有实现或记录 | 尚缺证据与退出动作 |
|---|---|---|
| B01～B03 · AT01/05/06/15 | Java 六模块、核心独立样例、150 个旧接口组合、4 个研究接口组合、[OpenAPI](../../alpharsix/contracts/openapi.json)、[合成样例](../../alpharsix-research/evidence/demo) | 补全逐版本 JSON Schema、Parquet 类型与兼容读者、SSE 和原始下载夹具。因子已通过三个核心 JAR 的独立编译。常规 Maven 仍与结算同制品，须保留独立编译检查 |
| D01～D02 · AT03～06 | 规格时段、旧版与研究版日切、输入声明、摘要及合成反例 | 按 [07 §1](07-AlphaRsiX-数据准入与实验预登记.md) 取得来源证明。核对真实时钟、夏冬令时、提前收市、节假日、无 Bar 分区、修订与祖先家族。串联行情源和报告准入 |
| D03～D04 · AT06～08/10/11 | 284 个合成事件、568 条标签、1,704 行台账；逐笔对账和重复运行一致；**P0-2 代码侧口径已补齐**（节假日/提前收市、3 根有效 M5、税费与跨日融资、零事件日历、双基线、方向无关 `REV-01`、四结论夹具与 `power_alpha.py`） | 待导入合规真实双边报价后用真实行情复核，并执行真实训练区功效与 C 组样本统计。对账失败须定位第一条样本并禁止发布 |
| S01～S03 · AT02/05/09/16 | 隔离研究库 V1～V5，研究增量当前包含 17 张 ah 表。服务端在完成和发布时逐文件核验，V5 封存尝试的 SHA-256 清单摘要。100 次并发提交、租约过期、撤权、取消和重复发布场景纳入验证 | 脱敏 V1 副本升级、迁移与运行账户分离、Java 受管回放、复跑编号和任务恢复。目标模型不能直接视为已建库 |
| S04 · AT10/11 | 有合成家族重叠拒绝测试，DEV 工作流可复核 | 真实保留区继续关闭。补齐因子版本、完整计划摘要、独立验证身份、受限挂载、首次读取证明、跨空间及多祖先消耗和独立归档 |
| S05 · AT07/12～14 | 原提醒、AI、MT5 相关测试回归 | 通知、AI 缓存、配置审计与 MT5 归档逐域迁移和影子核对。仅隔离模拟器验证断线、重启、回执及已有持仓保护，禁止自动恢复许可 |
| W01 · AT02/15 | 旧 17 个页面与 /research 可达，研究页双主题、空态和撤权用模拟响应验证 | 补齐其余页面、慢请求、旧响应晚到、SSE 重连、下载权限和跨批次覆盖测试。研究子页为目标规划 |
| O01～O03 · AT09/11/13/15/16/18 | 逻辑备份恢复和四类摘要核对、依赖清单、隔离镜像演练 | 补连续 WAL 恢复、限盘、混合负载、故障告警、镜像层与历史扫描、许可证与发布矩阵。正式运行库切换和开源发布分别决策 |

<a id="2026-12-16-最新状态"></a>

### 2026-12-16 历史交付快照

| 范围 | 状态 | 下一步 |
|---|---|---|
| 主分支交付 | PR #1 已合入 `main@7f74fbd`，包含行情保护、历史回放隔离、TRAIN 独立签名校验和研究回执；合并后的文件与 `08b761f` 定向受测版本一致 | 不重复实施；不把合并视为部署或实盘验收 |
| 黄金 Tick 小样本 | 券商终端原生 5 分钟，3,167 条；本机隔离分支 `0a7afa8` 的 7 项测试通过，767 条单侧更新均与标记吻合 | 仍是诊断样本；隔离诊断代码未进入 `main` |
| 原始归档与读取 | GZIP 解压哈希一致；Parquet 1 分钟筛选 623 条逐条吻合，只重叠 2/7 个数据块；本机隔离提交 `b10f8ed` 已将该时间窗接入 Java 回放 | 未合入主分支，仍需推广到多品种选择、受控输入与正式回测；禁止将诊断报告当实盘验收 |
| 正式训练与盲测 | 许可范围已由用户转述，证明未附；独立签名、长样本、成本和日历复核均未完成，真实 HOLDOUT 保持关闭 | 留存证明，独立终端分批扩样，核验跨日与 DST；获准后再进入正式 TRAIN |
| 交付环境 | 受测版本定向验证通过；GitHub Actions 未能启动，提示账单或支出限额；未跑全量 Docker L3 | 无法用该记录替代远端 CI、Windows MT5 模拟终端、生产数据库恢复或实盘验收 |

定向测试和本机证据见 [验收记录](../alpha-p0-acceptance.md#2026-12-16-主分支交付与黄金五分钟样本验证)。

## 2. 优先处理的研究差异

下列事项影响盈利结论的解释。优先修复可能造成错误证据或提前消耗的风险，原演示仍按原版本保留。

| 影响 | 实际证据和位置 | 推荐改动及可验收反例 |
|---|---|---|
| 阻断真实输入 | [ResearchPartition](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/ResearchPartition.java) 校验声明和摘要；[ProductionEvidenceGate](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/report/ProductionEvidenceGate.java) 对未证明来源保持拒绝 | 对同格式重建与原始文件分别核准来源链。伪造类型、改动原件、缺证明要隔离，不通过放宽旧准入解决 |
| 开发队列隔离已补齐 · 真实盲测仍阻断 | [开发执行器](../../alpharsix-research/alpharsix_research/runtime/worker.py) 显式领取 `DEV`，仅接受 `TRAIN` 和 `SYNTHETIC`。[V5](../../alpharsix/server/src/main/resources/research/V5__seal_research_artifacts.sql) 在消费保留区前校验请求队列和凭据能力。合成重叠账本验证跨空间重复消耗拒绝 | 真实保留区保持关闭。后续验证审批后未读、已授权未回执、崩溃恢复、独立验证身份和受限挂载，覆盖真实盲测退出条件 |
| 已关闭（代码侧 · 2026-12-14）· 结果偏差 | [AlphaSettlement.evaluate](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/AlphaSettlement.java) 与 [MarketRuleRegistry](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/MarketRuleRegistry.java) 已补齐 `MarketClosure` 节假日/提前收市（`MARKET_CLOSED`）、连续 3 根有效 M5 Bar 校验（`MISSING_M5_BAR`）、`taxBps` 税费及按会话日切计数的带符号跨日融资（含周三三倍隔夜费与 `MISSING_FINANCING` 拒算），`linear-v1`/`linear-v2` 区分 | 代码与双语反例夹具已通过（见 [alpha-p0-acceptance.md](../alpha-p0-acceptance.md)）；导入真实报价后配置真实券商隔夜费率与节假日清单复验 |
| 已关闭（代码侧 · 2026-12-14）· 结论误读 | [statistics_alpha.py](../../alpharsix-research/alpharsix_research/evaluation/statistics_alpha.py) 已新增严格优先级四结论判定器 `evaluate_verdict()`（`INVALID_INPUT → INSUFFICIENT_EVIDENCE → FAILED → PASSED`），接入 `minimumCoverage`、`minEconomicDeltaBp`、`alphaLevel`、压力滑点与可执行 B 曲线校验；新增 [power_alpha.py](../../alpharsix-research/alpharsix_research/evaluation/power_alpha.py) 同步分块功效与误报率估算脚本 | 四类夹具及 B<0 拒绝反例均已单测覆盖；开发/合成数据仍强制保持 `INSUFFICIENT_EVIDENCE`，待真实训练区导入后运行功效脚本冻结正式门槛 |
| 已关闭（代码侧 · 2026-12-14）· 标签定义 | [research.py](../../alpharsix-research/alpharsix_research/replay/research.py) 为 `REV-01` 独立计算方向无关统一中间价前瞻收益 `mid_return`（`MID_PRICE_UNIFIED`），与按 M5 方向选边的 `market_return`（`EXECUTION_SIDE`）分列（`rev` vs `rev_exec`）；[statistics_alpha.py](../../alpharsix-research/alpharsix_research/evaluation/statistics_alpha.py) 五分层（20/40/60/80%）用训练切点并显式标记 `duplicate_cuts` | 双语单测与端到端回归通过 |
| 已关闭（代码侧 · 2026-12-14）· 可执行性 | [AlphaReplay](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/AlphaReplay.java) 输出 `trading_days` 接入 `analyze(..., all_days=...)` 纳入零事件交易日；[research.py](../../alpharsix-research/alpharsix_research/replay/research.py) 与 [statistics_alpha.py](../../alpharsix-research/alpharsix_research/evaluation/statistics_alpha.py) 接线 `momentum_filter_baseline`、`static_session_filter_baseline` 及 A/B/动量/静态时段四路独立单持仓曲线 | 双语单测与 4 品种/XAUUSD 端到端报告均已验证 |
| 已关闭（隔离代码侧）· 授权和制品 | [制品核验服务](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/service/ResearchArtifactService.java) 从受限挂载核对注册清单、原件摘要和上报汇总。V5 封存核验清单，发布时重新读取并比对封存摘要。数据库短事务重新核对身份、审批和租约 | 替换文件、伪造汇总、越界路径、符号链接、旧租约、已取消与撤权场景纳入验收。真实受限挂载与独立验证身份仍依照盲测准入执行 |

## 3. 还需补齐哪些文档

| 顺序 | 文档或记录 | 本轮已提供 | 真正关闭所需材料 |
|---|---|---|---|
| 现在 | 工程现状、目标和迁移边界 | [05 目录对照](05-AlphaRsiX-工程目录与重构边界.md) | 本地迁移已记录源码归属、制品坐标和挂载入口。运行切换前补回退演练结果 |
| 现在 | 因子定义、研究和判定 | [06 研究方案](06-AlphaRsiX-盈利因子研究方案.md) | 对照时段、功效估计与门槛冻结，新增候选先更新 01 §7.2 |
| 真实数据导入前 | 数据授权、质量与封存清单 | [07 准入和预登记](07-AlphaRsiX-数据准入与实验预登记.md) | 按数据家族填实际清单与凭证，敏感原件留受限存储 |
| 真实揭盲前 | 验证员操作手册、权限矩阵和实验冻结单 | 07 §2～4 的字段与流程 | 实际任务身份、可读挂载、计划哈希、消耗凭证、撤权和灾备反例 |
| 变更契约前 | 接口与文件版本兼容表 | 02 §6、03 §4、现有接口快照 | 每次变更补字段变化、旧读者行为、原始协议夹具、校验命令和回滚版本 |
| 迁移前 | M0～M5 逐域迁移及回退记录 | 03 迁移设计、04 §6、上轮逻辑恢复结果 | 旧键映射、差异清单、迁移检查点、故障恢复、RPO/RTO 与负责人 |
| 发布前 | 运维手册、容量报告、发布及许可证清单 | 04 §5～6 与 [现有证据目录](../../alpharsix-research/evidence) | 压测、告警、值守、敏感信息扫描、再分发许可、版本与签署，无证据项保持未通过 |
| P1/P2 演进前 | 受控自进化与自适应策略方案（R19 / E06 / AT19） | [09 受控自进化方案](09-AlphaRsiX-受控自进化研究与自适应策略方案.md) | 须先完成 P0 真实合规数据闭环与结算口径修复；落地前补齐宽表/预物化标签对账、未来扰动自检、试错账本与隔离路由反例（不改变当前 P0 退出条件） |
| 已关闭（P0-1 · 2026-12-14） | XAUUSD 单品种先行与多市场泛化方案 | [10 XAUUSD 先行方案](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md) | **已实施并验收**（见 [alpha-p0-acceptance.md](../alpha-p0-acceptance.md) 2026-12-14 节）：消除 `AlphaReplay`/`ResearchPartition`/`AlphaSettlement`/`research.py` 5 处硬编码，支持 `1..N` 品种、按需 `fxPairs`、`FeeModel`（`PER_LOT`/`BPS_OF_NOTIONAL`）与声明式 `MarketRuleRegistry`；补齐 `xauusd-pilot.yaml`、L1/L2 极速验证脚本与双语单测；旧 4 品种 `alpha-001.yaml` 与 `verify.sh` 全绿兼容 |
| 已关闭（代码侧 · 2026-12-16） | XAUUSD 短线/超短线原生策略挖掘与 MT5 只读风控包 | [11 短线/超短线原生策略挖掘方案](11-AlphaRsiX-XAUUSD短线与超短线原生策略挖掘方案.md) | 已落地纯核心 `MicroEventSampler`（M1 + 微结构事件双轨 + Tick 报价失衡/吸收/点差比/扫损）、`MicroTableExporter`（30s～60m E-Ratio + 非对称追踪退出 + 穿透式 Limit 撮合）、`strategy_miner.py`（四元组挖掘机 + 邻域平滑 + Top-5% 极端日剔除 + 正交相关性惩罚）、`slippage_calibrator.py` 与 MT5 协议 v3 只读风控包（`MR_RISK_MULT`/`MR_DIR_BIAS`）；待导入真实 MT5 XAUUSD 双边 Tick 跑首轮真实挖掘与盲测 |

## 4. 下一轮实施顺序

> 详细优先级与分期暂缓策略见 [04 §1.3 实施顺序与优先级总表](04-AlphaRsiX-项目实施与验收方案.md#execution-priority) 与 [10 §3](10-AlphaRsiX-XAUUSD单品种先行与多市场扩展实施方案.md)。

1. **P0-1（已关闭 · 2026-12-14）**：已完成构建修复、工作区清理、研究链路 5 处硬编码消除（`1..N` 品种 + 按需 `fxPairs` + 声明式 `MarketRuleRegistry` + 可插拔 `FeeModel`）、`xauusd-pilot.yaml` 单品种试点配置、L1/L2 极速验证脚本及双语单测；旧 4 品种 `alpha-001.yaml` 逐字节兼容。
2. **P0-2～P0-3 代码侧底座（已关闭 · 2026-12-14）与真实数据贯通（待数据）**：
   * **P0-2 代码侧**：已完成交易日历节假日/提前收市（`MARKET_CLOSED`）、连续 3 根有效 M5 Bar、税费（`taxBps`）与按会话日切计数的带符号跨日融资（含周三三倍隔夜费与 `MISSING_FINANCING`）、`trading_days` 零事件日历接线、简单动量 + 静态时段双基线与四路独立单持仓曲线、`REV-01` 方向无关统一中间价标签（`MID_PRICE_UNIFIED`）、四结论正式判定器（`evaluate_verdict`）及同步分块功效脚本（`power_alpha.py`）。
   * **P0-3 代码侧（极速探索底座）**：已完成纯核心隔离宽表采样器 [BaseFeatureSampler](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/BaseFeatureSampler.java)（通过 `check_sdk.sh` 仅依赖 `common/engine/indicator` 编译与前缀不变性测试）、一次导出全精度宽表 + 预物化 4 视界×双向真实 Tick 标签器 [BaseTableExporter](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/BaseTableExporter.java)（与 `AlphaReplay` 逐笔零差异对账）以及 L1 宽表物化与插件因子脚手架 [factor_harness.py](../../alpharsix-research/alpharsix_research/factors/factor_harness.py)（含 `HOLDOUT` 防火墙、AST 静态安检、3 切点自动未来扰动自检与只追加 `trials_log.jsonl`，单次评估 ~170 ms）；`116` JUnit / `17` Vitest / `28` pytest / 完整 `verify.sh` 全绿。
   * **剩余 P0-2/P0-3 真实数据闭环卡点**：导入合规 `XAUUSD` 原始双边报价并物理封存末 2 月保留区，随后用真实报价跑通 `XAUUSD` 六环节闭环（8 周期回放与三维评分 → 真实结算双语对账 → 真实宽表导出与 L1 探索 → 看板复盘 → 本机 MT5 隔离模拟器护盾与回测存档）。
3. **P0-4（扩展 4 品种家族与盲测闭环）**：补齐 `EURUSD / USDJPY / GBPJPY` 真实双边报价，激活跨品种同步分块重采样与 Holm 校正；逐项核对 S01～S04 与 AT02/09/11，完成服务端逐文件校验后再冻结正式版本申请一次性盲测。独立保留区不得用于调参或修复后的再次验收。
4. **P1～P3（按价值与实测瓶颈分期推进）**：先推进剩余 10 因子与离线受控自进化 MVP（`E01 / E06`）及多市场逐个接入（`E03`）；在真实 Alpha 证实前，暂缓剩余 26 张 `ah.*` 表、旧域 M2～M4 迁库与多租户 OIDC；正式上线或开源前再补齐 `S05 / W01 / O01～O03` 全量压测、WAL 恢复与合规扫描。真实账户、部署或仓库迁移不随文档更新自动执行。

**两份文件的分工**：本文件（08）记录**尚未关闭的差距、待办与下一步动作**；[alpha-p0-acceptance.md](../alpha-p0-acceptance.md) 记录**已完成验证的范围与证据**，是不可修改的历史存档。复核完成后，将新验证结果追加到 `alpha-p0-acceptance.md`（按日期新增节，保留历史失败），然后在本文件中将对应条目标记为已关闭或删除。记录内容包括：工作包、AT 用例、执行人和复核人、输入与代码摘要、命令、预期与实际、首个差异、影响、回退和剩余限制。只在对应证据可复现时关闭该项。

## 双路线训练资料：本轮代码与现场验收分开记录

- **代码追溯**：R03–R05 / R08 / R10–R11 → D01–D04 / S01–S04 → 外部归档、MT5 只读导出、TRAIN 配置与登记、试点及 DEV 快照 → AT03–AT11 → [P0 隔离验收记录](../alpha-p0-acceptance.md)。关闭新 CLI/可选开关即可回退，不更改核心计算、旧接口或 V1 表。
- **现场未关闭**：核实每个来源的留存与用途许可；核实跨冬夏令时的报价、休市和真实成本；让独立登记方签署 TRAIN 正本；实测只读挂载和独立身份；最后才决定是否启动正式盲测。旧盲测分支不作为本轮实现依赖，不用合成结果替代真实验收。
