# 25 - α-Rsi 多版本多周期多参数与 AI 双模式协作自进化研究方案

> 本文档作为 [18 总体架构](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)、[20 前端页面设计](20-AlphaRsiX-AlphaRsi前端页面设计说明书.md) 与 [23 EA 策略版本管理与自进化隔离优化方案](23-AlphaRsiX-EA策略版本管理与自进化隔离优化方案.md) 的增量规格与使用说明，覆盖单策略多版本/多周期/可选 EA 参数自进化研究、AI Agent 双模式数据找规律协作，以及业务顺序化的菜单与新手引导设计。

## 1. 核心业务痛点与升级目标

原有 `/alpha-rsi` 工作台已具备归因分析、L1/L2/L3 进化竞技场、盲测晋升与 Harness 配置四块基础能力，但在真实策略研究场景下存在五个主要体验与能力缺口：

1. **EA 策略登记被埋在“Harness 配置”末尾**：用户首次进入页面不知道先建 EA 档案、再导入数据、最后才能发起进化。
2. **多周期与按战役选参研究不足**：同一策略的不同版本（如 `v1`、`v2`）常需要在多个周期（`M1 / M5 / M15 / H1`）下对比表现，并且每次实验只希望针对 2–5 个关键 EA 参数（如止盈、止损、RSI 周期）做聚焦进化，避免高维参数过拟合。
3. **EA 参数识别仅靠 `.set` 文件**：缺少对 `.mq5 / .mqh` 源码中 `input` 声明、参数分组（`input group`）和注释的联合识别，也缺少自动剔除 `MagicNumber / Comment / Debug` 等非策略参数的分类能力。
4. **AI 数据找规律协作形态单一**：原有 AI 归因只有单一一键按钮，既没有区分“Agent 自动全维度扫描”与“人工输入提示词引导排查”，也缺少把 AI 建议中的 EA 参数自动映射进进化向导的闭环。
5. **术语门槛高、筛选栏拥挤**：归因页顶部堆叠 14 个控件，新手缺少清晰的步骤进度提示与术语解释。

## 2. 业务从上到下五步菜单与页面引导

侧边栏 `α-Rsi 自进化` 保持 `AGENTS.md` 规定的二级扁平菜单结构，严格按业务执行顺序从上到下排列为五个阶段：

| 顺序 | 菜单名称 | 路由 | 核心目标 |
|---|---|---|---|
| ① | **策略资产与选参** | `/alpha-rsi?tab=assets`（默认入口） | 登记 EA 策略档案、配置研究周期集合、通过 `.mq5` + `.set` 双源识别可调 EA 参数、管理不可变版本快照（`v1/v2/...`）并一键指定版本发起进化 |
| ② | **数据归因与找规律** | `/alpha-rsi?tab=attribution` | 绑定策略档案与周期，导入 MT5 存档或 CSV/JSONL 成交快照，利用热力图、BH-FDR 全因子挖掘及 **AI Agent 双模式找规律** 发现盈利优势区与失血黑洞，一键带参发起自进化 |
| ③ | **自进化实验场** | `/alpha-rsi?tab=arena` | 选择策略版本、单选/多选周期（批量创建同源并行战役）及本次重点研究的 EA 参数子集，实时监控 L1/L2/L3 进化试验、防过拟合闸门与跨代经验记忆 |
| ④ | **盲测晋升与导出** | `/alpha-rsi?tab=registry` | 执行 `BACKTEST_PASS → OOS_REQUESTED → OOS_PASS → DEMO_OBSERVE → APPROVED_EXPORT` 晋升门禁，管理一次性 `HOLDOUT` 盲测槽位、Monte Carlo 稳健性与漂移雷达，最终由人工签发导出包 |
| ⑤ | **门禁与模型配置** | `/alpha-rsi?tab=config` | 集中配置防过拟合四道硬闸门基线、AI 角色模型路由（Analyst / Strategist / Critic / Reflector）与 Token/时长预算，并展示锁定不可变的安全红线 |

- **历史路由兼容**：旧链接 `?tab=profiles`、`?tab=strategy`、`?tab=params` 通过 `TAB_ALIASES['/alpha-rsi']` 自动映射至 `assets`，不破坏已有书签或文档外链。
- **顶部五步引导条（`AlphaRsiWorkflowGuide`）**：常驻于 `/alpha-rsi` 页面顶部（可折叠），实时读取 `alphaRsiStore.health` 展示每步就绪状态（策略档案数、成交快照数、运行中战役数、待审核候选数），提供上下文“推荐下一步”跳转按钮与内置大白话术语说明。

## 3. 单策略多版本 × 多周期 × 可选 EA 参数研究机制

### 3.1 `.mq5` + `.set` 双源智能参数识别

前端解析工具 `src/utils/alphaRsiSetParser.ts` 提供四项核心能力：

- `parseMq5InputParams(source)`：解析 MQL5 源码中的 `input` / `sinput` 声明、`input group "..."` 分组标题、数据类型（`int / long / double / bool / enum`）、默认值与行尾中文/英文注释。
- `parseMt5SetContent(content)`：解析 MT5 `.set` 文件中的 `param=val||start||step||stop||Y/N`（兼容简单 `param=val`）。
- `classifyEaParam(name, group, comment)`：自动按业务语义归类为 `signal`（信号/指标）、`risk`（风控/止损/仓位）、`exit`（止盈/追踪止损）、`filter`（过滤/时段/点差）、`system`（系统/标识）或 `other`，并将 `MagicNumber`、`Comment`、`Log`、`Debug`、`Panel` 等系统参数默认标记为 `recommended = false`，避免误入进化空间。
- `discoverEaParameters({ mq5Content, setContent, existingBounds })` 与 `estimateSearchSpace(selectedSpecs)`：融合双源信息给出推荐默认 `min / max / step`，并实时估算网格组合规模与维度过拟合风险（建议单次 L1 战役聚焦 **2–5 个核心参数**）。

### 3.2 多周期与按战役选参

- **策略档案层面**：`EaProfileRecord` 与 `StrategyVersionRecord` 新增 `supportedTimeframes`（如 `['M5', 'M15', 'H1']`）与 `defaultTimeframe`。
- **发起战役向导（`CreateCampaignDialog`）**：
  - 支持固定选定该策略下的某个不可变历史版本（`strategyVersionId`），确保不同版本的试验记录物理隔离。
  - 支持勾选 **一个或多个研究周期**；选择多个周期时，前端按选定周期批量创建同源并行战役，方便直接横向对比不同周期的 OOS 期望与 WFA 稳定性。
  - L1 模式下提供 **本次重点研究的 EA 参数子集选择器**（`targetParamKeys`）与快速上下界微调（`paramBoundsOverride`），并实时展示组合规模风险提示。

## 4. AI Agent 双模式数据找规律与策略修改建议

归因页嵌入 `AiPatternCopilotCard`，提供两种协作模式（均严格保持**只读建议、不直接改写实盘、物理隔离 HOLDOUT** 红线）：

1. **Agent 自动找规律（`AUTO`）**：基于当前筛选的成交统计、热力图分桶、MFE/MAE 离场效率、滑点偏差及已绑定策略的 `eaParamNames`，自动扫描盈利优势区（Edge Zones）、失血黑洞区（Bleed Zones），生成带证据摘要与证伪标准的 L1/L2/L3 改进假设。
2. **人工提示词协作（`GUIDED`）**：研究员可输入自然语言假设或排查方向（并内置 4 个高频研究快捷提示词，如“排查高点差/时段失血”“优化止盈止损与浮盈回吐”“对比多空方向规律差异”“评估重大事件前后风险”），提交给 Agent 结合数据证据定向验证。
3. **一键闭环带入进化**：每条假设卡片自动匹配建议文本中提及的当前策略可调 EA 参数，点击「应用建议发起自进化」后自动跳转至第 3 步并预填 `profileId`、`strategyVersionId`、`timeframe`、`targetParamKeys`、`researchPrompt` 与 `proposedChangeSummary`。

## 5. 前后端契约演进与当前实施边界

### 5.1 前端已落地范围与离线验证证据

- ✅ 菜单重排、五步引导工作台、`AlphaRsiStrategyAssetsPane`（第 1 步独立资产与双源选参页）与 `AlphaRsiConfigPane`（第 5 步纯治理配置页）。
- ✅ `.mq5` + `.set` 双源参数识别、自动分类过滤与搜索空间维度风险估算（含完整 Vitest 单测）。
- ✅ `CreateCampaignDialog` 多版本 × 多周期批量建战役 × 按战役勾选 EA 参数子集与研究先验提示词。
- ✅ `AiPatternCopilotCard` + `AlphaRsiAttributionPane` 渐进式筛选折叠与 AI 双模式（`AUTO` / `GUIDED`）协作。
- ✅ 全栈前端基座加固：拆分 `AdminLayout.vue`（抽离 `AdminGlobalDrawers` / `AdminDataSourcePopover` / `AdminTagsBar`）与 `Mt5TradingView.vue`（抽离 `Mt5GuideDrawer`）、挂载路由级 `AppErrorBoundary`、清理全部 32 处静默 `catch {}` 并统一接入 `utils/diagnostics.ts`、`usePolling` 支持 Page Visibility 暂停、`useSseStream` 修复未连接前的过早降级轮询、`useECharts` 升级 `requestAnimationFrame` 节流缩放。
- ✅ 离线前端预览稳定性：`alpharsix-web/vite.config.ts` 接入 5 秒离线退避容错代理（后端未启动时返回结构化 `503` JSON，杜绝 `ECONNREFUSED` 代理刷屏且保持 Fail-Closed 真实离线态），并补齐 `AlphaRsiRegistryPane` / `AlphaRsiArenaPane` / `AlphaRsiAttributionPane` 的异步错误捕获。
- ✅ 所有新增请求字段（`supportedTimeframes`、`defaultTimeframe`、`timeframe`、`targetParamKeys`、`paramBoundsOverride`、`researchMode`、`userPrompt`、`eaParamNames`、`researchPrompt`）均为可选字段，与现存 Java/Python 后端保持向前兼容。
- ✅ 前端已通过 `npm run typecheck`、`npm test` 与 `npm run build`。组件拆分后的隔离浏览器验收覆盖了 EA 档案保存、从历史版本首次打开实验场并带入冻结版本、周期与参数子集，以及 AI 路由、YAML 保存和缓存清理。浏览器写请求均由本地 Stub 响应。

### 5.2 后端协同改造与实测记录

1. **数据库增量迁移（`V13__alpha_rsi_multitf_param_subset.sql`）** — ✅ 已新增（仅增量 `ADD COLUMN IF NOT EXISTS` 与 `CHECK` 约束，不改写 `V2`–`V12`）：
   - `t_rsi_ea_profile` / `t_rsi_strategy_version` 新增 `supported_timeframes_json`、`default_timeframe` 字段。
   - `t_rsi_campaign` 新增 `timeframe`、`target_param_keys_json`、`research_prompt`、`research_mode` 字段及索引 `idx_rsi_campaign_version_tf`。
   - `t_rsi_diagnosis_report` 新增 `research_mode`、`user_prompt`、`timeframe` 字段。
2. **Java 控制面与 MT5 派发（`alpharsix/server` & `alpharsix/backtest`）** — ✅ 已实现并补齐单测 `AlphaRsiMultiTfParamSubsetTest`：
   - `AlphaRsiDtos`、`AlphaRsiProfileVersionStore`、`AlphaRsiCampaignTrialStore` 完整持久化 V13 字段（保留历史构造器重载确保向后兼容），全部 SQL 均采用参数化 `JdbcClient`。
   - `AlphaRsiPolicyGuard` 新增白名单校验（周期白名单 `M1/M5/M10/M15/M30/H1/H4/D1`、研究模式 `AUTO/GUIDED`、参数名正则与提示词长度/控制字符清洗）。
   - `AlphaRsiCampaignOrchestrator` 在创建战役时校验并裁剪 `targetParamKeys` + `paramBoundsOverride` 冻结写入战役快照（同步重算 `searchSpaceSha256`）；`CampaignCandidatePlanner` 按 `timeframe` 隔离同版本跨周期试错历史；`CampaignExecutionCoordinator` 与 `Mt5BacktestService` 将 `campaign.timeframe` 显式透传至回测任务。
   - `AlphaRsiAttributionService` 透传 `researchMode`、`userPrompt`、`timeframe`、`profileId`、`eaParamNames`（未传时自动读取策略档案参数），并在本地降级模式下支持 `GUIDED` 提示词与参数关联假设。
3. **Python AI Harness（`alpharsix-rsi-agent`）** — ✅ 已实现并补齐单测 `test_multitf_param_subset_and_dual_mode.py`：
   - `schemas.py` 与 `analyst.py` 支持 `research_mode`（`AUTO`/`GUIDED`）、`user_prompt`、`timeframe`、`ea_param_names`，将清洗后的人类研究提示注入结构化分析上下文（严禁注入任何 `HOLDOUT` 数据）。
   - `mutators/base.py`、`l1_set_mutator.py`、`strategist.py` 与 `orchestrator.py` 强制按 `target_param_keys` 执行 Fail-Closed 子集参数变异（若子集与声明边界无交集或仅含空白项则拒绝变异），并将 `timeframe` 与 `target_param_keys` 纳入候选实验指纹。
4. **后端一致性与异常诊断加固** — ✅ 已同步完成：
   - 修正 `test_multitf_param_subset_and_dual_mode.py` 中 `generation` / `mutated_set_content` / `mutated_params` 与 Pydantic 模型的字段及类型对齐；`AlphaRsiCampaignOrchestrator` 修复 `resolveFrozenProfile` 丢失周期元数据与空边界放行未知 `targetParamKeys` 的问题；`AlphaRsiAttributionService` 降级诊断 SHA-256 指纹纳入 `userPrompt` 与 `eaParamNames`。
   - 清理 Java（`alpharsix/server`、`alpharsix/backtest`）与 Python（`analyst.py`）中多处静默吞错 `catch`/`except` 块（覆盖故障切换回调、代理 URL 配置解析、MT5 探活与状态恢复、审计日志/权益曲线落盘、日历与雷达快照读取），统一补充结构化告警/调试日志（不记录敏感凭据或 URL 查询值）。
5. **验证与真实验收边界说明（2027-01-01 实测更新）**：
   - **全工具链离线与数据库实测已通过**：
     - 前端（`alpharsix-web`）：补齐 `f9380a3` 漏提交的 `src/components/external-sources/types.ts` 后，`tsc --noEmit`（0 错误）、Vitest（48 个测试文件全部通过）与 `vite build` 全部通过。
     - Python 协处理器（`alpharsix-rsi-agent`）：修复 `news_event_pilot.py` 的 `ruff`（2 处 `RUF007`）与 `mypy`（3 处 `dict` 泛型）报错后，`pytest`（82 passed）、`ruff check`（0 错）、`mypy src`（48 文件 0 错）全绿。
     - Java 核心与控制面（`alpharsix`）：JDK 25 + Maven 全模块编译通过，`common`/`engine`/`indicator`/`extensions`/`server`（114 tests）全绿；`backtest` 103/104 通过（唯一失败 `KlineDataSourceManagerTest` 系本机未提交 `config/kline-datasources.yaml` 切至 `local-csv` 所致）；隔离 PostgreSQL 16 容器实跑 `AlphaRsiStorePgIT` 通过（验证 Flyway V1→V13 迁移、V13 字段读写往返与 `chk_rsi_campaign_research_mode` 负例拦截）。
     - MT5 Tester Agent（`scripts/mt5-tester-agent`）：`pytest`（21 passed），修复了回执 UTF-8 `artifactSha256` 与 Java 冻结候选哈希对齐、`.mq5 → .ex5` 路径规范化、独立 EA `eaRoot` 解析、券商带后缀品种（如 `XAUUSD.s`）大小写保留、Java `alphaRsiLoopbackClient` 强制 `HTTP/1.1` 规避 `uvicorn` `h2c` 400 拒绝，以及中文 MT5 Build 6410 报告标签（`交易总计`/`总净盈利`/`预期收益`/`毛利`/`毛损`）解析。
   - **Doc 24 P0-C 最小 2 轮真实 Portable MT5 闭环与 P2 实测基准已通过**（全隔离临时栈：临时 PG 16 + Python Sidecar + Java Server + `C:\MT5-Tester-Portable\terminal64.exe /portable` `Model=4`，研究 EA `AlphaRsiX-Tester-SmaCross`，`XAUUSD.s` `M15`，`2026-12-01..2026-12-28`）：2 轮真实候选（`8/26` → 继承后 `6/34`，偏离基线 `10/30`）均生成真实 `100%真实报价` 报告并落库（单轮 `durationMs` 33.9s / 34.9s，其中 IS ~22.5s、OOS ~11.5s、解析 ~12ms）；`PortableWorkerPool` 1 vs 2 隔离 Portable 实例实测总耗时由 `74.2s` 降至 `45.2s`（加速比 **`1.642x`**，吞吐 `97.0 → 159.4 trials/h`，5 项 KPI 逐位一致）；且 `HOLDOUT` 战役 `403`、重复回执幂等与篡改 `coreManifestSha256` `403` 均通过。
   - **Doc 24 P1-B 最小工程闭环**。隔离环境中 L2 和 L3 各完成一次真实编译、Portable Tester `Model=4` 回测和回执入库。OOS 23 笔与 12 笔均触发 `GATE_MIN_TRADES`，逐试验 OOS 快照归属仍待核验。 [24 §3 P1-B](24-AlphaRsiX-Python自进化工程质量与性能实施方案.md)
   - **AI 双模式与多周期验证**。本地 LLM Stub 验证 `AUTO`，以及 `GUIDED` 遇瞬时 `503` 后第二次成功。持续 `502` 和超时在两次尝试后进入确定性降级，非法 JSON 在一次尝试后降级。隔离 PostgreSQL 核对了归因模式和周期字段，以及同版本多周期战役记录。外部模型连通性、实际推理质量和 Token 成本仍待验证。
   - **仍待完成的下一阶段**：合规长样本准入下的一次性 `HOLDOUT` 盲测与 `DEMO_OBSERVE` 人工签发、黄金新闻试点真实模拟账户事件样本统计、以及独立探活与生产运维现场验收。

## 6. 安全与统计红线核对

- 严禁将 `HOLDOUT` 盲测集喂给 AI 自动扫描或人工提示词协作分析。
- AI 给出的所有修改建议均为只读草案，必须经由第 3 步 OOS/WFA/滑点/高原四道硬闸门和第 4 步人工签发后方可导出，绝不热改实盘。
- 所有新增前端写操作继续遵循 `isAdmin` Fail-Closed 守卫与只读模式拦截。
