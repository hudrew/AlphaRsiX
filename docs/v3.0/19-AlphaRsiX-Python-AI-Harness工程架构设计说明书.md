# AlphaRsiX Python AI Harness 工程架构设计说明书

> 文档编号：`docs/v3.0/19-AlphaRsiX-Python-AI-Harness工程架构设计说明书.md`\
> 服务名称：`alpharsix-rsi-agent`（独立 Python 3.12 协处理工程，位于仓库根目录 `alpharsix-rsi-agent/`）\
> 状态：**设计提案 v1.0（待评审与变更确认）** · 日期：2026-12-20\
> 上游依赖：[18 α-Rsi 总体架构与 Phase 1 规格说明书](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md) · [AGENTS.md](../../AGENTS.md)

---

## 1. 设计哲学：把“概率模型”关进“确定性工程笼子”

在量化策略生成场景中，直接写几段 LangChain Prompt 让大模型调参或写 `.mq5` 代码是不可持续、不可复现且极易过拟合的。本工程遵循 **AI Harness Engineering（智能体驾驭工程）** 原则，构建一套**可持续演进、可离线回放、可严格单测**的 Python 工程架构：

1. **计算与推理严格分离（Deterministic Compute vs. Probabilistic Reasoning）**：
   - 所有统计计算、分桶热力图、WFA 切分、Bootstrap 显著性检验、参数高原扰动、Fitness 打分，**100% 由确定性 Python 数学模块执行**；
   - LLM 只负责**读取确定性工具产出的结构化证据 → 提出可证伪假设 → 生成受限 Schema/插槽改动 → 总结失败教训**。
2. **契约先行（Schema-First & Typed State）**：
   - 所有 Agent 输入、输出、工具参数、进化记忆与回调报文全部使用 **Pydantic v2** 强类型模型，通过 `with_structured_output` 强制结构化输出，杜绝自由文本解析脆弱性。
3. **四层 Harness 可插拔与独立测试**：
   - 每一层 Harness（Context / Guardrail / Eval / Loop）都是独立可替换的协议接口（Python `Protocol`），支持在无 LLM、无真实 MT5 环境下使用 Mock LLM + Fixture 数据跑通全链路单元测试与回归门禁。
4. **演进友好（L1 → L2 → L3 平滑升级）**：
   - 通过策略生成器插件接口（`StrategyMutator`）隔离不同进化层级（L1 `.set` 参数、L2 DSL 模板装配、L3 受限 `.mq5` 插槽函数），新增因子或新进化层级无需重写编排主干。

---

## 2. 技术栈选型与版本基线

| 领域 | 选型 | 选型理由 |
| :--- | :--- | :--- |
| **运行时与包管理** | Python `3.12+` + `uv` (`pyproject.toml` + `uv.lock`) | 极速确定性锁依赖，兼容 Windows 本机与 Linux Docker |
| **Web / 内部协议层** | `FastAPI` + `uvicorn` + `sse-starlette` | 原生异步、OpenAPI 自动生成、与 Java 后端 REST/SSE 无缝对接 |
| **AI Agent 编排层** | `langchain-core` + `langgraph` + `langchain-openai`（兼容 DeepSeek/DashScope/OpenRouter/Ollama） | LangGraph 原生支持有状态循环图（Cyclic Graph）、Checkpoint 持久化、人工中断（Interrupt）与重试回溯 |
| **类型与配置管理** | `pydantic >= 2.9` + `pydantic-settings` | 强类型校验、环境变量映射、JSON Schema 导出 |
| **量化统计与寻优** | `polars` / `pandas` + `numpy` + `scipy` + `optuna` + `scikit-learn` | 确定性分桶归因、树模型特征重要性、贝叶斯参数寻优、Bootstrap 检验 |
| **可观测性与审计** | `structlog` + 自建 `TraceRecorder`（可选接 LangSmith / Langfuse） | 每次 LLM 调用记录 `input_hash`、Prompt 版本、Token 消耗、耗时与结构化输出，满足 `AGENTS.md` 哈希复现要求 |
| **质量门禁** | `ruff`（Lint/Format）+ `mypy --strict` + `pytest` + `pytest-asyncio` | 强制静态类型检查与自动化回归 |

---

## 3. 工程目录结构（Clean Architecture 分层）

```text
alpharsix-rsi-agent/
├── pyproject.toml                  # uv 依赖、ruff/mypy/pytest 统一配置
├── uv.lock
├── Dockerfile                      # 多阶段构建（支持 docker-compose profile: rsi）
├── .env.example
├── src/
│   └── alpharsix_rsi/
│       ├── __init__.py
│       ├── main.py                 # FastAPI 入口与生命周期管理
│       ├── config.py               # Pydantic Settings（模型路由、预算上限、安全红线开关）
│       │
│       ├── domain/                 # [纯领域层：零框架依赖，可被所有层引用]
│       │   ├── schemas/
│       │   │   ├── snapshot.py     # FeatureSnapshot 契约（对齐 18 号文档 §4.2）
│       │   │   ├── attribution.py  # 归因摘要、分桶热力图、实盘滑点偏差模型
│       │   │   ├── hypothesis.py   # Agent 结构化假设单（HypothesisSpec）
│       │   │   ├── mutation.py     # 策略变异产物体（SetPatch / DslSpec / SlotCodePatch）
│       │   │   ├── evaluation.py   # 回测指标、WFA 折结果、裁判门 verdict、FitnessScore
│       │   │   └── memory.py       # 进化记忆条目（EvolutionLesson）
│       │   ├── policies.py         # 不可变红线常量（最小 OOS 笔数、最大参数自由度、禁用模式）
│       │   └── exceptions.py       # 领域异常（GuardrailViolation, HoldoutAccessDenied 等）
│       │
│       ├── analytics/              # [确定性量化统计引擎：零 LLM 依赖]
│       │   ├── loader.py           # 快照加载与严格数据角色隔离（物理拒绝 HOLDOUT）
│       │   ├── bucketing.py        # 1D/2D 因子分桶与热力图计算（Wilson CI / 样本量掩码）
│       │   ├── drift.py            # 实盘 vs 回测摩擦/滑点/胜率归因对比
│       │   ├── importance.py       # 决策树/浅层规则挖掘（发现高期望组合区间）
│       │   └── optuna_search.py    # Phase 2: 贝叶斯参数寻优（配合参数高原目标函数）
│       │
│       ├── harness/                # [四层 AI Harness 核心脚手架]
│       │   ├── context/            # Layer 1: 上下文与工具约束
│       │   │   ├── builder.py      # 上下文压缩与预算裁剪（防 Context Rot）
│       │   │   ├── holdout_guard.py# 数据访问防火墙（校验 dataset_role != HOLDOUT）
│       │   │   └── tools.py        # 暴露给 Agent 的受限确定性 LangChain Tools
│       │   ├── guardrails/         # Layer 2: 生成规范与静态审计
│       │   │   ├── hypothesis_gate.py # 校验假设单字段完整性与可证伪性
│       │   │   ├── mql5_auditor.py # MQL5 静态审计器（查未来函数/DLL/绝对价位/死循环）
│       │   │   ├── slot_boundary.py# 校验修改仅落在 Slots/ 目录，Core/ SHA-256 未变更
│       │   │   └── param_dof.py    # 参数自由度检查（单次改动变量数 & 总有效参数数约束）
│       │   ├── verification/       # Layer 3: 执行与硬性裁判门
│       │   │   ├── mt5_gateway.py  # 调用 Java 后端派发 MT5 编译/回测作业并轮询结果
│       │   │   ├── gates.py        # 四道硬闸门（静态/显著性/WFA衰减/滑点与参数高原）
│       │   │   └── fitness.py      # 复合适应度函数（含多重检验 N 次惩罚）
│       │   └── orchestration/      # Layer 4: 循环控制、状态持久化与记忆
│       │       ├── budget.py       # Token/耗时/代数熔断器与 Early Stopping 判定
│       │       ├── memory_store.py # 进化记忆库（检索历史失败教训 + 防止重复假设）
│       │       └── trace.py        # 全链路 Input/Output Hash 审计记录
│       │
│       ├── agents/                 # [LangGraph 多角色认知编排层]
│       │   ├── llm_factory.py      # 多模型路由（按角色配置不同模型 + 超时降级 + Mock 模式）
│       │   ├── prompts/            # 版本化 Jinja2/Markdown Prompt 模板（含版本号哈希）
│       │   │   ├── analyst_v1.md
│       │   │   ├── strategist_v1.md
│       │   │   ├── critic_v1.md
│       │   │   └── reflector_v1.md
│       │   ├── nodes/              # LangGraph 节点实现
│       │   │   ├── analyst.py      # 归因分析节点（调用 analytics 工具）
│       │   │   ├── strategist.py   # 假设生成与策略变异节点（L1/L2/L3 Mutator）
│       │   │   ├── critic.py       # 红队审查节点（拦截过拟合与伪规律）
│       │   │   ├── executor.py     # 调用 Layer 3 Harness 触发编译与回测
│       │   │   └── reflector.py    # 失败/成功归因反思并写入 EvolutionMemory
│       │   ├── mutators/           # 可插拔策略生成器（开闭原则）
│       │   │   ├── base.py         # StrategyMutator Protocol
│       │   │   ├── l1_set_mutator.py   # 修改 .set 参数
│       │   │   ├── l2_dsl_mutator.py   # JSON DSL -> 确定性 Jinja2 渲染 .mqh
│       │   │   └── l3_slot_mutator.py  # 受限 .mqh 函数体生成
│       │   └── graph.py            # LangGraph StateGraph 拓扑组装与 Checkpointer
│       │
│       └── api/                    # [FastAPI 路由层：仅做校验与委派]
│           ├── router.py
│           ├── attribution_ep.py   # /internal/rsi/attribution/**
│           ├── campaign_ep.py      # /internal/rsi/campaigns/**
│           └── health_ep.py        # /internal/rsi/health
│
└── tests/
    ├── fixtures/                   # 合成快照、合法/恶意 .mq5 样本（含未来函数反例）
    ├── unit/
    │   ├── test_mql5_auditor.py    # 100% 拦截未来函数/DLL/绝对价位硬编码
    │   ├── test_gates_fitness.py   # WFA 衰减、孤峰、样本不足、多重检验惩罚测试
    │   └── test_holdout_guard.py   # 盲测集隔离反例测试
    ├── integration/
    │   └── test_langgraph_mock.py  # Mock LLM + Stub MT5 Worker 跑通完整 3 代自进化闭环
    └── evals/                      # AI Harness 自身离线评测集（Prompt 变更回归门禁）
```

---

## 4. LangGraph 状态机与双环自进化编排设计

为了避免 Agent 在“编译报错”与“策略进化”之间混淆，LangGraph 状态机显式拆分**编译自愈内环**与**策略进化外环**：

```mermaid
stateDiagram-v2
    [*] --> LoadContext: "Layer 1: 加载归因摘要 + 历史教训 (隔离 HOLDOUT)"
    LoadContext --> AnalystNode: "统计工具发现异常/盈利区间"
    AnalystNode --> StrategistNode: "生成 HypothesisSpec + L1/L2/L3 改动"
    StrategistNode --> GuardrailGate: "Layer 2: 静态审计 + Slot边界 + 自由度校验"
    GuardrailGate --> StrategistNode: "静态拦截 (带违规详情重试, <= 3次)"
    GuardrailGate --> CriticNode: "静态通过"
    CriticNode --> StrategistNode: "红队否决 (疑似过拟合/非平稳因子)"
    CriticNode --> CompileBacktest: "红队放行 -> Layer 3: 派发 MT5 编译与回测"
    CompileBacktest --> StrategistNode: "编译报错内环自愈 (带 metaeditor 日志, <= 3次)"
    CompileBacktest --> EvalGate: "回测完成 -> WFA / 压力测试 / 参数高原 / Fitness"
    EvalGate --> ReflectorNode: "生成结构化复盘 (Pass / Reject 原因)"
    ReflectorNode --> SaveMemory: "Layer 4: 写入不可擦除 trials_log + 进化记忆"
    SaveMemory --> BudgetCheck: "检查预算 / 最大代数 / 连续无提升早停"
    BudgetCheck --> LoadContext: "继续下一代进化"
    BudgetCheck --> [*]: "达到终止条件 -> 产出冠军候选报告 (待人工审批)"
```

### 4.1 LangGraph 核心状态对象（`EvolutionGraphState`）

```python
class EvolutionGraphState(TypedDict):
    campaign_id: str
    evolution_level: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"]
    generation: int
    max_generations: int
    consecutive_no_improve: int
    total_trials_n: int                      # 用于多重检验惩罚（Deflated Sharpe）
    best_fitness_score: float
    best_trial_id: str | None

    # 当前代上下文（严格压缩，防 Context Rot）
    attribution_brief: dict[str, Any]
    retrieved_lessons: list[dict[str, Any]]
    current_hypothesis: dict[str, Any] | None
    current_mutation: dict[str, Any] | None

    # 护栏与内环自愈计数
    guardrail_retries: int                   # 上限 3
    compile_retries: int                     # 上限 3
    last_error_feedback: str | None

    # 当前代验证结果
    current_eval_verdict: dict[str, Any] | None
    token_usage_total: int
    status: Literal["RUNNING", "COMPLETED", "EARLY_STOPPED", "BUDGET_EXCEEDED", "FAILED"]
```

---

## 5. 四层 Harness 核心算法与硬性规则规范

### 5.1 Layer 2：MQL5 静态审计与动态因果校验（`mql5_auditor.py`）红线清单
在任何 `.mqh` / `.mq5` 代码送往 `metaeditor64.exe` 之前，必须先**去注释并基于多行词法/AST（如 `tree-sitter-cpp`）**执行全量扫描（禁止仅靠单行正则，防止换行或 `#define` 宏拼接绕过），100% 通过以下检查：
- **禁止 DLL 与外部逃逸**：拦截 `#import "*.dll"`、`WebRequest`、`ShellExecute`、`FileDelete` 等危险调用。
- **禁止下单函数越权**：`Slots/` 目录下严禁出现 `OrderSend`、`CTrade::Buy/Sell/PositionClose`（下单执行权完全锁死在只读 `Core/`）。
- **未来函数与未闭合 Bar（`shift = 0`）拦截**：除拦截 `iClose/iHigh/iLow/iOpen/CopyBuffer` 负数偏移外，**严禁在入场/出场规则中读取 `shift = 0` 的未闭合当前 Bar 价格/指标，以及 `iHighest`/`iLowest` 包含 `start = 0`**；同时拦截指标循环中读取未来索引的写法。
- **非平稳绝对价位硬编码拦截**：AST 检测在条件判断中将 `Bid / Ask / Close` 与具体绝对价格常量（如 `> 3500`、`== 3600`）做比较的规则，直接打回并提示改用 ATR 归一化特征。
- **Core 完整性校验**：校验 `Core/` 目录下所有文件 SHA-256 与战役启动时快照完全一致。
- **动态因果扰动自检（Causal Perturbation Check，L2/L3 必跑）**：在验证集尾部截断点 $T$ 之后注入极端异常 Tick 重跑策略，断言 $t \le T$ 的全部历史信号与特征快照逐笔一致，任何偏差立即淘汰。

### 5.2 Layer 3：漏斗式硬性裁判门（`gates.py`）与复合适应度函数（`fitness.py`）

为兼顾真实 Tick（`Model=4`）回测吞吐与防过拟合精度，Layer 3 采用**三阶段漏斗式分层评测（Cascaded Funnel）**：先跑单次 IS/VALID 粗筛（未过样本量与正期望直接淘汰），通过后再跑 WFA + 滑点压力测试，**仅对刷新 `best_fitness_score` 或进入 Top-K 的候选**触发参数高原邻域回测与蒙特卡洛体检。候选策略必须**全部通过**以下硬闸门，否则 `verdict = REJECTED` 并记录具体 `reject_code`：
1. **样本显著性与去极值期望门（`GATE_MIN_TRADES` / `GATE_TRIMMED_EXPECTANCY`）**：验证区（VALID / WFA OOS）有效成交笔数 $\ge 100$（可按品种/周期配置）；且**剔除盈利最大的前 2%（或 Top 3）离群单后，OOS 净期望仍须 $> 0$**（杜绝靠单次黑天鹅行情撑起指标的伪冠军）。
2. **WFA 样本外衰减门（`GATE_WFA_DECAY`）**：WFA 各折与 IS/VALID 切分须保留持仓隔断期（`embargo_sec`），所有 WFA 滚动验证折中盈利折占比 $\ge 60\%$，且 `OOS_Expectancy / IS_Expectancy >= 0.50`。
3. **滑点与点差压力门（`GATE_STRESS_COST`）**：叠加实盘校准的佣金、隔夜库存费（Swap）及压力滑点/点差扰动后，OOS 净期望仍 $> 0$ 且 `Profit Factor >= 1.15`。
4. **参数高原门（`GATE_PLATEAU`，Top-K 触发）**：对本代修改的核心数值参数做 $\pm 10\%$ 邻域扰动回测（多参数时采用 4–6 点拉丁超立方/随机方向抽样控制耗时），邻域平均 Fitness 不得低于中心点 Fitness 的 `70%`，且不得出现单侧悬崖亏损。
5. **策略去相关与蒙特卡洛体检（Phase 2–3 晋升必检）**：
   - **收益去相关惩罚**：与同一品种现役已上线策略的小时/日收益序列相关系数 $\rho > 0.70$ 时施加惩罚或拒收，鼓励分五态互补策略矩阵；
   - **蒙特卡洛路径重排**：对冠军候选 OOS 交易序列执行 1,000 次块状 Bootstrap 顺序重排 + 5% 随机漏单注入，输出 **DD95 / DD99 最大回撤、触及日亏熔断概率与推荐单笔风险仓位上限**。

**复合适应度评分（Fitness Score）参考公式**：
$$\text{Fitness} = \text{RiskAdj}_{\text{OOS}} \times \min(\text{PF}_{\text{OOS}}, 3.0) \times \text{Stability}_{\text{WFA}} \times \text{Penalty}_{\text{DD}} \times \text{Penalty}_{\text{Corr}} \times \text{Penalty}_{\text{Trials}}(N_{\text{cum}})$$
其中 $\text{RiskAdj}_{\text{OOS}}$ 结合 $\text{Calmar}_{\text{OOS}}$ 与净值路径平滑度（Ulcer Index / $R^2$ / CVaR95）；$\text{Penalty}_{\text{Trials}}(N_{\text{cum}}) = \frac{1}{1 + \alpha \cdot \ln(\max(1, N_{\text{cum}}))}$ 使用**同一 EA 跨战役累计试错总数 $N_{\text{cum}}$**（`profile_cumulative_trials_n`），防止跨战役归零刷奖。

### 5.3 Layer 4：进化记忆与防死循环机制
- **语义去重**：新生成的 `HypothesisSpec` 计算特征指纹与向量相似度，若与历史已失败假设高度重复（且未改变前提条件），直接由 Critic 驳回并要求换方向探索。
- **熔断与早停**：支持配置 `max_generations`（默认 20）、`max_total_tokens`、`max_wall_time_min` 及 `early_stop_patience`（连续 5 代无 OOS Fitness 提升则自动收敛结束）。

---

## 6. 与 Java 后端的通信与部署规范

1. **鉴权与网络隔离**：Python 服务默认仅绑定 `127.0.0.1:8095`，通过共享内部 Token（`X-Internal-Service-Token`）与 Java 后端通信，不直接暴露给浏览器或公网。
2. **双模式运行支持**：
   - **本机开发/低延迟模式**：直接在 Windows 本机通过 `uv run uvicorn alpharsix_rsi.main:app --host 127.0.0.1 --port 8095` 运行；
   - **容器化模式**：作为可选服务写入 `docker-compose.yml`（`profiles: ["rsi"]`），通过环境变量复用 `DASHSCOPE_API_KEY` / `DEEPSEEK_API_KEY` / `OPENAI_API_KEY` / `OLLAMA_BASE_URL`。
3. **优雅降级**：若 Python 服务未启动或 LLM 超时，Java 后端 `α-Rsi` 模块的**确定性归因看板（Phase 1 基础图表）与历史档案查看**仍可降级可用，前端明确提示“AI Harness 离线”，严格遵守 `AGENTS.md` “一次失败不能显示绿色旧状态”的原则。
