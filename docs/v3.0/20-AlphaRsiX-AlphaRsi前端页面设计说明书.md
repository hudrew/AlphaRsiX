# AlphaRsiX α-Rsi 前端页面设计说明书

> 文档编号：`docs/v3.0/20-AlphaRsiX-AlphaRsi前端页面设计说明书.md`\
> 技术栈：Vue 3 + TypeScript + Vite + Element Plus + ECharts（按需引入 `utils/echarts.ts`）+ Pinia\
> 状态：**已落地（v2.0 五步业务工作台已同步，后端 V13 联调与实盘/Tester 验收待完成）** · 更新日期：2026-12-31\
> 遵守规范：[AGENTS.md §6 前端与监控验收](../../AGENTS.md) · [18 α-Rsi 总体架构](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md) · [25 多周期多参数与 AI 双模式方案](25-AlphaRsiX-多周期多参数与AI双模式自进化研究方案.md)

---

## 1. 导航菜单与路由集成设计

### 1.1 菜单挂载位置（`alpharsix-web/src/config/adminMenu.ts`）

采用二级扁平菜单结构，在 `ADMIN_MENU_TREE` 中紧跟 `domain-mt5` 下方挂载顶级 `MenuDomain`：`domain-alpha-rsi`（标签：`α-Rsi 自进化`，图标：`MagicStick`），菜单项严格按**研究业务流从上到下**排列为 5 个步骤（旧链接 `?tab=profiles`、`?tab=strategy`、`?tab=params` 通过 `TAB_ALIASES['/alpha-rsi']` 兼容映射到 `assets`）：

| 顺序 | 菜单项名称 | 路由与 Query Tab | 对应视图模块 | 徽标（Badge） | 关键词搜索 |
| :---: | :--- | :--- | :--- | :--- | :--- |
| ① | **策略资产与选参** | `/alpha-rsi?tab=assets`（默认） | `AlphaRsiStrategyAssetsPane.vue` | — | `α-rsi`, `策略`, `ea`, `mq5`, `set`, `版本`, `周期`, `选参` |
| ② | **数据归因与找规律** | `/alpha-rsi?tab=attribution` | `AlphaRsiAttributionPane.vue` | — | `α-rsi`, `归因`, `找规律`, `热力图`, `ai`, `提示词`, `atr`, `5s波动` |
| ③ | **自进化实验场** | `/alpha-rsi?tab=arena` | `AlphaRsiArenaPane.vue` | `rsiRunning`（运行中战役数） | `α-rsi`, `进化`, `多周期`, `选参`, `agent`, `harness`, `迭代` |
| ④ | **盲测晋升与导出** | `/alpha-rsi?tab=registry` | `AlphaRsiRegistryPane.vue` | `rsiPendingApprove`（待人工审批数） | `α-rsi`, `盲测`, `holdout`, `晋升`, `审批`, `漂移`, `导出` |
| ⑤ | **门禁与模型配置** | `/alpha-rsi?tab=config` | `AlphaRsiConfigPane.vue` | — | `α-rsi`, `harness`, `门禁`, `预算`, `模型`, `红线` |

### 1.2 路由注册（`alpharsix-web/src/router/index.ts`）

在 `AdminLayout` 的 `children` 中注册：
```ts
{
  path: 'alpha-rsi',
  name: 'alpha-rsi',
  component: () => import('@/views/AlphaRsiView.vue'),
  meta: { group: 'α-Rsi 自进化', title: 'α-Rsi 策略自进化工作台' }
}
```
同时在 `MenuBadgeKey` 中注册 `'rsiRunning'` 与 `'rsiPendingApprove'`，由 `AdminLayout.vue` 低频探测 `alphaRsiStore.refreshHealth(true)` 驱动徽标展示（失焦/隐藏自动暂停）。

---

## 2. UI 视觉规范与资产复用约束（对齐 AGENTS.md §4.2 & §6）

1. **禁止私建样式体系**：复用 `AdminPageHeader`、共享 `card-hdr`、Element Plus 组件与 `theme.css` / `apple-tokens.css` 变量，确保**深浅主题切换**与**窄屏自适应**开箱即用。
2. **离线零 CDN**：不引入外部字体或 CDN 图表库；ECharts 统一从 `src/utils/echarts.ts` 按需导入，经 `useECharts` 托管（含 `requestAnimationFrame` 节流自适应缩放与销毁清理）。
3. **接口与轮询规范**：所有请求统一经 `src/api/client.ts`（`src/api/alphaRsi.ts` 封装），禁止裸写 `fetch`；进化战役实时更新走 `useSseStream`（SSE 断连后自动降级至 `usePolling`，支持 Page Visibility 隐藏暂停与错误回调）；所有挂载加载路径统一做好异常捕获，禁止静默空 `catch {}` 或未捕获 Promise 拒绝。
4. **状态真实性红线**：
   - 顶部状态栏独立展示：**Python AI Harness 健康态**、**本机 MT5 Worker 在线态**、**Fail-Closed 角色态**；
   - 严禁在连接断开或超时时显示绿色旧状态；本地开发预览在后端未启动时由 `vite.config.ts` 容错代理返回结构化 `503` JSON，保持真实离线态；
   - 所有图表与结论卡片强制显示**样本笔数 $N$**，低样本分桶自动灰化并提示“样本不足”。

---

## 3. 页面布局与五大核心步骤 Tab 设计

整体采用 `AlphaRsiView.vue` 作为容器页：顶部为 `AdminPageHeader`（含 AI Harness 状态、MT5 Worker 状态与快捷入口），紧接常驻可折叠的 **5 步研究引导条（`AlphaRsiWorkflowGuide.vue`）**（实时读取 `alphaRsiStore.health` 展示各步就绪态、上下文推荐下一步跳转与内置术语大白话说明），下方为 5 个按 `lazy` 挂载的主 Tab（详细升级设计见 [25 方案](25-AlphaRsiX-多周期多参数与AI双模式自进化研究方案.md)）。

### Tab 1：策略资产与选参（`tab=assets` · 默认入口）

**使用场景**：作为研究起点，管理同一策略的多个不可变版本、可研究周期集合与可调 EA 参数边界。

- **EA 策略档案与不可变版本管理**：登记 EA 路径、绑定品种与 `supportedTimeframes` / `defaultTimeframe`，锁定 `Core/` 只读哈希与 `Slots/` 白名单，支持抽屉查看与新建不可变版本快照（`v1/v2/...`）。
- **`.mq5` + `.set` 双源参数自动识别（`alphaRsiSetParser.ts`）**：自动解析 `input` / `input group` / 注释与 `.set` 边界，按 `signal / risk / exit / filter / system` 自动分类并默认过滤 `MagicNumber / Comment / Debug` 等非策略参数，实时估算搜索空间维度过拟合风险。
- **一键发起研究**：支持直接勾选 2–5 个重点 EA 参数并携带版本与默认周期一键跳转第 3 步发起战役。

### Tab 2：数据归因与找规律（`tab=attribution`）

**使用场景**：绑定策略档案与周期，导入成交快照（MT5 存档 / CSV / JSONL），结合确定性归因图表与 AI 双模式找出盈利优势区与失血黑洞。

- **渐进式筛选栏**：顶部仅保留高频主筛选项（绑定策略、周期、品种、来源模式、时间窗与导入下拉菜单），次要筛选折叠至“高级筛选”展开区。
- **核心分析区**：6 格 KPI 概览、2D 因子交叉热力图 + 1D 分桶双轴图（`FactorHeatmapCard.vue`）、BH-FDR 全因子挖掘（`FactorMiningCard.vue`）、MFE/MAE 出场效率诊断（`ExitDiagnosticsCard.vue`）与实盘-回测逐单对账。
- **AI Agent 双模式找规律（`AiPatternCopilotCard.vue` + `AttributionAiDrawer.vue`）**：支持「Agent 自动探索（`AUTO`）」与「人工提示词引导（`GUIDED`）」，内置 4 个高频研究快捷提示词；每条假设自动匹配建议中涉及的当前策略 EA 参数，支持一键带参带提示词跳入第 3 步。

### Tab 3：自进化实验场（`tab=arena`）

**使用场景**：创建与监控多版本、多周期、可选 EA 参数子集的离线进化战役。

- **多周期多参数新建向导（`CreateCampaignDialog.vue`）**：支持选定策略不可变版本、勾选单周期或多周期（批量创建同源并行战役）、按战役勾选 L1 聚焦 EA 参数子集与上下界微调、填写研究先验提示词，并强制校验 `VALID 开始 >= TRAIN 结束 + Embargo`。
- **实时监控与试错账本**：左侧战役列表（展示版本/周期/状态），右侧展示 WFA OOS Fitness 与 IS 期望曲线、LangGraph 实时执行流水线（`HarnessPipelineStepper.vue`）、不可擦除试错账本（`TrialDiffDrawer.vue`）与跨代经验记忆。

### Tab 4：盲测晋升与导出（`tab=registry`）

**使用场景**：管理通过裁判门的候选策略，严格执行 `BACKTEST_PASS → OOS_REQUESTED → OOS_PASS → DEMO_OBSERVE → APPROVED_EXPORT` 晋升与人工签发流程。

- 包含一次性 `HOLDOUT` 盲测槽位管理（`HoldoutSlotPanel.vue`）、候选详情与蒙特卡洛体检抽屉（`CandidateDetailDrawer.vue`）、实盘/模拟盘漂移雷达（`DriftRadarPanel.vue`，衰退时仅告警与一键排队离线再进化，严禁热改实盘）及 `ADMIN` 专属人工签发导出清单。

### Tab 5：门禁与模型配置（`tab=config`）

**使用场景**：纯治理与系统配置页（不再与 EA 策略资产混排）。

- 集中配置防过拟合四道硬裁判门底线（最小 OOS 样本、最大参数自由度、WFA 衰减比、滑点压力倍率、高原扰动幅度）、AI 四角色模型路由与 Token/时长预算，并展示只读锁定的系统安全红线。

---

## 4. 现行前端代码文件组织

```text
alpharsix-web/src/
├── api/
│   └── alphaRsi.ts                         # 统一封装 /api/mt5/alpha-rsi/** 请求
├── types/
│   └── alphaRsi.ts                         # TypeScript 契约（含多周期/选参/AI双模式可选字段）
├── utils/
│   ├── alphaRsiSetParser.ts                # .mq5 + .set 双源参数识别、分类过滤与搜索空间估算
│   └── diagnostics.ts                      # 客户端结构化诊断环形缓冲日志
├── stores/
│   └── alphaRsiStore.ts                    # Pinia 状态（健康态、Fail-Closed isAdmin、跨Tab草案传递）
├── views/
│   └── AlphaRsiView.vue                    # 主容器页（AdminPageHeader + 5步引导条 + 5 Tab lazy 联动）
└── components/alpha-rsi/
    ├── AlphaRsiWorkflowGuide.vue           # 顶部 5 步研究进度引导条与术语说明
    ├── AlphaRsiStrategyAssetsPane.vue      # Tab 1: 策略资产、多版本快照与双源选参
    ├── AlphaRsiAttributionPane.vue         # Tab 2: 数据归因与找规律主工作台
    ├── AiPatternCopilotCard.vue            # AI 双模式（AUTO/GUIDED）数据找规律与带参启动卡
    ├── FactorHeatmapCard.vue               # ECharts 2D 交叉热力图与 1D 分桶双轴图
    ├── FactorMiningCard.vue                # BH-FDR 正交/区间/规则挖掘卡片
    ├── ExitDiagnosticsCard.vue             # MFE/MAE 出场效率散点诊断
    ├── AttributionAiDrawer.vue             # AI 归因历史与完整假设抽屉
    ├── AlphaRsiArenaPane.vue               # Tab 3: 自进化实验场主工作台
    ├── CreateCampaignDialog.vue            # 多版本 × 多周期批量建战役 × 按战役选参向导
    ├── HarnessPipelineStepper.vue          # LangGraph + Harness 实时节点状态条
    ├── TrialDiffDrawer.vue                 # 参数/代码 Diff 与四道裁判门详情抽屉
    ├── AlphaRsiRegistryPane.vue            # Tab 4: 盲测晋升审批、漂移雷达与导出
    ├── HoldoutSlotPanel.vue                # 一次性 HOLDOUT 盲测槽位管理
    ├── CandidateDetailDrawer.vue           # 候选体检单与 Monte Carlo 详情抽屉
    ├── DriftRadarPanel.vue                 # 在线 PSI/CUSUM 漂移告警与离线再进化入口
    └── AlphaRsiConfigPane.vue              # Tab 5: 门禁阈值、AI 路由预算与只读安全红线
```

---

## 5. 前端验证状态与待验收项（对齐 AGENTS.md §5 & §6）

- [x] `npm run typecheck`、`npm test`（42 个测试文件 / 165 条单测全通过，含 `adminMenu.spec.ts`、`alphaRsiSetParser.spec.ts`、`AlphaRsiResearchWorkflow.spec.ts` 与 `coreInfra.spec.ts`）、`npm run build` 均已通过；
- [x] 后端离线时所有 α-Rsi Tab 均已捕获异常并展示明确提示，不抛出未捕获 Promise 拒绝，且 `isAdmin` 保持 Fail-Closed 禁用态；
- [ ] Java `V13` 迁移与 Python `GUIDED` / `target_param_keys` 后端联调待在完整 Maven + Python 环境中验证；
- [ ] 真实 Portable MT5 Tester、一次性 `HOLDOUT` 盲测与 `DEMO` 模拟盘端到端验收待授权环境实测。
