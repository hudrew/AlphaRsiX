# AlphaRsiX 路线 A 实施方案（多品种可持续盈利因子挖掘与受控迭代）

> **目标定位**：在不推倒 AlphaRsiX 现有 Java 25 零装箱内核、编译期因果隔离、150 条兼容路由及安全红线的前提下，通过**原位增量演进 + 轻量级开源组件/方法论吸收**，在 **7～12 个 AI 辅助工作日**内将系统升级为具备**“多品种高收益/稳定盈利因子持续挖掘 → 受控自进化 → 归因诊断 → 组合风控”**全闭环能力的量化研发平台。  
> **红线基准**：严格遵循 [AGENTS.md](../../AGENTS.md)、[05 工程目录与重构边界](../../docs/v3.0/05-AlphaRsiX-工程目录与重构边界.md)、[09 受控自进化方案](../../docs/v3.0/09-AlphaRsiX-受控自进化研究与自适应策略方案.md) 与 [11 短线/超短线原生策略挖掘方案](../../docs/v3.0/11-AlphaRsiX-XAUUSD短线与超短线原生策略挖掘方案.md)。

---

## 0. 当前交付状态

本文是增量实施方案，不替代生效规格或真实验收。各阶段的编号只适用于路线 A；不等同于 09 号文档中的在线路由阶段。

| 阶段 | 当前证据 | 尚未验收 |
|---|---|---|
| 1 | 独立改动通过 L1：204 通过、1 跳过；L2：127 项 JUnit、独立 SDK 与前缀不变性检查通过。覆盖列式路径与原算法的合成逐笔一致、跨品种未来扰动、滑点分桶和成本拒绝。 | 真实四品种一年宽表 500 ms 目标尚未实测；当前已加速 Parquet 标签读取、内置原型筛选/邻域和 E-Ratio 数值裁剪；通用插件、因果自检及冻结统计仍走原有路径。 |
| 2 | 已接通受限公式、mock/遗传离线多代、审计账本、双基线、DSR 与只读组合输出。1,000 次合成噪声试错完整入账，模拟提案请求不携带任何报价或样本。L1 为 258 通过、1 跳过；L2 为 127 项 JUnit 与独立 SDK 检查通过。见[离线命令](../../alpharsix-research/README.md#route-a-review-only-dsl-evolution)。 | 当前提供单轮预登记的 TRAIN 内部前向验证窗口；真实多品种签名数据/成本、连续滚动折、静态人工复核及独立盲测仍未验收。外部 LLM 只做了模拟测试。 |
| 3 | 只读回测 What-If 与归档组合分析已接通，14 项定向 Java、55 项 Vitest 和生产构建通过；旧路由及 MT5 控制门禁不变。 | 入口要求明确 USD、逐笔 UTC 时间和可核对的已实现收益；旧报告缺失这些证据时禁止假定。未部署。 |
| 4 | 全局抽屉已接入图表、实时矩阵、已完成回测与已授权开发试验；新增脱敏只读工具和已闭合 K 线标注。定向 AI/权限测试及生产前端构建通过。 | 不对接保留区、交易指令或任意文件。真实模型接口和部署未验证；沿用 ECharts，不引入新图表库。 |

**性能验收口径。** 对固定哈希的四品种完整一年宽表，使用同一机器、视界、因素、样本和结算统计口径，记录行数、缓存冷热、旧/新中位数与 P95、逐笔一致检查。500 ms 以预热后完整单次评估为目标；仅列读取、仅信号核和小样测试不得替代。报价不足或性能未达标要明确记录，不得跳过因果检查、减少样本或改变统计规则来过线。首轮同机微基准用 96,000 行合成标签、5 次预热后测量比较单视界读取及建索引，同键投影数值一致；中位数约 335.4 ms → 70.8 ms。该值不含特征计算、逐点因果自检或全量统计，不能作为 500 ms 达标证据。

**盈利验收口径。** 软件门禁通过不等于找到稳定盈利因子。只有经独立准入的双边 Tick、可核验的券商成本、冻结的训练参数和独立样本外证据，才可支持进一步评审；合成数据仅验证流程。实盘控制与自动交易不属本次交付。

**PR #15 整改口径。** Windows/WSL 共用检出时，Shell、Python 和受 SHA-256 保护的文本夹具保持 LF。已有工作区若仍显示 CRLF，请用 `git ls-files --eol '*.sh'` 先检查；保留未提交改动，再使用干净检出验证，不必修改全局 Git 设置。离线 LLM 提案超时默认 15 秒，可通过 `ALPHARSIX_LLM_TIMEOUT_SEC` 设为有限的 1–60 秒；不改变在线 Copilot 超时。外发父代及最近四条同家族尝试仅允许重新生成的白名单 DSL、方向和枚举标签，不传行情、收益、样本数、路径、日期、ID 或验证区数据。旧 MT5 HTML/XML 继续要求规范化后才可参与分析。

**DSL 微基准（PR #15 整改）。** 同一台 Windows 主机的 WSL2/Python 3.12，使用 `python alpharsix-research/benchmarks/benchmark_formula_dsl.py` 对比 `b9c1a8d`。固定随机种子，100,000 行合成特征（4 品种交错），窗口 64。预热先做逐点一致与 AST 指纹校验，再交替测量新旧各 5 次。

| 公式 | 中位耗时，优化前 → 后 | P95，优化前 → 后 | 中位倍数 |
|---|---:|---:|---:|
| `ts_zscore` | 7953.8 → 281.4 ms | 8460.5 → 328.0 ms | 28.26× |
| `ts_max` | 249.6 → 111.9 ms | 258.5 → 114.1 ms | 2.23× |
| `ts_mean` | 300.8 → 163.5 ms | 311.2 → 174.6 ms | 1.84× |

仅计公式执行（含分组和排序），不含 Parquet、成本判断或完整评估，不能用来证明真实四品种整链路 500 ms 达标。滚动极值用单调队列，均值与方差只对当前及过去样本累积；极端溢出边界保留旧精确路径。时序秩和有限窗 EMA 的计算口径保持不变。

## 1. 总体架构与模块边界（严格零污染）

路线 A 保持六大 Maven 模块与三大工作区目录不变，按职责拆为 **Alpha 隔离研究（主战场）**、**MT5 归因与组合风控（靶场护盾）** 和 **前台工作台与 AI Copilot（指挥舱）** 三条隔离泳道：

```mermaid
flowchart TB
    subgraph Research["泳道 A：Alpha 隔离研究（主战场 · 严禁触碰实盘/HOLDOUT）"]
        R1["阶段 1：宽表向量化 + 跨品种上下文<br/>PyArrow Compute / 可选 Polars + Cross-Symbol Context"]
        R2["阶段 2A：语义受限公式 DSL<br/>formula_dsl.py (DOF<=4, AST白名单, 3切点扰动自检)"]
        R3["阶段 2B：RD-Agent / VST 风格受控进化<br/>evolve.py (LLM提案 → 不可变评判器 → 反思RAG → MAB调度)"]
        R4["阶段 2C：多因子正交合成器<br/>portfolio_combiner.py (相关性<0.5, Inverse-Vol, DSR惩罚)"]
        R1 --> R2 --> R3 --> R4
    end

    subgraph Gate["人工审批与冻结门禁（唯一合法通道）"]
        G1["人工复核经济学逻辑 + Java双语复核 + 一次性HOLDOUT盲测"]
    end

    subgraph MT5["泳道 B：MT5 归因与组合风控（独立业务域）"]
        M1["阶段 3A：What-If 交互式过滤重算<br/>Mt5BacktestDiagnosticExtractor + REST API"]
        M2["阶段 3B：多 Magic 组合相关性与叠加回撤<br/>反哺 mt5-strategies.yaml 与协议 v3 MR_RISK_MULT"]
        M1 --> M2
    end

    subgraph UI["泳道 C：前台工作台与 AI Copilot（全局指挥舱）"]
        U1["阶段 4A：OpenBB 式上下文 AI Copilot<br/>useCopilotContextStore + LangChain4j @Tool"]
        U2["阶段 4B：图表局部增强（按需）<br/>TradingView Lightweight Charts 叠加扫损/信号"]
    end

    R4 -.->|"仅产出冠军档案与审计报告"| Gate
    Gate -.->|"人工签发版本"| MT5
    Research -.->|"脱敏只读摘要(禁HOLDOUT)"| UI
    MT5 --> UI
```

> [!IMPORTANT]
> **四条不可突破的工程红线**
> 1. `alpharsix-common` 保持零非测试依赖；`alpharsix-engine` 与 `alpharsix-indicator` **绝对不改**、仅依赖 `common`；`check_sdk.sh` 与 `PrefixInvarianceTest` 必须持续全绿。
> 2. 离线构建零破坏：`alpharsix-research` 需维持 `UV_OFFLINE=1` 可运行（优先基于现有 `pyarrow==20.0.0` 的 `pyarrow.compute` C++ 向量化实现零新增依赖，仅在确认更新离线锁文件与镜像缓存时引入 `polars`）；`alpharsix-web` 维持零 CDN 构建。
> 3. **不可变评判器（Immutable Judge）**：进化提案器只输出受限 DSL 表达式或参数元组，**严禁**修改 `factor_harness.py`、`strategy_miner.py`、`statistics_alpha.py`、`AlphaSettlement` 或读取 `HOLDOUT` 分区。
> 4. **零自动改实盘**：所有进化结果与 What-If 建议均带 `disposition: HUMAN_REVIEW_ONLY`，绝不绕过人工审批与 `MICRO HALT` 护盾。

---

## 2. 分阶段详细实施蓝图

### 阶段 1：宽表向量化加速与跨品种上下文底座（预估：1 ～ 2 天）

**目标**：解决多品种、长周期（6～12 个月）真实 Tick 宽表下的 Python 评测性能瓶颈，并提供可检验的跨品种同步特征；信噪比由验证数据确认。

#### 1.1 改动范围与精确落点
| 文件路径 | 改动类型 | 具体设计 |
|---|---|---|
| [factor_harness.py](../../alpharsix-research/alpharsix_research/factors/factor_harness.py) | 性能优化 | 保留 `materialize_wide_tables` 与现有对外函数签名；新增列式批处理读取路径（使用 `pyarrow.parquet` + `pyarrow.compute` 向量化计算，将逐行 `dict` 遍历替换为 Arrow 列视图），单次 4 品种 1 年期宽表评估压至 **< 500 ms**。 |
| [strategy_miner.py](../../alpharsix-research/alpharsix_research/factors/strategy_miner.py) | 性能优化 | 将 4 大微结构原型家族的筛选、邻域平滑（±15% 扰动）与 E-Ratio 计算向量化；保持与现有单测和输出 JSON 契约完全兼容。 |
| `alpharsix-research/alpharsix_research/factors/cross_symbol_context.py` | **新增模块** | **严格因果跨品种特征对齐器**：按 `signal_available_ms` 仅做向前（backward-asof，禁未来对齐）同步，生成跨品种特征列：美元指数代理同步方向（`usd_sync_align`）、跨品种相对波动分位差（`rel_vol_pct_diff`）、黄金-日元/欧元领滞动量差（`xau_vs_fx_ret_spread`）、跨品种 `HALT` 传染标志（`peer_halt_active`）。 |
| [slippage_calibrator.py](../../alpharsix-research/alpharsix_research/evaluation/slippage_calibrator.py) | 增量增强 | 支持将本机 MT5 实盘/仿真成交日志的真实滑点分布，按盘口（Asia/London/NY/Rollover）与波动分位导出标准 `calibration.json`，直接注入 `strategy_miner.py` 与 `evolve.py` 压力成本门槛。 |

#### 1.2 验收标准与回退点
* **验收**：新增 `test_cross_symbol_context.py`（包含跨品种未来时间戳泄露反例，必须 100% 被 `causal_perturbation_check` 拦截）；向量化路径与原行式路径在合成样例上产出**逐笔数值一致**；`UV_OFFLINE=1 bash alpharsix-research/tools/verify.sh l1` 全绿。
* **回退点**：`cross_symbol_context` 为可选宽表增强步骤，关闭开关即回退原单品种宽表流程，零影响 Java 端。

---

### 阶段 2：AI 因子挖掘与受控自进化闭环（核心产出，预估：4 ～ 6 天）

**目标**：将当前仅为 5 点 ADX 网格扫描的 [evolve.py](../../alpharsix-research/alpharsix_research/factors/evolve.py)，升级为融合 **PandaFactor 表达式 DSL + Microsoft RD-Agent(Q) 提案/反思闭环 + PandaAI VST 强 Schema 审计 + 多因子正交组合** 的可控 Alpha 工厂。

#### 2.1 四大核心模块设计

1. **语义受限公式 DSL（`alpharsix-research/alpharsix_research/factors/formula_dsl.py`，新增）**
   * **白名单算子空间**（严格因果、禁止全局标准化与负向 `shift`）：
     * 时序算子：`delay(x, k)`、`ts_mean(x, w)`、`ts_std(x, w)`、`ts_zscore(x, w)`、`ts_rank(x, w)`、`ts_max(x, w)`、`ts_min(x, w)`、`delta(x, k)`、`ema(x, w)`（全部强制 `w >= 2, k >= 1`，仅使用 `[t-w+1 .. t]`）。
     * 截面/组合与门控算子：`clip(x, lo, hi)`、`sign(x)`、`abs(x)`、`safe_div(a, b)`、`gate(cond, expr)`、`and_mask(c1, c2)`。
   * **反过拟合硬约束（解析期即拦截）**：
     * 表达式 AST 深度 `<= 4`，叶子数值常量自由度（DOF）`<= 4`；
     * 编译期静态白名单校验（复用 [research_contracts.py](../../alpharsix-research/alpharsix_research/research_contracts.py)）+ 运行期强制过 **3 切点未来扰动自检**（`require_cutpoints=True`）。
   * **确定性因子指纹**：对规范化 AST 计算 `SHA-256`（`factor_ast_hash`），去重等价变形公式，防止刷试错预算。

2. **VST 强 Schema 提案与反思协议（`alpharsix-research/alpharsix_research/factors/evolution_protocol.py`，新增）**
   * 借鉴 PandaAI VST，禁止 Agent 之间传自由文本；每轮进化强制产出结构化数据包：
     * `ProposalPacket`：`campaign_id`、`generation`、`parent_trial_id`、`family`（如 `sweep_reclaim` / `vol_compression` / `cross_symbol_leadlag` / `regime_momentum`）、`economic_hypothesis`（不超过 200 字微观结构解释）、`dsl_formula`、`params`、`direction_mode`。
     * `EvaluationReceipt`：由不可变评判器生成，含各品种常态/压力滑点净期望、双基线差值、E-Ratio、邻域平滑分、Top-5% 剔除后期望、与现有冠军库最大秩相关、累计试验数 $N$ 与 **Deflated Sharpe Ratio（DSR）**。
     * `ReflectionLesson`：结构化失败/成功归因标签（`FAIL_SINGLE_SYMBOL`、`FAIL_STRESS_SLIPPAGE`、`FAIL_HIGH_CORR`、`FAIL_TOP5_DEPENDENCY`、`FAIL_CAUSAL_LEAK`、`PROMOTED_CANDIDATE`），追加写入只读脱敏记忆库 `lessons_rag.jsonl`。

3. **受控进化编排器（升级 [evolve.py](../../alpharsix-research/alpharsix_research/factors/evolve.py)）**
   * **双引擎提案策略（支持离线 Mock / 确定性遗传 + 在线 LLM 提案）**：
     * `--proposer mock|genetic`：零网络依赖，用于 CI、L1 回归与受限遗传变异基线；
     * `--proposer llm`：通过配置化 HTTP/OpenAI 兼容接口（或经 `alpharsix-extensions` 代理，复用时间/绝对价脱敏器 `TemporalPromptMasker`）读取最近 $K$ 条 `lessons_rag.jsonl` 与各家族表现，定向生成下一代 `ProposalPacket`。
   * **MAB（UCB1）家族预算调度器**：参考 RD-Agent(Q)，根据各因子家族近期产出的有效改善率动态分配试错预算，同时保留 20% 探索比例防止早熟收敛。
   * **严格账本与防火墙**：
     * 每次尝试（含语法错、泄露拦截、异常）无条件追加 `trials_log.jsonl`，实时按总试验数 $N$ 计算 Bonferroni / Holm 与 DSR 惩罚；
     * `dsl-evolve/v2` 对两条基线分别做单侧五交易日块符号置换，跨基线、跨品种取最不利 p 值。零差块不贡献信息，少于 5 个非零完整块不报 p 值；最多 28 个非零块使用精确计数（含平局），更多块使用固定次数、保留加一修正的蒙特卡洛检验。抽样次数在首个提案之前按已有总试验数 + 本轮预算确定；fit/forward 一致，报告记录 `permutation_plan` 及每品种 `permutation_p_floor`。若分辨率仍不够，不允许晋级；Bonferroni 的累计计数和 0.05 门槛不变。参考 [Phipson & Smyth (2010)](https://pubmed.ncbi.nlm.nih.gov/21044043/)。
     * 保持 `HOLDOUT` 访问 100% 拒绝并记审计，输出 `disposition = HUMAN_REVIEW_ONLY`。

4. **多因子正交合成器（`alpharsix-research/alpharsix_research/factors/portfolio_combiner.py`，新增）**
   * 解决“单因子难全天候稳定盈利”的根本问题：
     * 输入：`champions/` 中通过单因子门禁的候选池（含日频净收益序列与行情态表现）；
     * 算法：贪心正交筛选（要求新入选因子与已选集合最大日收益相关性 `< 0.50`）→ 仅使用训练折波动率倒数（Inverse-Vol）或风险平价定权 → 在验证折上输出组合级净期望、Calmar、最大回撤、剔除 Top-5% 最佳日稳健性及各品种贡献度；
     * 输出：冻结的 `portfolio_candidate.json` 与供人工审批下沉 Java 的复核清单。

#### 2.2 验收标准（对齐 `AT19`）与回退点
* **验收**：
  * 注入 `shift(-1)`、未来窗口、超自由度（DOF > 4）及访问 `HOLDOUT` 目录的反例测试，拦截率 **100%**；
  * 1,000 次纯噪声试错模拟验证：`trials_log.jsonl` 完整记录 1,000 条且 DSR/多重检验惩罚有效拦截假阳性；
  * `--proposer mock` 与 `--proposer genetic` 纳入 `verify_l1.sh` 离线回归，全部绿灯。
* **回退点**：保留原 `ema-adx-grid/v1` 作为默认兼容 workflow ID，新增 `dsl-evolve/v2` 与 `portfolio-combine/v1` 独立入口，零破坏旧测试 `test_evolve.py`。

---

### 阶段 3：MT5 回测 What-If 归因与多策略组合风控（预估：2 ～ 3 天）

**目标**：在不引入闭源桌面软件的前提下，在现有 `/mt5-backtest` 与 `/mt5-trading` 原位补齐 QuantAnalyzer 最具实战价值的归因与组合风控能力。

#### 3.1 改动范围与精确落点
| 模块 / 文件 | 改动类型 | 具体设计 |
|---|---|---|
| [Mt5BacktestDiagnosticExtractor.java](../../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/admin/Mt5BacktestDiagnosticExtractor.java) | 增量扩展 | 新增两个纯 Java 无副作用方法：<br/>1. `simulateWhatIf(metrics, trades, regimeMap, WhatIfFilter filter)`：支持按排除盘口（`excludeSessions`）、排除星期（`excludeWeekdays`）、排除行情态（`excludeRegimes`，如 `HIGH_VOL_CHOP` / `HALT`）、叠加额外滑点（`extraSlippageUsdPerLot`）、限制单日最大亏损停机（`dailyStopLossUsd`）即时重算新旧双净值曲线、最大回撤、PF、胜率、95% Monte Carlo DD；<br/>2. `analyzePortfolio(List<ArchiveTrades> archives)`：按 UTC 交易日对齐多份归档交易，输出日盈亏相关性矩阵、组合叠加净值/最大回撤、波动率倒数权重建议与边际回撤贡献。 |
| [Mt5BacktestController.java](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/controller/Mt5BacktestController.java) | 新增 2 个只读 POST 路由 | `POST /api/mt5/backtest/jobs/{jobId}/what-if` 与 `POST /api/mt5/backtest/portfolio-analysis`（走标准 `ApiResponseBodyAdvice` 与 `BizAssert`，不动 150 条旧路由）。 |
| `alpharsix-web/src/components/mt5-backtest/` | 新增 2 个子组件 | `Mt5WhatIfSimulatorPanel.vue`（勾选过滤条件 + 滑点滑块，ECharts 双曲线对比）与 `Mt5PortfolioCorrelationPanel.vue`（多归档勾选 + 相关性热力图 + 建议 `MR_RISK_MULT` 预览，仅复制/导出 YAML 草案，不自动下发实盘）。 |

#### 3.2 验收标准与回退点
* **验收**：补充 `Mt5BacktestServiceTest` 单测（覆盖空过滤与原指标完全一致、剔除亏损盘口净值抬升、多组合相关性对称矩阵与回撤校验）及 Vitest 组件测试；严格保持零远程下单边界。
* **回退点**：纯增量只读接口与独立 Tab 子组件，禁用前端 Tab 即可无痕回退。

---

### 阶段 4：OpenBB 式上下文 AI Copilot 与图表局部增强（预估：3 ～ 4.5 天）

**目标**：大幅提升研究员日常复盘、排错和提出新因子假设的交互效率，同时严守“禁止泄露 HOLDOUT / 原始分区至前端或 AI 提示词”。

#### 4.1 改动范围与精确落点
| 模块 / 文件 | 改动类型 | 具体设计 |
|---|---|---|
| `alpharsix-web/src/stores/copilotContextStore.ts` | **新增 Store** | 轻量上下文状态总线，统一记录当前路由、选中品种、周期、选中的研究 `trial_id`（仅脱敏汇总指标，禁含 HOLDOUT）或 MT5 回测 `jobId`；各视图页（`ResearchView.vue`、`Mt5BacktestView.vue`、`ChartView.vue`、`MatrixView.vue`）按需上报上下文摘要。 |
| 全局 AI 抽屉 + [AiController.java](../../alpharsix/server/src/main/java/com/quant/alpharsix/server/controller/AiController.java) + [MarketFeatureTools.java](../../alpharsix/extensions/src/main/java/com/quant/alpharsix/ai/service/MarketFeatureTools.java) | 增量扩展 | AI 抽屉请求附带结构化 `pageContext`；扩展只读 `@Tool`（如 `getMt5BacktestDiagnostics(jobId)`、`getResearchTrialSummary(trialId)`，强制脱敏且校验 `classification != HOLDOUT`），支持在任意页面直接一键提问“分析当前回撤主因”或“基于失败归因生成 3 条新因子假设”。 |
| `/chart` 高频 K 线增强（可选评估项） | 局部组件替换 | 评估在 `alpharsix-web/src/components/chart/` 局部引入 `lightweight-charts`（Apache 2.0，体积极小），封装 `useLightweightChart.ts` 复用现有深空石墨/霜白双主题，用于高频 K 线缩放、关键位/扫损事件与回测买卖点叠加；其余热力图/分布图继续复用 `utils/echarts.ts`。 |

#### 4.2 验收标准与回退点
* **验收**：`AiAdvisor` 保持 Mock 单测全绿、超时（>2s）自动降级、绝不解除 `HALT`、绝不泄露 `HOLDOUT`；前端 `npm run build` 离线零 CDN 通过、Vitest 全绿。
* **回退点**：`pageContext` 为可选字段；Lightweight Charts 通过组件级开关控制，随时可切回纯 ECharts K 线。

---

## 3. 实施排期与验证门禁总览

| 周期 | 阶段与核心交付 | 必跑验证命令 | 退出里程碑 |
|---|---|---|---|
| **Day 1 ～ 2** | **阶段 1**：Arrow/Polars 宽表向量化 + 跨品种上下文 + 滑点校准打通 | `UV_OFFLINE=1 bash alpharsix-research/tools/verify.sh l1` | 多品种宽表评测 < 500ms；跨品种因果反例 100% 拦截 |
| **Day 3 ～ 6** | **阶段 2**：公式 DSL + `evolve.py`（RD-Agent/VST 闭环 + MAB）+ 正交组合器 | `UV_OFFLINE=1 bash alpharsix-research/tools/verify.sh l1` + `ALPHA_OFFLINE=1 bash alpharsix-research/tools/verify.sh l2` | 跑通多代受控进化与正交组合；AT19 全部反例通过 |
| **Day 7 ～ 9** | **阶段 3**：MT5 What-If 归因 + 多 Magic 相关性与组合回撤面板 | `mvn -f alpharsix/pom.xml test -Dtest=Mt5BacktestServiceTest,Mt5StrategyControlTest` + `vitest run` | 回测页可交互做行情态/盘口/滑点 What-If 与多 EA 组合压测 |
| **Day 10 ～ 12** | **阶段 4**：全局上下文 AI Copilot + 图表局部增强 + 全量 L3 验收 | `UV_OFFLINE=1 ALPHA_OFFLINE=1 bash alpharsix-research/tools/verify.sh l3` + `docker compose build` | 全量 JUnit / Vitest / pytest / 合约与镜像构建全绿 |

---

## 4. 面向“真实稳定盈利”的并行前置清单（人工配合项）

代码改造推进的同时，建议同步完成以下真实数据准备，确保 **Day 6 阶段 2 完工当天就能用真实行情开挖**：
1. **真实双边 Tick 导出**：从本机 MT5 终端导出至少 **6～12 个月**的 `XAUUSD`（优先）及 `EURUSD / USDJPY / GBPJPY` 真实双边 Tick，核对经纪商夏冬令时（`US_DST_EET`）与节假日休市清单。
2. **物理切分与封存**：严格切分 `TRAIN` 与末尾 2 个月 `HOLDOUT`（独立只读归档，不放入任何开发/进化目录）。
3. **成本口径核对**：登记真实账户的品种佣金、点差分布与隔夜费（含周三三倍隔夜费），写入试点 YAML 与校准文件。


## 5. 验收与使用边界

- **MT5 回测归因**：口径是完整已实现成交的固定路径重算，不是重新运行 EA，也不是浮动净值或实盘重放。时段和星期按已核对 UTC。日止损只根据新入场之前已完成的亏损跳过后续开仓，不能追溯影响先前入场，也不模拟强平。没有经核对的入场前闭合行情态时，不猜测行情态。输入需要明确 USD、UTC 逐笔成交字段、声明的测试区间和报告总净收益对账；旧 HTML/XML 的券商时区或缺失成交不能当作已验证。组合仅叠加各报告共同覆盖的完整 UTC 日；相关系数不可计算时保留空值，不写成零。风险乘数及 YAML 都只供人工复核。
- **当前页 Copilot**：旧 AI 诊断接口行为兼容。可选 pageContext 只选择当前品种、周期及已授权回测/开发试验，不把任务 ID、路径、报价或未过滤的结果发送给模型。未授权、缺失或 HOLDOUT 证据返回不可用，模型推理超时保留量化结果，不改实盘参数或解除 HALT。沿用 ECharts，错离窗口或晚到的研判标记不会被硬贴到可见 K 线或未来尚未闭合的蜡烛。
- **未关闭的证据缺口**：四品种真实一年宽表的 500 ms 目标尚无端到端实测；签名双边行情、足量券商成本及独立盲测属于真实验收，不可用合成数据替代。这里不产生实盘盈利结论。
