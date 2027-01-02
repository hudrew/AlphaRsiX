# 22 · AlphaRsiX α-Rsi 全链路整改与闭环实施方案

> **文档状态**：📋 实施计划（基于主分支审查与工作区现状编制；提案与整改计划不自动变更生效规格，落地验收以 [AGENTS.md](../../AGENTS.md) 与 [Phase 1 v2.2 规格](../phase1-requirements-design.md) 为准）
> **承接文档**：[18 总体架构](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md) · [19 Python AI Harness](19-AlphaRsiX-Python-AI-Harness工程架构设计说明书.md) · [20 前端页面设计](20-AlphaRsiX-AlphaRsi前端页面设计说明书.md) · [21 数据库表与字段补充](21-AlphaRsiX-AlphaRsi数据库表与字段补充设计说明书.md)
> **目标**：分三批打通 α-Rsi 从**归因实验室 → 受控自进化竞技场 → 隔离 MT5 真实 Tick (`Model=4`) 裁判 → 一次性 HOLDOUT 盲测与人工审批签发 → 漂移雷达闭环**的端到端业务链路，清零 P0 断层、安全/并发隐患与量化口径偏差。

---

## 1. 现状基线与红线约束

### 1.1 当前工作区未提交局部整改盘点（开工前必读）

截至本方案编制时，当前工作区在 `main` 分支已有 **5 个 Java 文件的局部未提交改动**（严禁覆盖，Batch 1 需在此基础上增量收口）：

| 文件 | 工作区已有局部改动 | 仍待补齐项 |
|---|---|---|
| `ApiAuthFilter.java` | 已将 `/api/mt5/alpha-rsi/verification/monte-carlo` 加入 `VIEWER_READ_POST_PATHS`；已对 `/campaigns/{id}/receipt` 增加 `authEnabled` 时的 Token 强制校验 | 补齐对应安全单测与无 Token/错 Token/VIEWER 越权反例测试 |
| `SystemController.java` | 已在配置回滚 `alpha_rsi_harness` 时调用 `alphaRsiService.reloadHarnessConfigFromDisk()` | 补齐回滚后新战役读取回滚配置的回归测试 |
| `AlphaRsiController.java` | SSE 广播 payload 改为 `LinkedHashMap` 防 `null` 触发 `Map.of` NPE | `streamCampaign(@PathVariable String campaignId)` 仍未按 `campaignId` 隔离推送 |
| `AlphaRsiStore.java` | 已注入 `TransactionOperations` + `inTransaction()` 并包裹 `insertSnapshots`；`countRunningCampaigns` 改为仅统计 `RUNNING`；`memDiagnoses` 加锁；`memHoldoutSlots` 增内存判重 | `ingestTesterReceiptAndAdvance` / `stepCampaign` 的跨表写仍未包进统一事务；PG 集成测试仍为 0 |
| `AlphaRsiService.java` | 已增 `normalizeDatasetRole` 子串拦截 `HOLDOUT`/`BLIND`、`validateRelativeProjectPath`、归因 `rCount` 均值修复、热力图 `N/A` 独立分桶、财经日历覆盖窗与负秒向上取整、`resolveSymbolPipSize`、阴影回填 `break`、预编译 MQL5 正则与 `campaignLocks`/`activeOrchestrations` 字段 | `createCampaign` 仍写 `RUNNING`；`campaignLocks`/`activeOrchestrations` 尚未接入 `startCampaign`/`ingestTesterReceiptAndAdvance`；异常仍被吞掉；L2/L3 透传、自动晋升、跨主机 `Core/` SHA-256 与导出包哈希仍待改造 |

### 1.2 不可违背的红线（全批次核验）

1. **核心隔离**：`common` 零非测试依赖；`engine`、`indicator` 仅依赖 `common`，禁止任何 α-Rsi / AI / DB / Web 反向依赖。
2. **因果与零未来函数**：MQL5 特征与规则严格使用已收盘 K 线（`shift >= 1`）与已到达 Tick，无量纲/相对化，严禁硬编码绝对价位或黄金专属点差/点值。
3. **HOLDOUT 物理与逻辑隔离**：Fail-Closed 拦截所有含 `HOLDOUT` / `BLIND` 变体；一次性消耗即废，严禁用于调参、阈值选择或喂给 LLM/RAG。
4. **零自动实盘干预**：AI 仅产出离线候选与诊断建议，严禁解除 HALT、热改实盘参数、自动批准或远程下单；实盘前必须走完 `BACKTEST_PASS → OOS_PASS → DEMO_OBSERVE → 人工签发`。
5. **证据与口径诚实**：严禁把合成夹具、离线单测或 MetaEditor 编译通过写成真实 MT5 Tester 逐事件一致或实盘验收；Flyway 历史迁移脚本不得重写（已发布迁移只做前向增量）。

---

## 2. 总体分批路线与依赖拓扑

```mermaid
flowchart LR
    B1["Batch 1: 止血打通主干<br/>状态机/事务/权限/状态真实性"] --> B2["Batch 2: 打通真实闭环<br/>MT5四阶段回执/AI进化/基因库晋升"]
    B2 --> B3["Batch 3: 量化与体验精修<br/>口径修正/AST审计/前端重构/测试补齐"]

    subgraph S1["Batch 1 工作包"]
        WP11["WP-1.1 战役状态机与事务防重入"]
        WP12["WP-1.2 跨主机Core哈希与鉴权收口"]
        WP13["WP-1.3 前端权限Fail-Closed与实时状态"]
        WP14["WP-1.4 Flyway V8/V9升级兼容策略"]
    end

    subgraph S2["Batch 2 工作包"]
        WP21["WP-2.1 MT5四阶段真实回执协议"]
        WP22["WP-2.2 Python Dual-Loop接入Optuna与LLM"]
        WP23["WP-2.3 晋升审批流与制品哈希绑定"]
        WP24["WP-2.4 HOLDOUT消费与漂移雷达联动"]
    end

    subgraph S3["Batch 3 工作包"]
        WP31["WP-3.1 量化统计口径与中文去重修复"]
        WP32["WP-3.2 MQL5词法审计与双模模板升级"]
        WP33["WP-3.3 前端归因对照/枚举/主题/懒加载"]
        WP34["WP-3.4 服务与巨型Vue拆分及测试补齐"]
    end
```

---

## 3. Batch 1：止血打通主干（状态机、事务、权限与状态真实性）

> **目标**：消除新建即死锁、并发回执卡死、本地越权伪造回执、前端假在线/假轮询与跨主机哈希必败，确保控制面状态与安全边界绝对可信。

### WP-1.1 战役状态机、并发防重入与事务一致性（Java）

**涉及文件**：
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiService.java`
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiStore.java`
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/dto/AlphaRsiDtos.java`

**改造细则**：
1. **消除新建即死锁**：
   - `AlphaRsiService.createCampaign()` 落库初始状态由 `"RUNNING"` 改为 `"CREATED"`（与 `V7__alpha_rsi_evolution.sql` 的 `DEFAULT 'CREATED'` 对齐）。
   - `CreateCampaignRequest` 可选增加 `Boolean autoStart`（默认 `false`）；若为 `true`，在 `store.upsertCampaign` 成功后显式调用 `startCampaign(rec.campaignId(), actor)`，保证状态流转与执行器队列严格一致。
2. **`startCampaign` 防重入与异步失败显性化**：
   - 使用已声明的 `campaignLocks.computeIfAbsent(campaignId, k -> new Object())` 同步块，校验若 `activeOrchestrations.contains(campaignId)` 或状态已为 `RUNNING` 且存在未完成 MT5 Job，返回 `409 CONFLICT`（或在幂等场景返回当前运行状态而不重复提交线程）。
   - `runDualLoopOrchestration()` 外层 `try / finally` 严格执行 `activeOrchestrations.remove(campaignId)`；`catch (Exception ex)` 严禁仅 `log.warn` 吞掉，必须：
     - 将战役状态更新为 `"FAILED"`（`t_rsi_campaign.status` CHECK 约束已包含 `'FAILED'`），并把脱敏后的失败原因与时间戳写入 `stop_reason`；
     - 通过 `SseEventGateway` 广播 `ALPHA_RSI_CAMPAIGN_STATE` 事件，确保前端即时收到失败状态并停止转圈。
3. **跨表写入原子事务与回执幂等**：
   - 在 `ingestTesterReceiptAndAdvance()` 与 `stepCampaign()` 外层加 `synchronized (campaignLocks.computeIfAbsent(campaignId, ...))`，内部全部持久化操作包裹在 `store.inTransaction(() -> ...)` 中：
     1. 校验幂等键：若 `req.mt5JobId()` 非空且该 `campaignId` 下已存在相同 `mt5_job_id` 的 `t_rsi_trial`，直接幂等返回既有 `TrialRecord`，防止 Worker 网络重试导致 `UNIQUE(campaign_id, trial_seq_no)` 冲突或重复累加 `N`。
     2. 在同一事务内依次执行：`store.appendTrial(trial)` → `store.incrementProfileCumulativeTrials(profileId)` → `store.appendMemory(memory)` → `store.upsertCampaign(nextCampaign)`。
     3. 若事务回滚，所有表保持一致，严禁出现“trial 已落库但 campaign 停留在旧代”的死锁态。
4. **`/step` 离线推演不污染多重检验账本**：
   - `stepCampaign()` 仅作离线规则演示/沙盒推演，应禁止累加 `t_rsi_ea_profile.cumulative_trials_n`（或增加 `dryRun` 标记并隔离表内计数），只有经真实隔离 MT5 Tester 回执的试错才计入跨战役累计试错次数 $N$。
5. **策略冻结快照完整读取**：
   - `effectiveCampaignPolicy(CampaignRecord)` 必须还原 `t_rsi_campaign.harness_policy_json` 中的全部 V8 冻结参数，补齐 `slippage_stress_multiplier` 与 `plateau_perturb_ratio`，严禁在读取时被全局配置默认值覆盖。
   - Java 降级门禁函数 `evaluateGatesFallback()` 补齐与 Python [gates.py](../../alpharsix-rsi-agent/src/alpharsix_rsi/harness/verification/gates.py) 一致的 `corr_penalty` 与 `path_smoothness` 因子，确保 Python Sidecar 离线时打分口径等价。

---

### WP-1.2 跨主机 `Core/` SHA-256 校准、路径安全与 HOLDOUT 防火墙（Java + Python + Agent）

**涉及文件**：
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiService.java`
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/framework/web/ApiAuthFilter.java`
- `alpharsix-rsi-agent/src/alpharsix_rsi/harness/context/holdout_guard.py`
- `scripts/mt5-tester-agent/alpha_rsi_harness.py` / `scripts/mt5-tester-agent/mt5_tester_agent.py`

**改造细则**：
1. **根除跨主机 `Core/` SHA-256 失配**：
   - 删除 `AlphaRsiService` 中“本机文件不存在时对路径字符串计算 SHA-256”的伪哈希逻辑。
   - 建立两种合法来源：
     - **显式绑定**：`SaveEaProfileRequest` 允许由管理员提交在 Windows MT5 主机经 `alpha_rsi_harness.py --print-core-sha` 生成的 64 位 `coreManifestSha256`，服务端按正则 `^[0-9a-f]{64}$` 校验落库；
     - **同机校验**：仅当服务端配置了本机 EA 根目录且全部 `coreFiles` 真实可读时，才使用与 `alpha_rsi_harness.py` 完全一致的规范化排序 + 文件字节流摘要算法（按 POSIX 相对路径字典序拼接 `relPath + '\n' + sha256(fileBytes) + '\n'`）计算 `coreManifestSha256`；否则返回 `400 BAD_REQUEST` 提示需由 MT5 主机同步基线哈希。
2. **全入口路径边界校验**：
   - 在 `saveEaProfile()` 中对 `coreFiles`、`evolvableSlots`、`baseMq5Path` 统一调用 `validateRelativeProjectPath()`（拒绝 `..`、盘符 `C:`、前导 `/` 或 `\`）；在 Windows Worker 端对 `Path(ea_root / rel).resolve().is_relative_to(ea_root.resolve())` 做二次物理边界校验。
3. **HOLDOUT 防火墙前后端与 Python 对齐 Fail-Closed**：
   - [holdout_guard.py](../../alpharsix-rsi-agent/src/alpharsix_rsi/harness/context/holdout_guard.py) 升级为白名单 + 关键字黑名单双重校验：
     - 凡 `dataset_role` 规范化后包含 `HOLDOUT`、`BLIND`、`FINAL_TEST` 任意子串，或不在明确允许集合 `{"TRAIN", "VALID", "TRAIN_VALID", "LIVE_OBS", "UNASSIGNED"}` 内，直接抛出 `HoldoutIsolationViolationError`（403）。
   - 同时检查 `source_ref_id` 与文件路径段，阻断绕过字段名夹带盲测文件。
4. **鉴权收口验证**：
   - 保留并单测覆盖 `ApiAuthFilter` 现有未提交改动：`POST /api/mt5/alpha-rsi/campaigns/{id}/receipt` 在 `authEnabled=true` 时强制要求独立 `X-MT5-Bridge-Token`（严禁复用 `ADMIN_API_TOKEN` 或 `VIEWER_API_TOKEN`）；`POST /api/mt5/alpha-rsi/verification/monte-carlo` 允许 `VIEWER` 只读访问。

---

### WP-1.3 前端权限 Fail-Closed、SSE 战役隔离与状态真实性（Vue + Java）

**涉及文件**：
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/framework/web/SseEventGateway.java`
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/controller/AlphaRsiController.java`
- `alpharsix-web/src/stores/alphaRsiStore.ts`
- `alpharsix-web/src/views/AlphaRsiView.vue`
- `alpharsix-web/src/layout/AdminLayout.vue`
- `alpharsix-web/src/components/alpha-rsi/AlphaRsiArenaPane.vue`
- `alpharsix-web/src/components/alpha-rsi/HarnessPipelineStepper.vue`
- `alpharsix-web/src/components/alpha-rsi/AttributionAiDrawer.vue`
- `alpharsix-web/src/components/alpha-rsi/TrialDiffDrawer.vue`
- `alpharsix-web/src/components/alpha-rsi/AlphaRsiConfigPane.vue`
- `alpharsix-web/src/components/alpha-rsi/AlphaRsiRegistryPane.vue`

**改造细则**：
1. **权限统一 Fail-Closed**：
   - 在 [alphaRsiStore.ts](../../alpharsix-web/src/stores/alphaRsiStore.ts) 增加：
     - `healthState = ref<'idle' | 'loading' | 'ready' | 'error'>('idle')`
     - `lastHealthAtUtcMs = ref<number | null>(null)`
     - `isAdmin = computed(() => healthState.value === 'ready' && health.value?.currentRole === 'ADMIN')`
   - 全部 4 个 Pane 与 2 个 Drawer 删除 `health?.currentRole !== 'VIEWER'` 写法，统一绑定 `store.isAdmin`；`AttributionAiDrawer` 的「以此假设发起进化」按钮与 `AlphaRsiConfigPane` 表单项全部加 `:disabled="!store.isAdmin"`。
2. **SSE 按 `campaignId` 隔离与选中态响应式重绑**：
   - `SseEventGateway` 增加重载 `registerClient(Predicate<PortalEvent> filter)`；`AlphaRsiController.streamCampaign(campaignId)` 仅下发 `payload.get("campaignId").equals(campaignId)` 的 `ALPHA_RSI_*` 事件。
   - `AlphaRsiArenaPane.vue` 将 `selectedCampaign` 改为存储 `selectedCampaignId = ref<string | null>(null)`，通过 `const selectedCampaign = computed(() => store.campaigns.find(c => c.campaignId === selectedCampaignId.value) ?? null)` 派生，彻底解决 SSE 刷新后旧引用冻结的问题。
3. **接入真实 `usePolling` 降级与状态诚实展示（遵循 `AGENTS.md §6`）**：
   - `AlphaRsiArenaPane.vue` 复用 [usePolling.ts](../../alpharsix-web/src/composables/usePolling.ts)：当 SSE 断连或触发 `onerror` 时自动启动 5 秒定时拉取（`refreshArenaData` + `loadSelectedCampaignDetail`），SSE 恢复后暂停轮询；若轮询也失败，界面状态必须显示红色「连接断开 / 拉取失败（显示为最后成功时间快照）」，严禁继续亮绿灯或虚假显示「轮询模式」。
   - `AlphaRsiView.vue` 按 `healthState` 明确区分：`loading`（探测中，灰色）、`error`（探测失败，红色）、`ready`（展示具体在线/离线与上次同步时间）。
   - `AdminLayout.vue` 在侧边栏挂载时通过低频轮询（如 30s，切页签/失焦暂停）触发 `alphaRsiStore.refreshHealth()`，让 `rsiRunning` / `rsiPendingApprove` 徽标真实生效。

---

### WP-1.4 Flyway V8 升级兼容与 V9 增量规划（PostgreSQL）

**原则（遵循 `AGENTS.md §2.2`）**：严禁篡改已合入或已执行的历史迁移脚本。

1. **V8 存量兼容检查**：
   - 若目标环境尚未执行过 `V8__alpha_rsi_quant_hardening.sql`（仅本地/开发态）：在执行 Flyway 前检查 `t_rsi_campaign` 是否存在 `valid_start_utc_ms - train_end_utc_ms < 3600000` 的旧记录，若存在则执行预升级修复脚本（或仅在确认 V8 尚未对外发布时，将 V8 的 `embargo_sec` 拆分：先 `DEFAULT 0` 回填 `LEAST(3600, GREATEST(0, (valid_start_utc_ms - train_end_utc_ms)/1000))` 后 `SET DEFAULT 3600`，再建 `CHECK` 约束）。
   - 若已有持久化环境执行过 V8：**绝不修改 V8**，所有新字段一律写入 `V9__alpha_rsi_closure_hardening.sql`（见 Batch 2）。

---

## 4. Batch 2：打通真实闭环（MT5 四阶段回执、AI 双闭环进化、基因库晋升）

> **目标**：让一条真实进化战役能够跑完「AI 结合历史账本提案 → MQL5 静态安检 → 隔离 MT5 Portable 四阶段回测 (`Model=4`) → 真实回执通过四道硬闸门 → 自动写入 `BACKTEST_PASS` → 一次性 HOLDOUT 盲测 → DEMO 观察 → 人工签发可验证制品包 → 漂移雷达闭环」。

### WP-2.1 隔离 MT5 Tester 四阶段回测与真实回执协议（Java + Windows Worker）

**当前断层**：[alpha_rsi_harness.py](../../scripts/mt5-tester-agent/alpha_rsi_harness.py) 只跑了 OOS 折并聚合，未跑 IS 窗口、滑点压力与参数高原，且未回传 `snapshotCsvPath` 和 `liveDirs`，导致四道硬闸门 100% 拒收。

**协议升级设计**：

```mermaid
sequenceDiagram
    participant Java as AlphaRsiService / Mt5BacktestService
    participant Agent as Windows MT5 Worker (Portable)
    participant Py as alpharsix-rsi-agent (Gates)

    Java->>Agent: 下发 ALPHA_RSI_EVOLUTION Job<br/>(含 train/valid 窗口、wfaFolds、embargoSec、<br/>slippageStressMultiplier、plateauPerturbRatio、<br/>paramBounds、liveDirs 白名单检测、snapshotOutDir)
    Agent->>Agent: 1. 校验 liveDirs 物理隔离 & Core/ SHA-256<br/>2. 写入 Slots/ & .set -> MetaEditor 编译
    Agent->>Agent: Stage A: IS + WFA OOS 真实 Tick (Model=4)<br/>产出 HTML 报告 + FeatureSnapshot CSV
    alt Stage A 未过 Min Trades / WFA 门槛
        Agent-->>Java: 快速早退回执 (stageReached="WFA_OOS", 节省算力)
    else Stage A 通过
        Agent->>Agent: Stage B: 1.5x 滑点/点差压力回测 (Model=4)
        Agent->>Agent: Stage C: 变异参数 ±10% 邻域高原回测 (2k 邻点)
        Agent-->>Java: 完整回执 (IS/OOS/Stress/Plateau + oosTradeReturns + artifactSha256 + coreManifestSha256)
    end
    Java->>Py: POST /internal/rsi/verification/evaluate-gates
    Py-->>Java: 四道硬闸门结论 + Deflated Fitness
    Java->>Java: 事务落库 Trial + Memory + 若 PASSED 自动建 BACKTEST_PASS 候选
```

**具体改造点**：
1. **`Mt5BacktestService.enqueueAlphaRsiJob`（`alpharsix/backtest/.../Mt5BacktestService.java`）**：
   - `BacktestJob` 新增透传字段：`trainEndDate`、`validStartDate`、`slippageStressMultiplier`、`plateauPerturbRatio`、`mutatedParamKeys`（仅对本代变异的 `<=3` 个参数做 ±10% 邻域扰动，控制算力在 2~6 个邻点内）、`snapshotCsvRelPath`、`liveDirGuards`（从配置读取实盘目录列表）。
   - 下发时严格保持 `model = 4`（Every tick based on real ticks），附加配置文件中的佣金与隔夜费基线说明。
2. **`scripts/mt5-tester-agent/alpha_rsi_harness.py` 与 `mt5_tester_agent.py`**：
   - `build_wfa_windows()` 输出每折的 `(is_from, is_to, oos_from, oos_to)`，确保每折 `oos_from >= is_to + embargo_sec`。
   - 新增分阶段漏斗执行器 `execute_alpha_rsi_funnel()`：
     - **阶段 1（IS + OOS WFA）**：解析每折 IS 与 OOS 的 HTML 报告，聚合 `isExpectancy`、`oosTrades`、`oosExpectancy`、`oosPf`、`oosCalmar`、`wfaProfitableFoldRatio`；同步读取 `snapshotCsvPath` 调用 `parse_snapshot_csv_returns()` 提取逐笔 `oosTradeReturns`（R 倍数序列）；若 `oosTrades < minOosTrades` 或 `oosExpectancy <= 0`，直接早退提交回执，不浪费压力/高原算力。
     - **阶段 2（滑点/点差压力）**：按 `slippageStressMultiplier`（如 1.5×）抬高测试点差/执行延迟（通过 Portable Tester `ExecutionMode` 与 EA 压力滑点输入参数或点差覆写），跑 OOS 窗口得到 `stressExpectancy`、`stressPf`。
     - **阶段 3（参数高原）**：仅对 `mutatedParamKeys` 生成 `±plateauPerturbRatio`（默认 ±10%）邻域 `.set` 文件，跑 OOS 窗口汇总 `centerFitness`、`plateauNeighborAvgFitness`、`plateauHasCliffLoss`。
   - 严格校验 `liveDirs` 非空且 Portable 数据目录不与任何实盘终端目录重叠；回执附带每阶段报告哈希、实际 `.set` 哈希与 `coreManifestSha256`。

---

### WP-2.2 Python AI Dual-Loop 接入历史试错、Optuna/TPE、LLM 节点与真实 Token 账本

**涉及文件**：
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiService.java`
- `alpharsix-rsi-agent/pyproject.toml`
- `alpharsix-rsi-agent/src/alpharsix_rsi/main.py`
- `alpharsix-rsi-agent/src/alpharsix_rsi/domain/schemas.py`
- `alpharsix-rsi-agent/src/alpharsix_rsi/agents/graph.py`
- `alpharsix-rsi-agent/src/alpharsix_rsi/agents/nodes/{strategist.py,critic.py,reflector.py,mutator.py}`
- `alpharsix-rsi-agent/src/alpharsix_rsi/analytics/optuna_search.py`

**改造细则**：
1. **Java 端透传完整进化上下文与历史账本**：
   - `AlphaRsiService.runDualLoopOrchestration()` 调 `/internal/rsi/evolution/run-dual-loop` 时补齐：
     - `past_trials`：本战役及同 Profile 历史试错摘要（参数快照、Fitness、拒绝码）；
     - `seed_diagnosis`：若战役关联 `seedDiagnosisId`，透传归因诊断 findings 与 hypotheses；
     - `l2_dsl_context` / `l3_slot_context`：当 `evolutionLevel` 为 `L2_DSL` 或 `L3_SLOT_CODE` 时，传入当前只读插槽基线代码与允许修改的插槽路径，修复当前无条件回退 `L1_SET` 的断层。
     - `budget_remaining`：传入剩余 Token 额度、已连续无提升代数与剩余墙钟时间。
2. **Python 端激活 `strategist_v1.md`、`critic_v1.md`、`reflector_v1.md` 与 Optuna TPE**：
   - `optuna_search.py` 集成 `optuna`（`TPESampler(seed=...)`），基于 `past_trials` 构建历史 Trial 观测并建议下一组有界参数（仍硬约束每次变异参数数 `<= max_mutated_params` 且不越 `param_bounds`）；未安装 `optuna` 时保留有日志标识的确定性退化实现。
   - `agents/graph.py` 将 `Strategist`（按 `L1_SET` / `L2_DSL` / `L3_SLOT_CODE` 产出结构化假设与提案）、`Critic`（红队审校 + 历史记忆语义去重）、`Mql5Auditor`（确定性静态安检）、`Reflector`（接收失败回执提炼结构化教训）串接为可观测状态图；支持 LLM 启用（读取 `prompts/*_v1.md`）与离线确定性降级双模式，并输出 `llm_trace_sha256` 与精确 `token_usage`（`prompt_tokens + completion_tokens`）。
3. **Token 预算与早停熔断真实闭环**：
   - `AlphaRsiService` 接收 `run-dual-loop` 与 `ai-diagnose` 返回的 `token_usage`，事务累加至 `t_rsi_campaign.token_usage_total` 与 `t_rsi_trial.token_usage`。
   - 每次推进前调用预算检查（`token_usage_total >= maxTotalTokens` → `BUDGET_EXCEEDED`；连续无提升 `>= earlyStopPatience` → `EARLY_STOPPED`；耗时超 `maxWallTimeMin` → `BUDGET_EXCEEDED`），落库 `stop_reason` 并广播 SSE。

---

### WP-2.3 策略基因库自动入库、6 阶段晋升门禁与制品哈希绑定

**涉及文件**：
- `alpharsix/server/src/main/resources/db/migration/V9__alpha_rsi_closure_hardening.sql`（新建前向增量）
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiService.java`
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiStore.java`
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/dto/AlphaRsiDtos.java`

**改造细则**：
1. **自动生成 `BACKTEST_PASS` 候选**：
   - 在 `ingestTesterReceiptAndAdvance()` 同一事务内，若四道硬闸门全过（`finalVerdict == "PASSED"`）且经校验来自真实 MT5 回执（非手填、非 Mock），自动创建或幂等复用 `t_rsi_candidate_promotion` 记录，初始阶段为 `BACKTEST_PASS`，绑定 `trial_id`、`profile_id`、`symbol`。
2. **打通合法 6 阶段状态机（替换当前除 `RETIRED` 外全 403 的占位拦截）**：
   - 允许的显式状态转移与前置证据强校验：
     - `BACKTEST_PASS → OOS_REQUESTED`：必须先绑定一个 `status = 'AVAILABLE'` 的 `t_rsi_holdout_slot`（通过预登记号 `holdout_prereg_id`），下发隔离 `HOLDOUT` 单次 MT5 Tester 作业；
     - `OOS_REQUESTED → OOS_PASS | OOS_FAILED`：仅允许由独立 `HOLDOUT` 回执或带不可篡改报告哈希的盲测核验接口推进，并在同一事务中将对应 `t_rsi_holdout_slot` 永久置为 `CONSUMED`（一次性消耗即废，不可二次消费）；
     - `OOS_PASS → DEMO_OBSERVE`：必填 `demoAccountId` 与 `demoStartUtcMs`，记录模拟盘观测起点；
     - `DEMO_OBSERVE → APPROVED_EXPORT`：仅限 `ADMIN` 角色人工签发，强制校验：① `holdout_pass == true`；② `demo_trades_count >= minDemoTrades`（从配置读，默认如 30）；③ 最近漂移状态非 `RETIRE_SUGGESTED`；④ 必填 `reviewerNote`；签发时锁定 `approved_by`、`approved_at_utc_ms` 并计算冻结 `export_bundle_sha256`；
     - 任意非终态 `→ RETIRED`：允许人工退役，保留全量审计记录。
3. **修复 `exportBundleManifest` 哈希自相矛盾**：
   - 在 `APPROVED_EXPORT` 签发阶段即生成规范化 `manifestJson`（显式绑定：`trial.artifactSha256`、`profile.coreManifestSha256`、`campaign.datasetVersionSha256`、`holdoutSlot.datasetSha256`、实际 `.set` 内容 SHA-256、`Slots/` 源码 SHA-256、审批人与审批时间戳），对其计算 `export_bundle_sha256` 落库。
   - `GET /candidates/{promotionId}/export-manifest` 直接返回已签发规范清单一字不改，并重新计算摘要核对与库中 `export_bundle_sha256` 完全一致，不一致直接抛 `500/409` 防篡改告警，严禁覆写原哈希。
4. **`V9__alpha_rsi_closure_hardening.sql`（前向增量建议）**：
   - 为 `t_rsi_trial` 增加幂等唯一约束/索引 `idx_rsi_trial_mt5_job (campaign_id, mt5_job_id) WHERE mt5_job_id IS NOT NULL`；
   - 为 `t_rsi_candidate_promotion` 增加 `holdout_slot_id VARCHAR(64) REFERENCES t_rsi_holdout_slot(holdout_slot_id)` 与 `export_manifest_json JSONB`，以及 `UNIQUE (trial_id)` 防重复生成候选；
   - 为 `t_rsi_campaign` 增加可选 `active_mt5_job_id VARCHAR(64)` 方便前端与 Worker 追踪当前挂起回测作业。

---

### WP-2.4 HOLDOUT 槽位消费与漂移雷达全链路联动（Java + Python + Vue）

**涉及文件**：
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiService.java`
- `alpharsix-web/src/api/alphaRsi.ts`
- `alpharsix-web/src/components/alpha-rsi/AlphaRsiRegistryPane.vue`

**改造细则**：
1. **HOLDOUT 消费联动**：
   - `consumeHoldoutSlot(slotId, promotionId)` 在事务内完成 `UPDATE t_rsi_holdout_slot SET status='CONSUMED' WHERE holdout_slot_id=:slotId AND status='AVAILABLE'`（CAS 防并发双花），校验 `promotion.stage == 'BACKTEST_PASS'` 且品种匹配，同步推进 `promotion.stage = 'OOS_REQUESTED'` 并记录 `holdout_slot_id` / `holdout_prereg_id`，若配置了 MT5 Worker 则自动入队 `ALPHA_RSI_HOLDOUT` 隔离单次作业。
2. **漂移雷达自动取数与告警联动**：
   - `evaluateAndSaveDrift(EvaluateDriftRequest)` 支持两种模式：当未手工传数组时，按 `promotionId` 关联的 `symbol + magicNumber` 自动从 `t_rsi_feature_snapshot` 查询最近 `windowTrades` 笔 `LIVE`（或 `DEMO`）`EXECUTED` 快照，以及该候选对应 `trial` 的 OOS 基线特征分布与期望 R，调用 Python `/internal/rsi/drift/evaluate` 计算 PSI、CUSUM、实盘期望 R 与滑点超标比。
   - 当 `drift_state` 为 `WARN` 或 `RETIRE_SUGGESTED` 时：通过现有 `AdminEventBus` / `AlertNotifier` 发出只读告警（遵循北京时间免打扰与 `channelId|alertId` 去重，**严禁自动下线或改实盘**），同时在前端高亮「建议发起离线再进化」入口。
3. **前端 API 封装补全**：
   - 在 [alphaRsi.ts](../../alpharsix-web/src/api/alphaRsi.ts) 补齐 `fetchHoldoutSlots`、`registerHoldoutSlot`、`consumeHoldoutSlot`、`fetchDriftSnapshots`、`evaluateDrift` 完整类型化封装，接入 `AlphaRsiRegistryPane.vue`。

---

## 5. Batch 3：量化精修、MQL5 升级、前端体验修复与工程测试补齐

> **目标**：修正所有量化统计口径偏差、将 MQL5 静态审计升级为真正词法/AST 解析、修复前端归因与审计体验缺口、拆分超大文件并补齐 PG 与前端测试覆盖。

### WP-3.1 量化统计口径、中文去重与归因汇总修复（Python + Java）

**涉及文件**：
- `alpharsix-rsi-agent/src/alpharsix_rsi/analytics/diagnostics.py`
- `alpharsix-rsi-agent/src/alpharsix_rsi/analytics/bucketing.py`
- `alpharsix-rsi-agent/src/alpharsix_rsi/harness/orchestration/memory_store.py`
- `alpharsix/server/src/main/java/com/quant/alpharsix/server/service/AlphaRsiService.java`

**改造细则**：
1. **MFE 捕获率量纲统一**：
   - [diagnostics.py](../../alpharsix-rsi-agent/src/alpharsix_rsi/analytics/diagnostics.py#L104-L108) 中 `avg_mfe_capture_ratio` 严禁再用 `r_multiple / mfe_atr`。
   - 改为优先从快照读取 `sl_atr`（或 `extra_features.sl_atr`）换算统一量纲：`realized_atr = r_multiple * sl_atr`，计算 `realized_atr / mfe_atr`（裁剪到 `[-1, 1]`）；若缺失 `sl_atr` 但存在 `mfe_r`，则用 `r_multiple / mfe_r`；两者均缺时明确返回 `null` 并标明 `mfe_capture_unit = "UNAVAILABLE"`，不输出错误比值。
2. **热力图缺失值独立分桶 & `r_multiple` 均值对齐**：
   - [bucketing.py](../../alpharsix-rsi-agent/src/alpharsix_rsi/analytics/bucketing.py) 与 Java 保持一致：缺失/`NaN` 因子值放入独立末尾桶 `"N/A"`（不再塞进 0 桶污染低值区间）；计算 `expectancy_r` 时跳过 `r_multiple is None`，分母为有效样本数 `r_count`。
   - 当 `runMode = "ALL"` 时，后端汇总接口保留兼容字段的同时，新增按 `runMode` 拆分的 `breakdownByRunMode` 并在前端加提示横幅，避免将 LIVE 与 BACKTEST 盈亏直接混算误导决策。
   - 当筛选 `signalAction = "FILTERED_BY_SLOT"` 时，热力图支持按 `shadow_r_multiple`（影子反事实结果）聚合，并在接口返回 `valueSource: "SHADOW"`，不再返回全空热力图。
3. **中文假设语义去重升级**：
   - [memory_store.py](../../alpharsix-rsi-agent/src/alpharsix_rsi/harness/orchestration/memory_store.py) 替换 `[\u4e00-\u9fff]+` 整段分词：对英文/数字保留词级 token，对连续中文段落提取**字符 2-gram 与 3-gram 集合**，使中文局部改写后的 Jaccard 相似度保持合理敏感度；同步补齐中文近似假设拦截单测。
4. **验证 Java 已改项并收口边界**：
   - 核验 `AlphaRsiService` 工作区已改的财经日历边界（`calMinMs - 7d` 到 `calMaxMs + 7d` 外保留 `null` → 展示 `UNKNOWN`）与负秒向上取整，以及 `backfillShadowOutcomes` 使用 `resolveSymbolPipSize(symbol)` 且命中 SL/TP 即 `break`；补充当品种未在 `InstrumentRegistry` 注册时显式报错或标未知（而不是静默回落黄金 `0.1`）。

---

### WP-3.2 MQL5 词法/AST 静态审计器与双模埋点模板升级（Python + MQL5）

**涉及文件**：
- `alpharsix-rsi-agent/src/alpharsix_rsi/harness/guardrails/mql5_auditor.py`
- `alpharsix-rsi-agent/src/alpharsix_rsi/harness/guardrails/causal_check.py`
- `scripts/mql5/AlphaRsi/Core/FeatureExtractor.mqh`
- `scripts/mql5/AlphaRsi/Core/FeatureSnapshotLogger.mqh`
- `scripts/mql5/AlphaRsi/README.md`

**改造细则**：
1. **升级 MQL5 静态审计器为词法 + 轻量语法树分析**：
   - 在 `mql5_auditor.py` 中构建 C/MQL5 Tokenizer（去注释、剥字符串字面量、展开宏定义检查、构建调用表达式 AST 节点）替代纯正则：
     - **零未来函数**：追踪 `iClose/iOpen/iHigh/iLow/iTime/CopyBuffer/CopyRates/iHighest/iLowest` 的 `shift` 参数表达式——凡字面量 `<= 0`、括号包裹 `(0)`、常量/局部变量追踪值为 `<= 0` 或无法静态证明 `>= 1` 的非常量偏移（除非显式走安全封装 `AlphaSafeShift(s)` 强制 `MathMax(1, s)`），一律拦截；
     - **无量纲/零绝对价位**：识别两侧操作数任意方向（`Bid > 3600` 或 `3600 < Bid` 或局部别名 `double p = Bid; if (p > 3600)`）的价格常量比较；
     - **安全沙箱**：阻断 `OrderSend`/`OrderSendAsync`/`CTrade`/`PositionClose`/`WebRequest`/`ShellExecute`/`DLL #import`/`FileOpen`/`FileWrite`/`FileDelete`/`SendFTP`/`SendMail`，并拦截无上界死循环（`while(true)`、`for(;;)` 无明确有界退出条件）。
   - 同步在 `test_mql5_auditor.py` 增补至少 10 组绕过反例单测（局部变量 `int s = 0`、括号 `(0)`、反向常量、宏别名、`FileWrite`、死循环等）。
2. **MQL5 双模埋点模板加固**：
   - [FeatureExtractor.mqh](../../scripts/mql5/AlphaRsi/Core/FeatureExtractor.mqh#L50)：将 Tick 环形缓冲区上限从 `1024` 扩至 `8192`（或按 `60s` 动态时间窗环形队列，满容时输出 `tick_buf_overflow=1` 标记而非静默截断前半截）；明确检查 `CopyBuffer(..., 1, 60)` 后对 series 顺序的一致性断言。
   - [FeatureSnapshotLogger.mqh](../../scripts/mql5/AlphaRsi/Core/FeatureSnapshotLogger.mqh)：
     - CSV 表头同步补齐 V8 新增列 `mins_to_high_impact_event`、`mins_since_high_impact_event`、`sl_atr`；
     - 提供标准开平仓配对钩子 `OnAlphaDealOpened(...)` / `OnAlphaDealClosed(...)` 及持仓期间逐根已收盘 Bar 更新 `mfe_atr` / `mae_atr` 的轻量跟踪器模板，在 `README.md` 补充 `OnTradeTransaction` 接入示例，避免实盘/回测漏填平仓盈亏与 MFE/MAE。

---

### WP-3.3 前端归因对照、枚举、色阶、时区、懒加载与主题响应式修复（Vue）

**涉及文件**：
- `alpharsix-web/src/views/AlphaRsiView.vue`
- `alpharsix-web/src/components/alpha-rsi/AlphaRsiAttributionPane.vue`
- `alpharsix-web/src/components/alpha-rsi/FactorHeatmapCard.vue`
- `alpharsix-web/src/components/alpha-rsi/heatmapUtils.ts`
- `alpharsix-web/src/components/alpha-rsi/AlphaRsiArenaPane.vue`
- `alpharsix-web/src/components/alpha-rsi/AlphaRsiRegistryPane.vue`
- `alpharsix-web/src/components/alpha-rsi/TrialDiffDrawer.vue`
- `alpharsix-web/src/components/alpha-rsi/CandidateDetailDrawer.vue`（新建）
- `alpharsix-web/src/styles/chartTheme.ts`

**改造细则**：
1. **真实「实盘 vs 回测对照（COMPARE）」视图**：
   - `AlphaRsiAttributionPane.vue` 选择 `COMPARE` 时不再降级为 `ALL`，展示对照面板：支持选择 `liveSourceRefId`、`backtestSourceRefId`、时间容差 `toleranceSec`，渲染配对滑点偏差、特征偏差以及后端返回的 `unmatchedLiveUids`（实盘漏单/多单）与 `unmatchedBacktestUids`（回测幽灵单）列表。
   - 当 `signalAction = 'FILTERED_BY_SLOT'` 时，界面明确标注「当前展示为被拦截信号的反事实影子归因（Shadow R）」。
2. **枚举、因子与时区对齐**：
   - 新建战役五态下拉修正为系统真实五态：`HIGH_VOL_TREND`、`HIGH_VOL_CHOP`、`NORMAL_MOMENTUM`、`LOW_VOL_RANGE`、`HALT`（与 `MarketRegime` 枚举一致）。
   - 热力图因子下拉补齐后端已支持的 `weekday_utc`、`spread_pips` 等因子。
   - `SeedCampaignDraft` 与 `onLaunchEvolution` 完整透传 `symbol`，打开竞技场建战役弹窗时自动匹配对应品种的 Profile。
   - 全部日期区间选择器统一以 UTC 零点毫秒转换（如 `Date.UTC(y, m, d)`），消除 UTC+8 下显示偏移 1 天的问题。
3. **热力图色阶与 1D 联动修正**：
   - `heatmapUtils.ts` / `FactorHeatmapCard.vue` 按指标类型区分色带：
     - `expectancy_r` / `net_profit_usd`：以 `0` 为中性中心对称红绿；
     - `profit_factor`：以 `1.0` 为中性中心（`<1.0` 偏红、`>1.0` 偏绿），格式化不加 `+` 号；
     - `win_rate`：以 `0.5` 为中心，`%` 展示；
     - `count`：单向浅到深顺序色带，不加 `+` 号。
   - 右侧 1D 柱状图随当前选中的 `metric` 动态切换，不再写死 `expectancyR`。
4. **审计完整度与文件上传**：
   - `AlphaRsiArenaPane.vue` 展示战役 `stopReason`（含当前挂起 `mt5JobId` 快捷复制）及 `TrialDiffDrawer` 补全 `hypothesis`、`guardrailReport`、`criticReason`、`IS / OOS / Stress / Plateau` 四组明细表。
   - 按 [20 前端设计](20-AlphaRsiX-AlphaRsi前端页面设计说明书.md) 补建 `CandidateDetailDrawer.vue`，展示候选晋升链路、蒙特卡洛体检（DD95/DD99）与 `Core/` SHA-256 及制品哈希核验结果。
   - 快照导入与 `.set` 配置支持 `<input type="file">` 上传并兼容自动识别 MT5 常见的 **UTF-16 LE BOM** 编码，保留文本粘贴方式。
5. **性能与深浅主题响应式重绘**：
   - `AlphaRsiView.vue` 的 4 个 `<el-tab-pane>` 全部加上 `lazy` 属性，消除首屏并发 12+ 请求与隐藏 DOM 初始化图表问题。
   - 统一复用 [chartTheme.ts](../../alpharsix-web/src/styles/chartTheme.ts) 并 `watch(() => themeStore.theme, () => reRenderChart())`，删除 3 处重复手写的 `resolveChartTheme()`。

---

### WP-3.4 大类/大组件拆分与测试补齐（Java + Python + Vue）

**改造细则**：
1. **后端按职责拆分 `AlphaRsiService`（当前 >3,100 行）**：
   - 保持 `AlphaRsiController` 与既有公共方法签名/契约兼容，内部拆分为 4 个高内聚协作组件：
     - `AlphaRsiAttributionService`（快照导入、日历关联、阴影回填、归因聚合、对照与 AI 诊断）
     - `AlphaRsiCampaignOrchestrator`（战役生命周期、并发锁、Dual-Loop 编排、MT5 作业派发与回执推进）
     - `AlphaRsiPromotionService`（基因库晋升状态机、HOLDOUT 槽位消费、制品清单一键核验、漂移雷达）
     - `AlphaRsiPolicyGuard`（Harness 配置加载/回滚、Profile 路径与 `Core/` SHA-256 校验、MQL5 降级审计）
2. **前端拆解超大 Pane（>600 行）**：
   - 将 `AlphaRsiArenaPane.vue` 中的新建战役表单抽为 `CreateCampaignDialog.vue`；将 `AlphaRsiRegistryPane.vue` 中的 HOLDOUT 槽位与漂移雷达面板抽为 `HoldoutSlotPanel.vue` 与 `DriftRadarPanel.vue`。
3. **补齐关键自动化测试（含失败路径与反例）**：
   - **Java**：新增 `AlphaRsiStorePgIT`（覆盖 V7+V8+V9 迁移、跨表事务回滚、回执 `mt5JobId` 幂等、HOLDOUT 并发 CAS 防双花）、扩展 `AlphaRsiControllerTest`（覆盖 `/receipt` 强鉴权、`/verification/monte-carlo` VIEWER 放行、6 阶段晋升门禁正反例、导出哈希防篡改）。
   - **Python**：补齐 `test_holdout_guard.py`（`HOLDOUT_2026` / `BLIND_Q4` 等变体反例）、`test_mql5_auditor.py`（10+ 绕过反例）、`test_gates_fitness.py`（四道闸门与累计 $N$ 惩罚）、`test_memory_store.py`（中文 n-gram 去重）、`test_diagnostics.py`（MFE 捕获率量纲）、`test_dual_loop_optuna.py`（Optuna 历史试错 + Token 累计熔断）。
   - **MT5 Agent**：扩展 `scripts/mt5-tester-agent/test_alpha_rsi_harness.py`（覆盖 IS/OOS/Stress/Plateau 四阶段漏斗、早退分支、`liveDirs` 隔离拦阻、`snapshotCsvPath` 解析）。
   - **前端**：新增 `alphaRsiStore.spec.ts`（`isAdmin` Fail-Closed、`healthState` 三态）、`AlphaRsiArenaPane.spec.ts`（`CREATED → RUNNING` 按钮态、SSE 更新选中态、`usePolling` 断连降级）、`heatmapUtils.spec.ts`（PF `1.0` 中性色带与 `N/A` 桶）。

---

## 6. 分批验证矩阵、回退策略与验收口径

### 6.1 每批必跑最小验证命令

| 批次 | 必跑验证命令 | 额外专项核验 |
|---|---|---|
| **Batch 1** | `mvn -B -ntp -f alpharsix/pom.xml clean verify`<br>`cd alpharsix-web && npm run typecheck && npm test && npm run build`<br>`cd alpharsix-rsi-agent && uv run pytest tests/test_holdout_guard.py && uv run ruff check && uv run mypy src` | 1. 手工验证新建战役 → 启动 → 停止 → 失败态展示；<br>2. 验证未配/错配 `X-MT5-Bridge-Token` 调 `/receipt` 返回 401；<br>3. 验证 `VIEWER` 角色与 `/health` 失败时所有写操作禁用；<br>4. 验证 SSE 断连后自动切入真实轮询且拉取失败标红。 |
| **Batch 2** | 全量 Java + 前端 + Python 套件：<br>`mvn -B -ntp -f alpharsix/pom.xml clean verify`<br>`cd alpharsix-web && npm run typecheck && npm test && npm run build`<br>`cd alpharsix-rsi-agent && uv run pytest && uv run ruff check && uv run mypy src`<br>`cd scripts/mt5-tester-agent && pytest` | 1. Mock Worker 端到端走通 `CREATED → RUNNING → 四阶段回执 → PASSED → BACKTEST_PASS → HOLDOUT CONSUMED → OOS_PASS → DEMO_OBSERVE → APPROVED_EXPORT → 导出哈希一致`；<br>2. 检验 L1/L2/L3 提案不再退化、Token 超限触发 `BUDGET_EXCEEDED`；<br>3. 验证同一 HOLDOUT 槽位二次消费被 `409` 拦截。 |
| **Batch 3** | 同 Batch 2 全量套件 + PG 集成测试 + 前端组件 Vitest | 1. 核验深/浅主题切换及窄屏响应式；<br>2. 核验 UTF-16 LE `.set` 上传与 `COMPARE` 漏单/幽灵单渲染；<br>3. 核验 MQL5 模板在独立 MetaEditor 编译通过（仅代表语法编译通过，不代表实盘验收）。 |

### 6.2 回退策略

- **按批独立分支/独立提交**：建议按 `Batch 1 → Batch 2 → Batch 3` 拆为 3 个独立 PR，单批可独立回退 `git revert`。
- **数据库回退**：`V9__alpha_rsi_closure_hardening.sql` 全为可空列/独立索引添加（Additive-only），应用代码回退到 Batch 1 时仍兼容 V9 表结构，无需破坏性降级迁移。
- **AI 协处理器回退**：Python LLM 节点与 Optuna 均保留显式确定性降级路径，且 Java 端保留无 Python Sidecar 时的降级评估能力（但明确标示 `engine = "java-fallback"`）。

### 6.3 交付与验收状态口径区分（严格遵循 `AGENTS.md §7`）

每个批次交付 PR 必须如实逐项勾选并区分以下 5 个层级，严禁混淆：

1. **代码实现**：目标工作包代码与文档改动已合入特性分支。
2. **离线测试通过**：Maven / Vitest / Pytest / Ruff / Mypy 及夹具/Mock 契约测试全部通过（注明未跑项）。
3. **合入 `main`**：经评审并合入主分支，工作区干净无遗留冲突。
4. **环境部署**：完成服务端、前端构建产物、`alpharsix-rsi-agent` 及 Windows MT5 Portable Worker 的受控部署。
5. **真实验收**：在物理隔离 Windows Portable MT5 实例上以真实 Tick（`Model=4`）完成至少 1 轮完整四阶段回测、1 次真实不可逆 HOLDOUT 盲测与 DEMO 实盘观察期核验——**本项须独立走授权验收流程，不得由离线单测或合成数据替代**。

---

## 7. 2027-01-02 闭环防漏洞与寻优强化补充（P0/P1 + 全链路闭环收口）

本轮针对「α-Rsi 自进化是否真正闭环、能否稳定产出相对基线正收益改进」进行全链路排查与加固，严格遵循零破坏性迁移与零自动实盘红线。

### 7.1 已落地改动清单

1. **P0 闭环漏洞与生命周期修复**：
   - **阻断跳过高原检测绕过晋升**：`CampaignReceiptHandler` 在 `skipPlateau=true` 时拦截自动通过，落为 `REJECTED_GATES` / `GATE_PLATEAU_SKIPPED`（`fitnessScore=0.0`）。
   - **高原底线尺度修正**：`CampaignExecutionCoordinator` 改用父代原始 `plateauMetrics.center_fitness * 0.90` 作为高原底线，避免误用被累计试验次数 `N` 折损后的 `bestFitnessScore`。
   - **快照 CSV 命名与压力滑点联动**：`scripts/mql5/AlphaRsi/README.md` 对齐 `alpha_rsi_snapshots_<Symbol>.csv`（`mt5_tester_agent.py` 保留旧名 `alpharsix_rsi_snapshots.csv` 回退与 `snapshotCsvFound` 遥测）；`CampaignReceiptHandler` 在编译通过但缺少 `oosTradeReturns` 时写入 `snapshot_csv_missing=true` 与 `skipped_checks`；`AlphaEntryFilter.mqh` 与 `l2_dsl_mutator.py` 接入 `AlphaStressSlippageMult`。
   - **漂移雷达量纲对齐**：`CampaignReceiptHandler` 落库 `oosMetrics.expectancy_r`；`AlphaRsiPromotionService` 严格按 R 倍数解析漂移基线（`expectancy_r` → `trade_returns_pct` 均值 → `BACKTEST` 快照 `rMultiple` 均值），不再误读 USD 绝对 `expectancy`。
   - **`HOLDOUT` 周期透传**：`Mt5BacktestService` 新增 12 参 `enqueueAlphaRsiHoldoutJob(..., timeframe)`（保留 11 参兼容重载），`AlphaRsiPromotionService` 透传战役/档案周期。
   - **MT5 作业终态与僵尸 `RUNNING` 收敛**：`Mt5BacktestService` 放行 `ALPHA_RSI_EVOLUTION` 的 `COMPLETED` 进度更新并增强 `MT5_BT_STATUS` 广播字段；`AlphaRsiCampaignOrchestrator` 监听失败/取消事件自动收敛无回执的僵尸 `RUNNING` 战役；`mt5_tester_agent.py` 在 `/receipt` 上报异常时回写 `FAILED`。

2. **P1 寻优有效性与正收益门禁**：
   - **完整边界参数向量与门禁反馈**：`CampaignExecutionCoordinator` 从 `artifactContent` 解析完整有界参数向量填充 `past_trials[].params` 并透传 `gates_verdict`。
   - **Optuna 连续拒绝惩罚与预热加速**：`optuna_search.py` 采用基于 `tanh` 的连续拒绝目标 `[-0.95, -0.01]`，在 `PASSED` 试验上优先使用 `raw_fitness_score`，并将 `TPESampler` 预热轮次降至 `min(6, max(3, len(distributions) * 2))`。
   - **战役内排序与累计 `N` 惩罚解耦**：`schemas.py`、`gates.py`、`CampaignMetricsEvaluator`、`CampaignCandidatePlanner`、`CampaignReceiptHandler` 新增 `raw_fitness_score`，保留 `fitness_score` 向后兼容。
   - **零 DB 迁移的基线锚点与正收益门禁**：通过 `budgetConfig` 支持 `requireBaselineAnchor` 与 `minExploreGenerations`，自动运行未变异的 `BASELINE_ANCHOR`（`generation >= 1`，不累加 `N`、永不晋升），记录相对基线增益并在 `CampaignReceiptHandler` 执行 `GATE_NO_BASELINE_IMPROVEMENT` 硬闸门。
   - **Anchored WFA 与 IS 去重**：`alpha_rsi_harness.py` 与 `mt5_tester_agent.py` 支持显式 `train_end_utc_ms` / `valid_start_utc_ms` 的锚定 IS + 分区 OOS 切分，并对完全相同的 IS 运行做去重复用。

3. **全链路闭环收口**：
   - **`HOLDOUT` 完成态自动核验**：`AlphaRsiPromotionService` 监听 `ALPHA_RSI_HOLDOUT` 的 `COMPLETED` 广播，对照冻结战役阈值核验档案指标与 SHA-256 并推进 `OOS_REQUESTED → OOS_PASS | OOS_FAILED`（不跳过 `DEMO_OBSERVE` 与人工 `APPROVED_EXPORT` 签发）。
   - **`DEMO/LIVE` 快照驱动漂移反馈**：`AlphaRsiService.importSnapshots` 在 `DEMO`/`LIVE` 入库后以异常隔离方式触发 `demoTradesCount` 同步与漂移雷达自动巡检；`RETIRE_SUGGESTED` 仅自动排队 `CREATED` 离线再进化任务，严禁热改实盘。
   - **LLM 结构化 L1 数值目标**：`strategist_v1.md`、`strategist_llm.py`、`strategist.py`、`mutators/base.py`、`schemas.py`、`orchestrator.py` 与 `l1_set_mutator.py` 支持可选 `l1_param_targets: dict[str, float]`，并在 `effective_bounds` / `target_param_keys` 内硬裁剪与步长对齐。
   - **前端可观测性补齐**：`CreateCampaignDialog.vue` 暴露 `requireBaselineAnchor` 与 `minExploreGenerations`；`AlphaRsiArenaPane.vue` 展示基线门禁、`BASELINE` / `缺快照` 标签及 `ΔExpR` / `ΔExp` 增益列；`TrialDiffDrawer.vue` 展示 `Raw Fitness`、缺快照告警与 `skipped_checks` 及基线差值标签。

### 7.2 验收状态分层（按 §6.3 口径）

| 层级 | 状态 | 证据 / 备注 |
|---|---|---|
| **代码实现** | ✅ 已完成 | 涉及 32 个代码/测试文件与 4 份关联文档（零破坏性 DB 迁移，零自动实盘干预） |
| **离线测试通过** | ✅ 已完成 | `alpharsix-rsi-agent`：`uv run pytest` **121 passed**、`ruff check` 0 错、`mypy src` 0 错；`scripts/mt5-tester-agent`：`pytest` **25 passed**；Java：`alpharsix-server` **118/118**（5 个 PG IT 跳过）、`alpharsix-backtest` **108/108**（排除受本地未提交 `config/kline-datasources.yaml` 影响的 `KlineDataSourceManagerTest`）；`alpharsix-web`：`npm run typecheck` 0 错、Vitest **49 文件 / 199 passed**、`vite build` 成功 |
| **合入 `main`** | 🔄 本次提交推送 | 仅精确暂存本任务文件，不触碰工作区既有未提交 `config/` 文件 |
| **环境部署** | ⏳ 待执行 | 须按受控发布流程部署服务端、前端静态产物与 `alpharsix-rsi-agent` |
| **真实验收** | ⏳ 待执行 | 未跑项：`AlphaRsiStorePgIT` 等 5 个 PostgreSQL 集成测试、物理隔离 Windows Portable MT5 `Model=4` 实机全链路验证、真实一次性 `HOLDOUT` 盲测与 `DEMO`/实盘人工签发 |
