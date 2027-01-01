# AlphaRsiX Python 自进化工程质量与性能分阶段实施方案

> P0-A/B/C、P1-A 及 P2 已合入 `main`（`38da481`），含两轮隔离 Portable MT5 `Model=4` 闭环和双 Portable 并发池 `1.642x` 实测。P1-B 的审计、回执及有界重试加固也已合入 `main`（`e90e1ca`），隔离 L2/L3 最小工程闭环见下文。逐试验 OOS 快照归属、外部 LLM、长样本 `HOLDOUT` 及 `DEMO_OBSERVE` 人工签发仍待验证。配套 [23 策略版本管理与自进化隔离](23-AlphaRsiX-EA策略版本管理与自进化隔离优化方案.md)、[25 多周期与 AI 双模式](25-AlphaRsiX-多周期多参数与AI双模式自进化研究方案.md)、[整体架构收敛](../architecture-refactoring-plan.md) 和 [全链路整改](22-AlphaRsiX-AlphaRsi全链路整改与闭环实施方案.md)。执行前按 [AGENTS.md](../../AGENTS.md) 和 [PROJECT_STATE.md](../../PROJECT_STATE.md) 核对基线与范围，保持既有规格、实盘隔离和验收门槛。

## 1. 目标、边界与源码证据

目标：不重写现有 Python Sidecar，不扩展成第二套交易系统，使每个候选可追溯、可复现、可安全淘汰，逐步缩短历史回测的反馈周期。维持 Java 控制面、Python 统计/AI 委托与隔离 MT5 执行器的职责边界。代码质量、策略逻辑正确性、真实编译、收益可靠性是独立问题。

现有 `alpharsix-rsi-agent` 采用 src-layout、FastAPI/Pydantic、可插拔 Mutator、确定性量化 analytics、Harness 护栏与 domain；pyproject 已配置 pytest、Ruff、strict mypy，AI 依赖为可选。L1 修改 .set，L2/L3 通过结构化规则和受控模板生成 Slots MQL5 代码，已有词法/AST 风格审计、Critic、Stage-0 预筛与统计门；明确拒绝 HOLDOUT，Core 只读。架构方向正确，不以新增类数量或工具数量作为完成标准。

| 最新基线位置 | 观察 | 工程风险/下一步 |
|---|---|---|
| `agents/orchestrator.py`（约 204 行） | `_LoopSessionState` 是可变的最后一次候选状态；`_compile_stub` 返回委托成功，预筛失败也通过该接口返回；`_eval_stub` 固定返回失败，之后把 REJECTED_GATES 重映射为 AWAITING_MT5_HARNESS | 委托不是编译通过，预筛失败不是编译失败；状态和失败记忆可能误导优化器。若 API 多轮生成，any(awaiting) 与最后候选制品可能不相同；Java 当前传 max_generations=1，不能据此假定多轮 API 安全 |
| `agents/graph.py` | 编译修复循环调用 propose 并丢弃新 hypothesis（`_, source = ...`），只重做静态审计；Critic 仍是旧假设的判定 | 新候选须再次完成完整 Critic/静态审计/先验判定，禁止旧审批传给新 hash |
| `agents/nodes/strategist.py`（约 510 行） | LLM 解析、候选生成、L2/L3 指纹去重、候选比较、降级多类职责；存在宽泛异常捕获 | 重构仅拆明确职责；区分可预期模型失败、业务拒绝、编程缺陷，避免隐式将异常变成正常成功 |
| `agents/mutators/` | L1 调整 .set；L2/L3 确定性模板、静态审计和 SHA-256 | 生成结果需统一契约（完整实际配置、差异、hash、有效参数、审核结果）；校验类型/步长/固定参数/依赖，不直接信任模型文本 |
| `harness/guardrails/mql5_auditor.py`（约 428 行） | 自建 tokenizer + token/表达式分析，对禁止 API、bar shift、价位表达式等审计 | 不是完整 MQL5 编译器或行为证明；优先加反例与模板约束，避免宣称审计通过即可靠 |
| `analytics/optuna_search.py` | PR #46 已改进拒绝态、非有限值和 Pareto 逻辑；当前 L1 以有限参数边界和部分坐标探索 | 历史兼容性待按 23 验收；不得混入过期版本、假成功与不完整实际参数；性能以实际 profiling 为准 |
| Java 协调与 MT5 Tester | Java 发起候选生成并持久化任务/回执，独立 Windows Tester 执行真实编译/真实 Tick | 不将 MT5 实际执行搬进 Python API；只有明确绑定任务、候选、版本和环境的可信回执才能推进状态 |

## 2. P0：候选身份、状态机与真实闭环（先做）

### 工作包 P0-A：先验收最新基线与策略隔离
- 先验证 PR #46 有关的 Java/Python 测试；若已由 AGY 运行，核对实际命令、提交 SHA、退出码和测试范围，避免重复。
- 按 23 号方案先禁止旧 Profile 执行字段覆盖、冻结策略版本/源码依赖/基础 set/参数边界以及数据版本、成本、Harness 策略。
- 每个候选绑定唯一 proposalId/trialId、strategyVersionId、campaignId、generation/attempt、parentTrialId、数据与政策指纹、完整有效 .set/槽位制品 SHA-256；待派发状态持久化，重启不得重算不同候选。
- 不同版本试验隔离；同版本仅兼容历史进入搜索。族级累计试错 N 和独立 HOLDOUT 消耗不可被新版本重置。

### 工作包 P0-B：候选生成、审核、执行的显式状态
提案不强行改既有 REST 路由；以兼容扩展逐步区分如下状态（名称按现有 DTO 适配）：

```text
PROPOSED
 -> REJECTED_PRESCREEN / REJECTED_GUARDRAIL / REJECTED_CRITIC
 -> AWAITING_MT5_HARNESS
 -> DISPATCHED -> COMPILE_SUCCEEDED -> BACKTEST_COMPLETED -> GATES_PASS / REJECTED_GATES
                         \-> FAILED_COMPILE / EXECUTION_ERROR
```

- 在 `agents/orchestrator.py`、`agents/graph.py`、`domain/schemas.py` 和 `api/campaign_ep.py` 先区分 proposal-only 与真实执行的结果。消除把委托编译当成功、把预筛拒绝当编译错误、把“尚未评估”当评估失败的歧义；不得因此产生假的 fitness、失败教训、连续失败计数或预算惩罚。
- Java 既有正式路径单次请求产出一件候选；冻结候选对象并按 candidate hash 绑定每个 trace 状态。多轮 API 若不需要先限制 proposal-only 为单候选，或明确返回每候选 ID/制品和各自审核结果；不得从 any(通过) 取最后一个候选的制品。接口行为变更要有兼容测试。
- 任何反馈触发重新生成（参数、假设或源码 hash 变化），重新走 schema、边界、静态审计、Critic 与预筛；不可复用上次审批，真实编译成功只由真实 Tester 回执给出。
- Java 作为任务状态机/预算/持久化单一所有者，Python 返回经过约束的候选和审核证据。守卫拒绝、无样本、模型不可用、真实编译失败、网路超时、Tester 取消、实际评估不通过分别记录；不因连接恢复重复消费预算或生成新的候选替代旧任务。

### 工作包 P0-C：最小真实历史闭环验收

选择一份已批准的研究 EA（非实盘源码/账号）、一个品种、少量有明确范围的数值参数、有限预算以及经准入的真实 Bid/Ask Tick TRAIN/VALID 区间，先完成一轮，再验证第二轮能否继承候选。确保实际候选值**明显不同于基础 set**。

验收证明：

1. EA 实际加载候选 .set，真实 Model=4、时间范围、手续费、Swap、点差与滑点配置核对通过。
2. 独立 Portable Tester 输出真实编译/回测报告，任务 ID、实际候选 hash、版本 ID 和数据版本一致，不混用正式交易终端。
3. 入库包含每轮完整实际配置、变化字段、父代、失败或通过状态、成本和评估指标。界面在首轮真实结果后展示，不等长期 DEMO。
4. 强制故障用例：丢失制品、错误/迟到/重复回执、重启、超预算、旧版本以及未接通 Tester 均不能误入 PASSED/晋升。
5. 后续独立盲测按现有一次性消耗和人工门禁单独批准；不根据盲测反调参数。真实数据或 Tester 不可用时标记阻塞，不伪造实证。

## 3. P1：Python 工程质量与受控生成

### P1-A：拆分职责并保持行为
- 先冻结 `strategist.py` 的已知样例、固定种子和结果，再提取结构化 LLM adapter（超时/限额/schema 错误）、候选工厂（L1/L2/L3 策略适配）、候选选择（指纹、预筛和多目标评分）、确定性降级策略。可复用现有 Registry、Pydantic schemas 和 analytics，不复制近似实现。
- `graph.py` 保留确定性状态转换，候选创建/验证和执行回执独立；只抽取具有单一职责的函数/对象，不引入第二调度器或额外数据库。
- 预期外部服务失败要有明确错误类别和有界重试；不可吞掉内部 TypeError 或数据协议错误后继续生成错误候选。模型不可用时显示 actual search_engine、是否使用 LLM、失败原因与实际 Token；确定性降级仍须完成同样审核。
- 版本化 prompt、schema、模板和搜索引擎，在候选记录中保存必要指纹/种子与脱敏审计原因；不保存凭据、HOLDOUT 或原始私有数据。现有 23 因子共享 SSOT 保持唯一。

### P1-B：生成代码质量门槛
| 生成类型 | 必做检查 |
|---|---|
| L1 | 参数确实存在于 EA input；区分整数/小数/枚举/布尔支持范围，步长和上下界正确，固定参数和未知字段不变；保存完整实际 .set 而非只保存 delta |
| L2 | 结构化 DSL 允许的字段、操作符、方向、组合条件和边界；拒绝冲突、空/重复、不支持的表达式，确认渲染语义与模板对应 |
| L3 | 仅批准 Slots 的局部出场规则，禁止 Core 及外部逃逸；规则冲突及缺失值场景用明确默认策略或拒绝，不扩大 AI 权限 |
| 通用 | 静态审核、编译、确定性样例测试、Hash 一致性、真实 Tester 及性能/成本压力评估分开标记 |

测试应覆盖：禁止 API、未来 bar/动态 shift、绝对价格、路径越界、转义/未支持语法、异常数值、边界组合、Core 哈希变化、编译错误反馈产生新候选必须重新审核、模板生成快照及真实 MetaEditor 编译。补齐负例而不是一味追求覆盖率；自建审计器不宣称完整 AST 解析或免编译。保持 `Core/` 只读、零真实交易下单、Purge/Embargo 与 HOLDOUT 物理隔离。

2027-01-01 的本地隔离验收记录覆盖 `XAUUSD.s` `M15` 的 `TRAIN_VALID`。训练窗为 2026-12-01 至 12-16，验证窗为 12-18 至 12-28。L2（入场过滤）和 L3（出场规则）各完成一次真实 MetaEditor 编译、Portable Tester `Model=4` 回测和试验回执入库。记录包含候选及报告 SHA-256，两次 `Core/` 哈希均保持一致。OOS 成交数分别为 23 和 12，两次试验均以 `GATE_MIN_TRADES` 拒绝，晋升记录为 0。

故障注入覆盖禁止 API 的静态拒绝、真实 MetaEditor 语法失败回执，以及 Core 清单失配返回 `403`。[Python 审计与重试测试](../../alpharsix-rsi-agent/tests/unit/test_p1b_l2_l3_audit_and_llm_resilience.py)和 [Tester Agent 测试](../../scripts/mt5-tester-agent/test_mt5_tester_agent.py)保留可重复的反例。

验收记录按这两笔试验 ID 查询 OOS 快照均为 0。临时库当时有 45 条归因可用快照，逐笔归属及回执到快照的对应关系仍待核验。外部 LLM 未接入，双模式、重试与降级的验证范围见 [25 §5.2](25-AlphaRsiX-多周期多参数与AI双模式自进化研究方案.md)。

## 4. P2：反馈速度与运行可观测性

### 先测量，后提速

记录候选生成/LLM、编译、数据读取、排队、Tester 回测、报告解析、数据库写入各阶段时长（P50/P95、失败比、每小时完成试验数），另记录 CPU 单核/总负载、内存峰值、SSD IO、并发实例数、Tick 范围与试验预算。真实回测性能与设备 CPU/内存/SSD 和数据量有关；并发收益须实测，不承诺按核心线性加速。不把历史回测提速当作缩短真实市场观察期的理由。

### 优化顺序
1. 复用现有 Stage-0（仅训练期）、敏感参数筛选与历史候选指纹去重，避免明显无效或重复候选进入 Tester；不得利用 HOLDOUT 筛选或让预筛直接等同真实回测。
2. 缓存/去重使用完整版本、全量有效 set、数据区间与版本、成本模型、Tester/MetaEditor 环境、研究政策和有效源码哈希等组成的 key。缓存仅代表相同实验的已验证证据，环境变化即失效；重复/失败样本仍按现行账本纪律记录，不把缓存命中当独立统计样本。
3. 在 P0 稳定、隔离证据成立后，逐级提高 Tester 并发度；每个任务独立工作目录、制品、租约与回执，数据库以唯一 job/trial ID 去重。先少量并发测吞吐与资源瓶颈；限制内存、I/O、Token、排队和最大试验次数。
4. UI/SSE 复用现有状态展示：候选参数产生即显示“待编译/待回测”，首轮真实结果及时更新；显示优化前后可比数值、搜索引擎、生成原因、失败阶段、排队耗时以及剩余预算，不渲染未经验证的“盈利”状态。

## 5. 分工、PR 顺序和测试验收

推荐 AGY 负责按本方案修改业务代码（沿用现有项目上下文），Codex 独立复核 diff、运行有权限的实际编译和定向测试并给出验收证据。若 AGY 已具备真实测试环境也可先自测；不得让两个 Agent 同时修改同一核心模块。执行环境的 Maven、Python、Windows MetaEditor/Tester 能力各自实际核对，不仅凭工具名称推断。是否合并、迁移、部署按用户当次授权，未通过测试不写为验证通过。

| PR | 交付 | 验收/退出条件 |
|---|---|---|
| 1 / P0-A | 基线验证及策略身份/冻结缺陷止血（配合 23） | 版本隔离、冻结、缺失与重启反例，PR #46 测试状态有凭据 |
| 2 / P0-B | 生成与真实执行状态分离、候选审核/回执绑定 | 新候选重审、预筛/待执行不误作编译或回测失败，多轮候选一致性及重复回执反例 |
| 3 / P0-C | 真实最小历史闭环 | 实际配置、数据、原始报告、入库和下一轮继承可联合核对；未具备运行环境则明确阻塞 |
| 4 / P1-A | 结构化响应、候选生成、选择/降级职责收敛 | 固定夹具行为等价，成功/超时/协议错误/预算路径明确 |
| 5 / P1-B | 受控模板与审计反例、真实编译门槛 | 参数、规则、Core、静态审计到真实编译连续证据；不降低红线 |
| 6 / P2 | 基于 profiling 的缓存、并发与可观测性迭代 | 同等语义下对比吞吐/资源/失败率，重复、取消、重启和缓存失效正确 |

定向命令示例（目录及测试文件名执行前核对）：

```bash
cd alpharsix-rsi-agent
uv run pytest tests/unit/test_factor_mining_and_closure.py tests/unit/test_dual_loop_optuna.py
uv run ruff check
uv run mypy src
```

Java 相关证据可先执行 `AlphaRsiServiceTest`、`AlphaRsiControllerTest`，持久化验证 `AlphaRsiStorePgIT`；随后按 AGENTS 对核心、控制面、Python/MQL5/迁移变更的要求升级测试。保留独立 Tester Agent 测试和真实 Windows 验收的区分，不为节省费用自动开启收费 CI，也不因耗时短缺将未运行测试当通过。

每个 PR 写清基线、实际改动、命令与退出码、验证范围、未验证项、风险与回退。初始阶段务必优先观察一个真实候选的完整证据链，而不是承诺数月后才看到参数，亦不承诺参数一定更盈利。
